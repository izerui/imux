// imux 会话保温 mod：由 imux 用 `--plugin-dir` 加载进它启动的 Claude Code 会话。
//
// 规则全在 imux（keepalive/KeepaliveRules.kt，设计见 docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md）。
// mod 只做三件事：报告发生的事；按 imux 回复里的「几点再来问」定时来问；imux 说续时用 `$.model.fork` 重放主对话最后一次请求
// （工具全部拒绝、不进对话）。自己只守一条：主对话有请求正在进行（模型在生成）时不续——到点时只告诉 imux「正在生成，这次请求
// 几点发出」（imux 据此重新计时），续的回复回来时又在生成了就等这次请求结束再问。
//
// 和 imux 的通道是 HTTP：mod 是沙箱，不能读写文件，只能 `$.http.fetch`。地址和令牌复用 imux 给这个会话注入的
// IMUX_SESSION_URL、IMUX_SESSION_TOKEN；请求体顶层键 `imux_keepalive`。
//
// 这个文件只用纯 JavaScript 语法（也是合法的 TypeScript），测试在 Node 里直接加载它（KeepaliveModBehaviorTest）。
import { outcomeOf, parseReply, promptTokensOf } from "./decide.js";

const PROMPT =
  "[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. Reply with the single word ok.";

/** 主对话最后一次请求：发出时刻、前缀 Token。 */
let anchor = null;
/** 正在进行的主对话请求数（模型在生成）。 */
let generating = 0;
/** 正在进行的主对话请求的发出时刻。 */
let inflightAt = 0;
/** imux 说续时模型又在生成了：这次请求结束马上再问。 */
let pendingAsk = false;
let timer = undefined;
/** 定时编号：每次重排或取消都换新的，过期的回调和过期的问询核对不上就作废。 */
let generation = 0;

/** 向 imux 报一件事，返回它的回复；没有地址、请求失败、非 2xx、回复坏掉一律返回 null（不再问）。 */
async function post($, event) {
  const url = await $.env.get("IMUX_SESSION_URL");
  const token = await $.env.get("IMUX_SESSION_TOKEN");
  if (!url || !token) return null;
  // 事件自带 sessionId 时用它（会话结束时报的是结束的那个会话）。
  const sessionId = event.sessionId ?? (await $.session.id());
  try {
    const response = await $.http.fetch(url, {
      method: "POST",
      // imux 的会话入口与 MCP 共用，要求同时接受这两种类型，否则回 406。
      headers: { Authorization: "Bearer " + token, "Content-Type": "application/json", Accept: "application/json, text/event-stream" },
      body: JSON.stringify({ imux_keepalive: { ...event, sessionId } }),
    });
    return response.ok ? parseReply(response.text) : null;
  } catch {
    return null;
  }
}

function cancel() {
  generation += 1;
  timer?.cancel();
  timer = undefined;
}

/** 按回复排下一次来问；回复没有时刻就不排。 */
async function arm($, reply) {
  cancel();
  if (!reply || reply.wakeAt === null) return;
  const mine = generation;
  const now = await $.clock.now();
  if (mine !== generation) return;
  timer = $.clock.after(Math.max(0, reply.wakeAt - now), () => void wake($, mine));
}

async function wake($, mine) {
  if (mine !== generation) return;
  timer = undefined;
  if (generating > 0) return busy($);
  await ask($);
}

/** 到点时模型正在生成：不续，只告诉 imux 进行中请求的发出时刻（缓存从那时起重新计时），按回复再排。 */
async function busy($) {
  const current = anchor;
  if (!current) return;
  const mine = generation;
  const reply = await post($, { event: "ask", at: inflightAt, promptTokens: current.promptTokens, busy: true });
  if (mine !== generation) return;
  return arm($, reply);
}

/** 来问 imux：带上最后一次请求；回复说续就 fork，把结果报回去，再按回复排。 */
async function ask($) {
  const current = anchor;
  if (!current) return;
  const mine = generation;
  // 记下这次续的是哪个会话：续的过程中清空或切换了会话，结果也报给原来那个（imux 只认当前会话的结果）。
  const sessionId = await $.session.id();
  // 取会话 id 的工夫里会话结束了（/clear 等）：旧请求不拿去问新会话。
  if (mine !== generation || anchor !== current) return;
  const reply = await post($, { event: "ask", at: current.at, promptTokens: current.promptTokens, sessionId });
  if (mine !== generation) return;
  if (!reply || !reply.warm) return arm($, reply);
  // 回复回来时模型又在生成了：这次不续，等这次请求结束再问。
  if (generating > 0) {
    pendingAsk = true;
    return;
  }
  const sentAt = await $.clock.now();
  let result;
  try {
    result = await $.model.fork({ prompt: PROMPT });
  } catch {
    result = { isAnswered: false };
  }
  // 结果一律报回（续上的时刻、失败都要让 imux 知道）；只有「再排下一次」让给期间新排的定时。
  const outcome = outcomeOf({
    cacheRead: result?.usage?.cache_read_input_tokens ?? 0,
    promptTokens: current.promptTokens,
    answered: result?.isAnswered === true,
  });
  const after = await post($, { event: "result", outcome, at: sentAt, sessionId });
  if (mine !== generation) return;
  return arm($, after);
}

/** 会话结束、压缩、换模型：报给 imux，停止来问。 */
async function ended($, reason, sessionId) {
  cancel();
  anchor = null;
  pendingAsk = false;
  await post($, { event: "ended", reason, sessionId });
}

async function* onStep($, e, next) {
  if (e.agentId !== undefined) return yield* next(e);
  // 先记下「在生成」再做别的：这之后到点的定时一律等这次请求结束。
  generating += 1;
  let result;
  try {
    // 缓存从请求发出时开始计时：在请求前取时刻。
    const sentAt = await $.clock.now();
    inflightAt = sentAt;
    result = yield* next(e);
    const promptTokens = promptTokensOf(result?.usage);
    if (promptTokens > 0) anchor = { at: sentAt, promptTokens };
  } finally {
    generating -= 1;
    // imux 说续时正在生成：请求一结束马上再问（不等它，免得耽误下一步）。
    if (generating === 0 && pendingAsk) {
      pendingAsk = false;
      void ask($);
    }
  }
  return result;
}

const END_REASONS = { clear: "clear", resume: "resume" };

export const register = (on) => {
  on("session.start", async ($, e, next) => {
    const answer = await next(e);
    await arm($, await post($, { event: "hello" }));
    return answer;
  });
  on("turn.step", onStep);
  on("turn.complete", async ($, e, next) => {
    const answer = await next(e);
    if (e.agentId === undefined && anchor) {
      await arm($, await post($, { event: "turn", at: anchor.at, promptTokens: anchor.promptTokens }));
    }
    return answer;
  });
  on("session.compact", async ($, e, next) => {
    const answer = await next(e);
    // precompute 只是后台预算摘要，什么都不改；被否决的也没压缩。
    if (e.agentId === undefined && e.trigger !== "precompute" && !answer?.skip) await ended($, "compact");
    return answer;
  });
  on("session.end", async ($, e, next) => {
    await ended($, END_REASONS[e.reason] ?? "exit", e.sessionId);
    return next(e);
  });
  on("classic.PostModelSwitch", async ($, e, next) => {
    if (e.from_model !== e.to_model) await ended($, "model");
    return next(e);
  });
};
