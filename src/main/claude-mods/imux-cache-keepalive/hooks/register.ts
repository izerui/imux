// imux 会话保温 mod：由 imux 用 `--plugin-dir` 加载进它启动的 Claude Code 会话。
//
// 规则全在 imux（keepalive/KeepaliveRules.kt，设计见 docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md）。
// mod 只做三件事：把自己眼下的完整状态报给 imux（状态一变就报一份）；按 imux 回复里的「几点再来问」定时来问；imux 说续时用
// `$.model.fork` 重放主对话最后一次请求（工具全部拒绝、不进对话）。自己只守一条：主对话有请求正在进行（模型在生成）时不续。
// imux 说续、同时说压缩（设置里开了「保温到期时压缩对话」，保温到期了）时，两轮之间用 `$.session.compact` 压缩对话，不续；
// 做不成（一轮已开始、被否决、出错）就算了：保温已到期，不再续。
//
// 报的是状态、不是事件（报文见 CacheKeepaliveService.kt 的 parseKeepaliveReport）：报告不等回复就发，会乱序、会丢。每份报告在取状态的
// 那一刻编号（只增不减），imux 只认更新的；回复带着编号，mod 只认对它最后发出的那份报告的回复，晚到的旧回复不覆盖新的安排；
// 联系不上时过一会儿再报一份当时的状态，不重发旧的。续的结果、一轮结束、缓存作废也都是状态里的字段，丢了一份由下一份补上。
//
// 缓存代次（cacheGen）：换会话、压缩、换模型都让旧缓存作废，代次加一。一次请求、一次续都记下开始时的代次，做完时代次变了就不算——
// 旧会话的请求晚一步做完，不会记成新会话的最后一次请求；续到一半压缩了，结果也不报给新的这份缓存。
//
// 和 imux 的通道是 HTTP：mod 是沙箱，不能读写文件，只能 `$.http.fetch`。地址和令牌复用 imux 给这个会话注入的
// IMUX_SESSION_URL、IMUX_SESSION_TOKEN；请求体顶层键 `imux_keepalive`。
//
// 子代理：各有各的上下文和缓存，只在它运行期间续，跑完就不管（见「子代理」一节）。有子代理在跑也写进状态，imux 据此算人还在楼里：
// 子代理放到后台时主对话这一轮先结束，它跑完会自动开始新的一轮。
//
// 这个文件只用纯 JavaScript 语法（也是合法的 TypeScript），测试在 Node 里直接加载它（KeepaliveModBehaviorTest、KeepaliveFuzzTest）。
import { agentTtl, isAgentRunning, outcomeOf, parseReply, promptTokensOf, toolKey, warmDelay } from "./decide.js";

// 一轮进行中续时，模型常想接着干活（调工具被拒、回复是空的、多出不少输出）；按 Claude Code 的说明，在提示里讲明没有工具、
// 直接作答，不另设思考强度（另设会把整段对话重新写一遍缓存）。
const PROMPT =
  "[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. You have no tools here: do not call any and do not think it over; reply right away with the single word ok.";

/** 这次运行的标识：imux 按它区分是不是同一个 mod 接着报（编号只在同一次运行里比）。 */
const instance = "claude-" + Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2);

// ---- 眼下的状态（每份报告都带全）

/** 最后一份报告的编号。 */
let seq = 0;
/** 当前会话；会话结束后、新会话的第一次请求之前为 null。换会话的时刻（见 [enterSession]）；还没换过为 null。 */
let session = null;
let sessionAt = null;
/** 主对话有一轮正在进行；这个会话最近一轮结束的时刻。 */
let inTurn = false;
let turnEndAt = null;
/**
 * 正在等人作答的确认（权限、提问、计划确认；子代理里的也算）：谁的哪次工具调用（见 [askKey]）→ {at: 弹出的时刻, command: Bash 的命令, agentId: 哪个子代理的}。
 * 有一个在等就算人离开了，imux 从最早那个弹出的时刻起倒计时。作答了就去掉（见 onRunBash、onToolDone）；被拒绝的靠 [settleAsks] 收尾：
 * 主对话的在它下一次请求、一轮结束时清掉，子代理的在那个子代理下一次请求、跑完时清掉；会话结束时全部清掉。
 */
const asks = new Map();

/** 一次确认的认法：哪个子代理的（主对话的 [agentId] 为 undefined）加工具调用。两个子代理同时要跑同一条命令，是两次确认。 */
const askKey = (agentId, name, input) => (agentId ?? "") + " " + toolKey(name, input);

/** 主对话（[agentId] 为 undefined）或某个子代理往下走了：它名下的确认都已有结果。 */
function settleAsks(agentId) {
  for (const [key, ask] of asks) if (ask.agentId === agentId) asks.delete(key);
}

/** 从几点起在等人作答；没在等为 null。 */
function askingAt() {
  let at = null;
  for (const ask of asks.values()) at = at === null ? ask.at : Math.min(at, ask.at);
  return at;
}
/** 这次运行里缓存作废了几次（压缩、换模型），最近一次因为什么、在什么时刻。 */
let epoch = 0;
let epochReason = null;
let epochAt = null;
/** 当前这份缓存里主对话最后做完的那次请求：发出时刻、前缀 Token；没有（刚开始、压缩、换模型、换会话后）为 null。 */
let last = null;
/** 当前这份缓存最近一次续的结果 {at, outcome, lostStreak}；没续过为 null。 */
let warm = null;
/** 正在续主对话的哪一代缓存（见 [cacheGen]）；没在续为 null。同一份缓存只续一次：续完会报一份、重新安排，这期间不另排（见 [arm]）。 */
let warmingGen = null;
/** 缓存代次：换会话、压缩、换模型时加一（见文件开头）。 */
let cacheGen = 0;
/** 正在做 imux 要的到期压缩（见 [compactAtEnd]）：这期间的压缩报成 endCompact，imux 据此写明是保温到期压缩的。 */
let compactingAtEnd = false;
/**
 * 正在进行的主对话请求（模型在生成）：记号 → {at: 发出时刻, gen: 发出时的缓存代次}。每次请求都经 [retire] 收尾：自己做完（或没做完就停了）时，
 * 或一轮结束时还没收尾（被打断的请求，Claude Code 不一定再让它走完）——两条路记法一样，不会有一条漏记。
 */
const inflight = new Map();
/**
 * 在跑的子代理：id → {at: 它的缓存最后被用到的时刻（还没有为 null）, promptTokens: 前缀 Token, busy: 正在进行的请求数, run: 第几次安排,
 * timer: 定时, lostStreak: 连续几次续时缓存已丢失}。它一有请求就记进来，跑完、被停掉就去掉（见 [dropFinishedAgents]）。
 */
const agents = new Map();

// ---- 定时

let timer = undefined;
/** 定时编号：每次重排或取消都换新的，过期的回调核对不上就作废。 */
let generation = 0;
/** 从几点起一直联系不上 imux、连续没联系上几次；联系上了清掉。 */
let failingSince = null;
let failures = 0;

/**
 * 联系不上 imux 时隔多久再报：头 3 次每 5 秒（偶尔丢一两份报告，赶在缓存过期前补上——到点来问时离过期只剩 30 秒），
 * 之后每 30 秒；最长连续报多久（缓存最长活 1 小时）。
 */
const RETRY_QUICK_MS = 5000;
const RETRY_QUICK_TIMES = 3;
const RETRY_MS = 30000;
const RETRY_LIMIT_MS = 3600000;

/** 进行中最晚发出的那次主对话请求的时刻。 */
function inflightAt() {
  let at = 0;
  for (const request of inflight.values()) at = Math.max(at, request.at);
  return at;
}

/**
 * 一次主对话请求收尾，不再算「在生成」。发出去了却没做完（被打断）的，照样读写了缓存，也算这份缓存最后被用到、也算一次活动，
 * 上下文大小沿用上一次的；做完的已经记成最后一次请求，这里不再变。请求期间缓存作废了（换会话、压缩、换模型）就不算它。
 * 其实没到模型服务（网络出错）时，按它算最多多续一次、读到的缓存不够，续的结果如实报「已丢失」。
 */
function retire(token) {
  const request = inflight.get(token);
  if (!request) return;
  inflight.delete(token);
  if (request.gen === cacheGen && last && request.at > last.at) last = { at: request.at, promptTokens: last.promptTokens };
}

/** 取眼下的完整状态，编好号：[kind] 是 state 或 ask。 */
function snapshot(kind) {
  seq += 1;
  return {
    instance,
    seq,
    kind,
    sessionId: session,
    inTurn,
    agentsRunning: agents.size > 0,
    askingAt: askingAt(),
    turnEndAt,
    epoch,
    epochReason,
    epochAt,
    sessionAt,
    last: last && { at: last.at, promptTokens: last.promptTokens },
    busyAt: inflight.size > 0 ? inflightAt() : null,
    warm: warm && { at: warm.at, outcome: warm.outcome, lostStreak: warm.lostStreak },
  };
}

/** 缓存作废（压缩、换模型、换会话）：代次加一，最后一次请求和续的结果都不再算。 */
function cacheReset() {
  cacheGen += 1;
  last = null;
  warm = null;
}

/**
 * 会话变了：认出了当前会话 [id]，或会话结束（[id] 为 null）。启动、每次请求认出会话、会话结束三处都走这里，记法一样：
 * 离开一个会话（结束，或没报结束就直接换到另一个）时，旧会话的缓存、续的结果、轮次结束、子代理和等人的确认都不再算，换会话的时刻记为 [at]；
 * 会话空着时认出新会话，沿用空出来的那一刻（imux 按它保留用户在空着时做的选择）。
 */
function enterSession(id, at) {
  if (id !== null && id === session) return;
  if (session !== null || id === null) {
    cacheReset();
    turnEndAt = null;
    sessionAt = at;
    for (const agent of [...agents.keys()]) dropAgent(agent);
    asks.clear();
  }
  session = id;
}

/** 还没收尾的请求一并收尾（一轮结束、会话结束）。 */
function retireAll() {
  for (const token of [...inflight.keys()]) retire(token);
}

/** 把一份报告发给 imux，返回它的回复；没有地址、请求失败、非 2xx、回复坏掉一律返回 null（联系不上）。 */
async function post($, event) {
  const url = await $.env.get("IMUX_SESSION_URL");
  const token = await $.env.get("IMUX_SESSION_TOKEN");
  if (!url || !token) return null;
  try {
    const response = await $.http.fetch(url, {
      method: "POST",
      // imux 的会话入口与 MCP 共用，要求同时接受这两种类型，否则回 406。
      headers: { Authorization: "Bearer " + token, "Content-Type": "application/json", Accept: "application/json, text/event-stream" },
      body: JSON.stringify({ imux_keepalive: event }),
    });
    return response.ok ? parseReply(response.text) : null;
  } catch {
    return null;
  }
}

/** 这份报告还是最后一份：只有它的回复算数（期间又报了新的，新的那份的回复会重新安排）。 */
function latest(report) {
  return report.seq === seq;
}

function cancel() {
  generation += 1;
  timer?.cancel();
  timer = undefined;
}

/**
 * 按最后一份报告的回复安排下一次：联系不上（null）时过一会儿再报一份当时的状态（头 3 次每 5 秒，之后每 30 秒），连续联系不上 1 小时就不报了；
 * 回复说几点再来问就排到那时；模型正在生成、回的时刻已经到了，不空转，这次请求做完会再报一份。
 * 正在续这份缓存时不排：imux 还不知道续的结果，回的时刻已经到了，照着排会把同一份缓存再续一次；续完会报一份、重新安排。
 */
async function arm($, reply) {
  cancel();
  if (warmingGen === cacheGen) return;
  const mine = generation;
  const now = await $.clock.now();
  if (mine !== generation) return;
  if (reply === null) {
    if (failingSince === null) failingSince = now;
    failures += 1;
    const delay = failures <= RETRY_QUICK_TIMES ? RETRY_QUICK_MS : RETRY_MS;
    if (now + delay - failingSince > RETRY_LIMIT_MS) return;
    timer = $.clock.after(delay, () => void (mine === generation && report($)));
    return;
  }
  failingSince = null;
  failures = 0;
  if (reply.wakeAt === null) return;
  if (inflight.size > 0 && reply.wakeAt <= now) return;
  timer = $.clock.after(Math.max(0, reply.wakeAt - now), () => void (mine === generation && ask($)));
}

/** 报一份当时的状态，按回复安排下一次；返回这份回复（联系不上为 null）。 */
async function report($, kind = "state") {
  const event = snapshot(kind);
  const reply = await post($, event);
  if (latest(event)) await arm($, reply);
  return reply;
}

/** 到了 imux 说的时刻来问：它说续、模型没在生成，就 fork 重放最后一次请求，把结果记进状态报回去。 */
async function ask($) {
  timer = undefined;
  // 被停掉的子代理不一定报结束：来问之前核对一遍，免得一直算「有子代理在跑」。核对期间排了新的，就按新的来。
  const mine = generation;
  await dropFinishedAgents($);
  if (mine !== generation) return;
  const event = snapshot("ask");
  const reply = await post($, event);
  // 期间又报了新的状态（新的请求、一轮结束……），这份回复作废，新的那份会重新安排。
  if (!latest(event)) return;
  const current = last;
  if (!reply || !reply.warm || inflight.size > 0 || !current) return arm($, reply);
  // 保温到期、imux 说压缩：压缩对话，回来只需重建摘要；不续。压缩做完由 session.compact 报状态、重新安排；
  // 做不成时保温已到期，也不续，等下一份状态（新的一轮、作答……）再由 imux 安排。
  if (reply.compact) {
    if (!inTurn) await compactAtEnd($);
    return;
  }
  const gen = cacheGen;
  const sentAt = await $.clock.now();
  if (!latest(event) || inflight.size > 0 || gen !== cacheGen) return;
  let result;
  warmingGen = gen;
  try {
    result = await $.model.fork({ prompt: PROMPT });
  } catch {
    result = { isAnswered: false };
  } finally {
    // 期间换了会话、压缩、换了模型，可能已经在续新的那份缓存：只收自己这一次的。
    if (warmingGen === gen) warmingGen = null;
  }
  // 续的过程中换了会话、压缩、换了模型：这次续的是旧缓存，结果不算。
  if (gen !== cacheGen) return;
  const outcome = outcomeOf({
    cacheRead: result?.usage?.cache_read_input_tokens ?? 0,
    promptTokens: current.promptTokens,
    // 请求做完了：有回复，或回复是空的（一轮进行中常见）。出错、被打断、没有可重放的才算没续成。
    responded: result?.isAnswered === true || result?.reason === "empty-reply",
  });
  const streak = warm?.lostStreak ?? 0;
  warm = { at: sentAt, outcome, lostStreak: outcome === "lost" ? streak + 1 : outcome === "warmed" ? 0 : streak };
  await report($);
}

/**
 * 保温到期时压缩对话（和 `/compact` 同一个调用，只能在两轮之间）。压缩生效返回 true；
 * 被别的钩子否决、一轮已开始（Claude Code 拒绝）、出错返回 false。
 */
async function compactAtEnd($) {
  const gen = cacheGen;
  compactingAtEnd = true;
  try {
    const answer = await $.session.compact();
    return !answer?.skip && gen !== cacheGen;
  } catch {
    return false;
  } finally {
    compactingAtEnd = false;
  }
}

// ---- 子代理：只在它运行期间续它自己的缓存

/** 该续而没续成（imux 说不续、联系不上、续失败）时隔多久再试，直到缓存过期：5 分钟档 5 秒，1 小时档 1 分钟。 */
const agentRetry = (ttl) => ttl / 60;
/** 离到期不到 5 秒就算过期（与 imux 的规则一致）。 */
const AGENT_EXPIRY_MARGIN_MS = 5000;

/** 去掉一个子代理：它的定时、名下的确认都不再算。 */
function dropAgent(id) {
  agents.get(id)?.timer?.cancel();
  agents.delete(id);
  settleAsks(id);
}

/** Claude Code 名单上还没跑完的子代理（id → 名单上的那一条）；查不到（含旧版本没有这个接口）为 null，绝不抛出：它在子代理的请求前面。 */
async function runningAgents($) {
  try {
    return new Map((await $.agent.list()).filter(isAgentRunning).map((it) => [it.id, it]));
  } catch {
    return null;
  }
}

/** 核对一遍，跑完、被停掉的去掉（被停掉的不一定报一轮结束）。返回还在跑的；查不到为 null，一个都不去掉。 */
async function dropFinishedAgents($) {
  if (agents.size === 0) return null;
  const known = [...agents.keys()];
  const running = await runningAgents($);
  // 只核对查之前就记着的：查的这一会儿里才开始的，这份名单上可能还没有。
  if (running) for (const id of known) if (!running.has(id)) dropAgent(id);
  return running;
}

/** 做完 [change] 后，「有没有子代理在跑」「从几点起在等人」变了就报一份。 */
async function reportingAgents($, change) {
  const before = [agents.size > 0, askingAt()];
  const result = await change();
  if (before[0] !== agents.size > 0 || before[1] !== askingAt()) void report($).catch(() => {});
  return result;
}

/** [delay] 毫秒后看这个子代理要不要续；它期间有了新的请求、跑完了，这次安排作废。 */
function armAgent($, id, agent, delay) {
  agent.timer?.cancel();
  agent.run += 1;
  const mine = agent.run;
  agent.timer = $.clock.after(Math.max(0, delay), () => void (agents.get(id) === agent && agent.run === mine && warmAgent($, id, agent)));
}

/**
 * 到点了：这个子代理还在跑、没在生成、缓存没过期，imux 说可以，就重放它自己的最后一次请求（和主对话的续一样，不进它的对话）。
 * 续得到的是它最后一条回复之前的全部内容：最近一次工具结果（第一步时是派给它的任务）排在后面，Claude Code 重放时不对这一段查缓存
 * （真机 2.1.352），过期后要重写的只有这一小段。这一段比前面加起来还大时，读到的不足一半，按「已丢失」算，续两次就停，免得白花。
 * 缓存能留多久以它实际拿到的为准。没续成就隔一会儿再试，直到过期；过期了、连续两次发现缓存已丢失（中转站不留缓存）就等它下一次请求。
 */
async function warmAgent($, id, agent) {
  const mine = agent.run;
  const current = () => agents.get(id) === agent && agent.run === mine && agent.busy === 0;
  const info = (await reportingAgents($, () => dropFinishedAgents($)))?.get(id);
  const now = await $.clock.now();
  const ttl = agentTtl(info);
  const expired = (at) => at >= agent.at + ttl - AGENT_EXPIRY_MARGIN_MS;
  if (!current() || expired(now)) return;
  if (now < agent.at + warmDelay(ttl)) return armAgent($, id, agent, agent.at + warmDelay(ttl) - now);
  const reply = info ? await report($) : null;
  if (!current()) return;
  if (!reply?.agents) return armAgent($, id, agent, agentRetry(ttl));
  // 回复可能来得很晚：等到时缓存已经过期就不续了。
  const sentAt = await $.clock.now();
  if (!current() || expired(sentAt)) return;
  let result;
  try {
    result = await $.model.complete({ from: { agentId: id }, prompt: PROMPT });
  } catch {
    result = { isAnswered: false };
  }
  // 续的过程中它有了新的请求、跑完了：结果不算。
  if (!current()) return;
  const outcome = outcomeOf({
    cacheRead: result?.usage?.cache_read_input_tokens ?? 0,
    promptTokens: agent.promptTokens,
    responded: result?.isAnswered === true || result?.reason === "empty-reply",
  });
  if (outcome === "failed") return armAgent($, id, agent, agentRetry(ttl));
  agent.at = sentAt;
  agent.lostStreak = outcome === "lost" ? agent.lostStreak + 1 : 0;
  if (agent.lostStreak < 2) armAgent($, id, agent, warmDelay(ttl) - ((await $.clock.now()) - sentAt));
}

/**
 * 子代理的一次请求：记下它的缓存几点被用到，做完后排下一次看它的时刻。只记名单上有的：Claude Code 自己的后台请求（压缩、记忆）和
 * 工作流里的也带着编号，但名单上没有，跑没跑完无从知道，不续。
 */
async function* onAgentStep($, e, next) {
  const id = e.agentId;
  if (!agents.has(id) && !(await runningAgents($))?.has(id)) return yield* next(e);
  const agent = agents.get(id) ?? { at: null, promptTokens: 0, busy: 0, run: 0, timer: undefined, lostStreak: 0 };
  agent.busy += 1;
  agent.run += 1;
  agent.timer?.cancel();
  await reportingAgents($, () => {
    agents.set(id, agent);
    settleAsks(id);
  });
  try {
    const sentAt = await $.clock.now();
    const result = yield* next(e);
    const promptTokens = promptTokensOf(result?.usage);
    if (promptTokens > 0) Object.assign(agent, { at: sentAt, promptTokens, lostStreak: 0 });
    return result;
  } finally {
    agent.busy -= 1;
    // 先按最短的 5 分钟档安排；到时看它实际是哪一档，1 小时档再往后排。
    const now = await $.clock.now();
    if (agents.get(id) === agent && agent.busy === 0 && agent.at !== null) armAgent($, id, agent, agent.at + warmDelay(agentTtl()) - now);
  }
}

async function* onStep($, e, next) {
  if (e.agentId !== undefined) return yield* onAgentStep($, e, next);
  inTurn = true;
  settleAsks(undefined);
  // 先记下「在生成」再做别的：这之后到点的来问一律不续。发出时刻取到之前先按最后一次请求算。
  const token = {};
  const gen = cacheGen;
  inflight.set(token, { at: last?.at ?? 0, gen });
  let result;
  try {
    // 缓存从请求发出时开始计时：在请求前取时刻。
    const sentAt = await $.clock.now();
    if (inflight.has(token)) inflight.set(token, { at: sentAt, gen });
    // 当前是哪个会话：和请求并行取，不耽误它；清空、切换后新会话的第一次请求时就是在这里认出来的。
    const sessionOfStep = $.session.id().catch(() => null);
    result = yield* next(e);
    const id = await sessionOfStep;
    // 请求期间换了会话、压缩、换了模型：这次请求属于旧缓存，不算。
    if (gen === cacheGen) {
      // 这次请求属于认出的这个会话：换了会话的话先把旧的清掉，再把它记成新会话的最后一次请求。
      if (id) enterSession(id, sentAt);
      const promptTokens = promptTokensOf(result?.usage);
      if (promptTokens > 0) last = { at: sentAt, promptTokens };
    }
  } finally {
    retire(token);
    // 状态变了（一次请求做完、或没做完就停了）：报一份。不等回复，免得耽误下一步。
    void report($).catch(() => {});
  }
  return result;
}

/**
 * 弹出确认（权限、提问、计划确认）：人可能走开了，算离开、开始倒计时。不改确认本身，原样交下去，也不在这里等作答：
 * 钩子有运行时限（真机 40 秒），等下去会被跳过并记一条错误。
 */
async function onAsk($, e, next) {
  const key = askKey(e.agent_id, e.tool_name, e.tool_input);
  if (!asks.has(key)) {
    asks.set(key, { at: await $.clock.now(), command: e.tool_name === "Bash" ? e.tool_input?.command : undefined, agentId: e.agent_id });
    void report($).catch(() => {});
  }
  return next(e);
}

/** 作答了：去掉这些确认，有去掉的就报一份。 */
function answered($, done) {
  let changed = false;
  for (const [key, ask] of asks) if (done(key, ask)) changed = asks.delete(key) || changed;
  if (changed) void report($).catch(() => {});
}

/**
 * Bash 命令批准后开始执行（真机验证在点下批准的那一刻）：回到楼里，命令跑多久都照常续。
 * 只挂 Bash：tool.run 挂在别的工具上会关掉网页抓取转后台等；Bash 上真机对照过，执行中的显示和转后台都不变。
 */
async function onRunBash($, e, next) {
  answered($, (key, ask) => ask.agentId === e.agentId && ask.command !== undefined && ask.command === e.command);
  return next(e);
}

/** 别的工具（改文件、提问、计划确认……）作答后很快做完：做完时回到楼里。并行的别的工具做完不算。 */
async function onToolDone($, e, next) {
  const key = askKey(e.agent_id, e.tool_name, e.tool_input);
  answered($, (k) => k === key);
  return next(e);
}

export const register = (on) => {
  on("session.start", async ($, e, next) => {
    const answer = await next(e);
    const id = await $.session.id().catch(() => null);
    if (id) enterSession(id, await $.clock.now());
    await report($);
    return answer;
  });
  on("turn.step", onStep);
  on("classic.PermissionRequest", onAsk);
  on("tool.run", { tool: "Bash" }, onRunBash);
  on("classic.PostToolUse", onToolDone);
  on("classic.PostToolUseFailure", onToolDone);
  on("turn.complete", async ($, e, next) => {
    const answer = await next(e);
    if (e.agentId !== undefined) {
      // 子代理一轮结束：多半是跑完了，不再续；还在等它自己派出去的子代理的，仍算在跑。
      if (agents.has(e.agentId)) await reportingAgents($, async () => (await dropFinishedAgents($)) ?? dropAgent(e.agentId));
      return answer;
    }
    // 一轮结束（含被打断）：主对话没有请求在进行了，还没收尾的一并收尾。
    retireAll();
    inTurn = false;
    settleAsks(undefined);
    turnEndAt = await $.clock.now();
    await report($);
    return answer;
  });
  on("session.compact", async ($, e, next) => {
    const answer = await next(e);
    // precompute 只是后台预算摘要，什么都不改；被否决的、子代理的也没压缩主对话。
    if (e.agentId === undefined && e.trigger !== "precompute" && !answer?.skip) {
      cacheReset();
      epoch += 1;
      // 自己按 imux 的话做的到期压缩报 endCompact（trigger 为 plugin），用户的 /compact、自动压缩报 compact。
      epochReason = compactingAtEnd && e.trigger === "plugin" ? "endCompact" : "compact";
      epochAt = await $.clock.now();
      await report($);
    }
    return answer;
  });
  on("session.end", async ($, e, next) => {
    // 清空、切换、退出：这个会话结束了，新会话的第一次请求时再认出它（见 onStep）。
    cancel();
    enterSession(null, await $.clock.now());
    inTurn = false;
    retireAll();
    await report($);
    return next(e);
  });
  on("classic.PostModelSwitch", async ($, e, next) => {
    if (e.from_model !== e.to_model) {
      cacheReset();
      epoch += 1;
      epochReason = "model";
      epochAt = await $.clock.now();
      await report($);
    }
    return next(e);
  });
};
