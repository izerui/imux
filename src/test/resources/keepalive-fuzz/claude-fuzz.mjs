// 保温随机模拟的 Claude Code 一头（KeepaliveFuzzTest 调用）：真的保温 mod（register.mjs，每个种子各加载一份）跑在假的 Claude Code 里，
// 报告经真的 HTTP 发给测试里的模拟 imux（真的规则）。模拟器随机走一串操作，网络按模式随机丢报告、丢回复、扣住再乱序送到；
// 另记一份「实情」，每次真的续缓存时检查硬性条件，网络正常时另查「该保温时缓存不过期」「按钮与实情一致」。
//
// 环境变量：FUZZ_PORT（模拟 imux 的端口）、FUZZ_MODE、FUZZ_SEEDS、FUZZ_STEPS。模式：
// - calm：网络正常；查硬性条件，也查「该保温时缓存不过期」「按钮与实情一致」；
// - lossy：只丢报告（偶尔一份）；同样查这三样，刚丢过报告的一小段时间里按钮可以慢一拍，一分钟里接连丢了 3 份以上时那一次缓存过期不算；
// - faulty：丢报告、处理了却丢回复、扣住再乱序送到，续偶尔失败；只查硬性条件。
// 最后一行打印 {"violations": [...], "seen": {...}}。

const PORT = Number(process.env.FUZZ_PORT);
const MODE = process.env.FUZZ_MODE ?? "calm";
const SEEDS = Number(process.env.FUZZ_SEEDS ?? 20);
const STEPS = Number(process.env.FUZZ_STEPS ?? 300);
const CALM = MODE === "calm";
const LIVE = MODE === "calm" || MODE === "lossy"; // 查「该保温时缓存不过期」「按钮与实情一致」
const TTL = 300000; // 5 分钟档
const MIN = 60000;

// 排查用：/tmp/keepalive-fuzz-debug.json 写 {"seed": 1, "mode": "lossy"} 时只跑这一个种子，逐份打印报告和回复。
import { existsSync, readFileSync } from "node:fs";
const DEBUG = existsSync("/tmp/keepalive-fuzz-debug.json") ? JSON.parse(readFileSync("/tmp/keepalive-fuzz-debug.json", "utf8")) : null;
const violations = [];
const seen = {};
const count = (k) => (seen[k] = (seen[k] ?? 0) + 1);

/** 可复现的随机数（xorshift32）。 */
function rng(seed) {
  let s = (seed * 2654435761) >>> 0 || 1;
  return () => {
    s ^= s << 13; s >>>= 0;
    s ^= s >>> 17;
    s ^= s << 5; s >>>= 0;
    return s / 4294967296;
  };
}

async function control(body) {
  const res = await fetch(`http://127.0.0.1:${PORT}/control`, { method: "POST", body: JSON.stringify(body) });
  return res.json();
}

async function runSeed(seed) {
  const R = rng(seed + (CALM ? 0 : 100000));
  const pick = (xs) => xs[Math.floor(R() * xs.length)];
  const tab = `claude-${MODE}-${seed}`;
  const trace = [];
  const note = (s) => { trace.push(`${Math.round((now - t0) / 1000)}s ${s}`); if (trace.length > (DEBUG ? 100000 : 40)) trace.shift(); };
  const rel = (t) => (t === null || t === undefined ? "-" : Math.round((t - t0) / 1000) + "s");
  const fail = (what) => violations.push(`种子 ${seed}（${MODE}）：${what}\n最后几步：\n  ${trace.join("\n  ")}`);

  const t0 = 1_800_000_000_000;
  let now = t0;
  const timers = [];
  const handlers = {};
  let sessionCounter = 0;
  let currentSession = `S${seed}-0`;

  // ---- 网络：按模式丢报告、丢回复、扣住再送
  let pendingHttp = 0;
  const held = [];
  const faults = MODE === "calm" ? { drop: 0, loseReply: 0, hold: 0 }
    : MODE === "lossy" ? { drop: 0.1, loseReply: 0, hold: 0 }
    : { drop: 0.08, loseReply: 0.08, hold: 0.15 };
  const drops = []; // 丢报告的时刻（lossy 模式据此放宽）
  async function send(body) {
    pendingHttp += 1;
    try {
      const res = await fetch(`http://127.0.0.1:${PORT}/mcp`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-Now": String(now), "X-Tab": tab },
        body,
      });
      return { ok: res.ok, status: res.status, text: await res.text() };
    } finally {
      pendingHttp -= 1;
    }
  }
  async function transport(o) {
    if (DEBUG) {
      const e = JSON.parse(o.body).imux_keepalive;
      note(`  报 ${e.kind}#${e.seq} 会话=${e.sessionId} 进行中=${e.inTurn} 轮结束=${rel(e.turnEndAt)} 请求=${rel(e.last?.at)}/${e.last?.promptTokens ?? "-"} 生成中=${rel(e.busyAt)} 续=${e.warm ? rel(e.warm.at) + e.warm.outcome : "-"}`);
    }
    if (R() < faults.drop) { count("dropped"); drops.push(now); if (DEBUG) note("  （丢了）"); throw new Error("dropped"); }
    if (R() < faults.hold) {
      count("held");
      return new Promise((resolve, reject) => held.push(() => send(o.body).then(resolve, reject)));
    }
    const res = await send(o.body);
    if (DEBUG) { const rep = JSON.parse(res.text); note(`  回 #${rep.seq} 再来问=${rel(rep.wakeAt)} 续=${rep.warm}`); }
    if (R() < faults.loseReply) { count("replyLost"); throw new Error("reply lost"); }
    return res;
  }

  // ---- 实情
  const truth = {
    gen: 0, session: null, last: null, prompt: null, touched: null, inflight: null, turnEndAt: null, inTurn: false, askingAt: null, askChangedAt: -Infinity, modelAt: null,
    pickedAt: null, chosen: null, closed: false, closedAt: null, activityAt: null, until: null,
    auto: 30, min: 0, agent: null, spanChangedAt: -Infinity, minChangedAt: -Infinity, stop: null, failed: false, picked: null,
  };
  const span = () => (truth.closed ? null : truth.chosen ?? truth.auto);
  // 保安：一轮进行中（人在楼里）一直保温，按钮按缓存最后被用到的时刻（请求、续）倒数、到点也不停；
  // 一轮结束、停在确认上等人（人走了）或选时长后倒计时，到点停。
  function recompute() {
    const activity = Math.max(truth.turnEndAt ?? -Infinity, truth.askingAt ?? -Infinity, truth.pickedAt ?? -Infinity,
      working() ? truth.touched ?? -Infinity : -Infinity);
    if (activity > -Infinity && (truth.activityAt === null || activity > truth.activityAt)) {
      truth.activityAt = activity;
      const s = span();
      truth.until = s === null ? null : activity + s * MIN;
    }
    const used = Math.max(truth.turnEndAt ?? -Infinity, truth.pickedAt ?? -Infinity, truth.last ?? -Infinity);
    if (truth.stop && used > truth.stop.at) truth.stop = null;
    // 人在楼里时截止跟着缓存最后被用到的时刻走；子代理跑完、没开始新的一轮时，接着它往下倒。
    if (working() && span() !== null && truth.touched !== null) truth.until = Math.max(truth.touched, truth.pickedAt ?? -Infinity) + span() * MIN;
  }
  // 有子代理在跑（agent：{id, touched: 它的缓存最后被用到的时刻, inflight, prompt}）也算人在楼里：放到后台时主对话这一轮先结束。
  const working = () => (truth.inTurn || truth.agent !== null) && truth.askingAt === null;
  // 换模型的报告可能没到（紧跟着压缩时，imux 只看到压缩、留着换模型前选的时长）：用户说这种极端情况不处理，
  // 网络不可靠时，换模型之后、用户重新选时长之前，时长相关的检查不按实情查。
  const modelMaybeLost = () => !CALM && truth.modelAt !== null && (truth.pickedAt === null || truth.pickedAt < truth.modelAt) &&
    (MODE === "faulty" || drops.some((t) => t >= truth.modelAt && t - truth.modelAt < 60000));
  const covers = (at) => span() !== null && (working() || (truth.until !== null && at < truth.until));
  function sessionReset() {
    Object.assign(truth, { pickedAt: null, chosen: null, closed: false, closedAt: null, activityAt: null, until: null, stop: null, failed: false, picked: null });
  }
  function cacheReset() {
    truth.gen += 1;
    Object.assign(truth, { last: null, prompt: null, touched: null });
  }

  // ---- 假的 Claude Code
  const $ = {
    env: { get: async (k) => ({ IMUX_SESSION_URL: `http://127.0.0.1:${PORT}/mcp`, IMUX_SESSION_TOKEN: "t" })[k] },
    session: { id: async () => currentSession },
    clock: {
      now: async () => now,
      after: (ms, fn) => { const t = { at: now + ms, fn, cancelled: false, fired: false }; timers.push(t); return { cancel() { t.cancelled = true; } }; },
    },
    http: { fetch: async (url, o) => transport(o) },
    model: {
      fork: async () => {
        count("fork");
        const s = span();
        if (truth.inflight) fail("模型正在生成时续了缓存");
        if (truth.last === null) fail("续了已经作废、还没有新请求的缓存（换会话、压缩、换模型之后）");
        if (truth.closed) fail("用户已经点了关，还在续");
        // 网络乱序时，用户选的时长正好等于默认值算「跟着默认值」还是「自己选的」，要看 imux 当时收到了哪些报告：用户选过，就不算错。
        if (s === null && !(MODE === "faulty" && truth.picked !== null)) fail("没有保温时长（设置里关了默认值、会话也没选），还在续");
        else if (!covers(now)) {
          // 网络不可靠时，活动之后改过时长，imux 按收到报告时的时长算截止，和实情差一点不算错；用户选过时长，按选的时长算也不算错。
          const pickedUntil = truth.picked !== null && truth.activityAt !== null ? truth.activityAt + truth.picked * MIN : null;
          // 网络不可靠时，开始等人确认的那份报告丢了或晚到：imux 按「人还在楼里」多续一会儿，不算错。
          const excused = (MODE === "faulty" && pickedUntil !== null && now <= pickedUntil) || (!CALM && now - truth.askChangedAt < 60000) || modelMaybeLost();
          if (!excused && (CALM || truth.spanChangedAt < (truth.activityAt ?? -Infinity))) fail(`过了保温截止还在续（截止 ${truth.until === null ? "无" : Math.round((truth.until - t0) / 1000) + "s"}）`);
        }
        if (truth.prompt !== null && truth.prompt < truth.min) fail(`上下文 ${truth.prompt} 不到起步值 ${truth.min} 还在续`);
        if (truth.touched === null || now >= truth.touched + TTL) fail("续了已经过期的缓存");
        note("fork");
        if (MODE === "faulty" && R() < 0.05) { count("forkFailed"); return { isAnswered: false, reason: "api-error", status: 529 }; }
        const alive = truth.touched !== null && now < truth.touched + TTL;
        truth.touched = now; // 续的请求发出去了：缓存读到了或重新写了一遍，都算这一刻被用到
        recompute();
        const read = alive ? truth.prompt ?? 0 : 0;
        return { isAnswered: true, text: "ok", usage: { input_tokens: 10, cache_read_input_tokens: read, cache_creation_input_tokens: 0 } };
      },
      // 续子代理：它在跑、没在生成、缓存没过期，所属会话在保温
      complete: async ({ from }) => {
        count("agentWarm");
        const a = truth.agent;
        if (!a || a.id !== from.agentId) { fail("子代理已经跑完，还在续"); throw new Error("no such agent"); }
        if (a.inflight) fail("子代理正在生成时续了它");
        if (now >= a.touched + TTL) fail("续了子代理已经过期的缓存");
        if (truth.closed) fail("会话已经点了关，还在续子代理");
        if (truth.prompt !== null && truth.prompt < truth.min) fail("会话上下文不够、没保温，还在续子代理");
        if (CALM && !covers(now)) fail("会话过了保温截止，还在续子代理");
        note("续子代理");
        if (MODE === "faulty" && R() < 0.05) return { isAnswered: false, reason: "api-error", status: 529 };
        a.touched = now;
        return { isAnswered: true, text: "ok", usage: { input_tokens: 10, cache_read_input_tokens: a.prompt, cache_creation_input_tokens: 0 } };
      },
    },
    agent: { list: async () => (truth.agent ? [{ id: truth.agent.id, status: "running", lastRequest: { cacheTtl: "5m" } }] : []) },
  };
  const mod = await import(`./register.mjs?seed=${seed}-${MODE}`);
  mod.register((name, matcher, hook) => { handlers[name] = hook ?? matcher; });

  /** 等一件事做完；网络不可靠时它可能卡在被扣住的报告上，边等边放出扣住的报告。 */
  async function drive(p) {
    let done = false;
    p.then(() => { done = true; }, () => { done = true; });
    while (!done) {
      await settle();
      if (done) break;
      if (held.length > 0) await release();
      else await new Promise((r) => setTimeout(r, 2));
    }
    return p;
  }

  async function settle() {
    for (let round = 0; round < 400; round++) {
      await new Promise((r) => setImmediate(r));
      if (pendingHttp > 0) { await new Promise((r) => setTimeout(r, 1)); continue; }
      let quiet = true;
      for (let i = 0; i < 8; i++) {
        await new Promise((r) => setImmediate(r));
        if (pendingHttp > 0) { quiet = false; break; }
      }
      if (quiet) return;
    }
  }

  // ---- 网络正常时的检查：该保温时缓存不过期；按钮与实情一致
  let keepSince = null;
  function shouldKeep() {
    const s = span();
    return s !== null && covers(now) && truth.last !== null && truth.stop === null && !truth.failed &&
      (truth.prompt === null || truth.prompt >= truth.min);
  }
  async function check() {
    if (!LIVE) return;
    // 丢过报告、最后一次活动之后又改过时长：截止按 imux 收到报告时的时长算，和实情可能不一样，这段时间不按实情查，等下一次活动。
    if ((!CALM && truth.spanChangedAt >= (truth.activityAt ?? Infinity)) || modelMaybeLost()) { keepSince = null; return; }
    const recentDrops = drops.filter((t) => now - t < 60000).length;
    // 会话一直在保温、它自己的缓存也活着：在跑的子代理的缓存不该过期
    const a = truth.agent;
    if (a && !a.inflight && !a.failed && now >= a.touched + TTL - 5000 && keepSince !== null && keepSince <= a.touched + TTL - 45000 && shouldKeep() && !truth.inflight && now < truth.touched + TTL - 5000) {
      if (recentDrops < 3) fail("会话在保温，在跑的子代理的缓存却过期了");
      a.failed = true;
    }
    const keep = shouldKeep();
    if (keep && keepSince === null) keepSince = now;
    if (!keep) keepSince = null;
    // imux 提前 5 秒算过期；保温开着至少 40 秒（来问一次的间隔加余量）才算它来得及续。
    if (keep && truth.touched !== null && now >= truth.touched + TTL - 5000 && keepSince <= truth.touched + TTL - 45000 && !truth.inflight) {
      if (recentDrops < 3) fail("该保温时缓存过期了");
      truth.failed = true; // 这一次（不管算不算错）只报一回，等下一次活动
    }
    if (drops.some((t) => now - t < 40000)) return; // 刚丢过报告：按钮可以慢一拍
    const view = await control({ op: "view", tab, now });
    const alive = truth.touched !== null && now < truth.touched + TTL - 10000;
    if (keep && alive && !truth.inflight) {
      if (view.kind !== "On") fail(`该保温时按钮显示 ${view.kind}（${view.stop ?? ""}）`);
      else {
        // 一轮进行中也倒数：截止随每次请求、每次续往后挪
        const until = working() ? Math.max(truth.touched, truth.pickedAt ?? -Infinity) + span() * MIN : truth.until;
        if (view.until !== until) fail(`按钮截止 ${(view.until - t0) / 1000}s，实情 ${(until - t0) / 1000}s`);
      }
    }
    const off = !covers(now) || truth.last === null ||
      (truth.prompt !== null && truth.prompt < truth.min);
    if (off && view.kind === "On") fail("不该保温时按钮显示保温中");
  }

  // ---- 操作
  let step = null; // 主对话进行中的请求
  async function startRequest() {
    let resolve; const gate = new Promise((r) => { resolve = r; });
    async function* next() { return await gate; }
    truth.inflight = { start: now, gen: truth.gen }; truth.inTurn = true; truth.askingAt = null;
    truth.touched = now; recompute();
    const it = handlers["turn.step"]($, {}, next);
    step = { resolve, p: it.next() };
    step.p.catch(() => {});
    note("请求开始");
    await settle();
  }
  async function finishRequest(prompt) {
    const s = step; step = null;
    const f = truth.inflight; truth.inflight = null;
    s.resolve(prompt === null ? {} : { usage: { input_tokens: prompt, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 } });
    await drive(s.p);
    // 新会话在它的第一次请求（做没做完都算）时认出来
    if (f.gen === truth.gen && truth.session === null) truth.session = currentSession;
    if (prompt !== null && f.gen === truth.gen) {
      truth.last = f.start; truth.prompt = prompt; truth.failed = false;
      recompute();
    } else if (prompt === null && f.gen === truth.gen && truth.last !== null && f.start > truth.last) {
      // 发出去了却没做完：也算这份缓存最后被用到、也算一次活动（上下文大小沿用）
      truth.last = f.start;
      recompute();
    }
    note(prompt === null ? "请求没做完就停了" : `请求做完 ${prompt}`);
    await settle();
  }
  async function turnComplete() {
    if (step) {
      if (R() < 0.5) await finishRequest(null);
      else {
        // 被打断后 Claude Code 不再让这次请求走完：一轮结束时由 mod 一并收尾，记法与没做完就停了相同
        const f = truth.inflight; step = null; truth.inflight = null;
        if (f.gen === truth.gen && truth.last !== null && f.start > truth.last) { truth.last = f.start; recompute(); }
        note("请求被丢下");
      }
    }
    await drive(handlers["turn.complete"]($, { reason: "answer" }, async () => ({ text: "" })));
    truth.turnEndAt = now; truth.inTurn = false; truth.askingAt = null; truth.failed = false; recompute();
    count("turnEnd"); note("一轮结束");
    await settle();
  }
  async function sessionEnd(midRequest = false) {
    if (step && !midRequest) await turnComplete();
    await drive(handlers["session.end"]($, { reason: pick(["clear", "resume"]), sessionId: currentSession }, async () => ({})));
    // 会话空着时又清空一次：还是空着，用户在按钮上为接下来的会话做的选择不清掉
    cacheReset();
    if (truth.session !== null) sessionReset();
    truth.session = null; truth.turnEndAt = null; truth.inTurn = false; truth.askingAt = null; truth.modelAt = null; truth.agent = null;
    sessionCounter += 1; currentSession = `S${seed}-${sessionCounter}`;
    count("sessionEnd"); note("换会话");
    await settle();
  }
  async function compact() {
    if (step) await turnComplete();
    await drive(handlers["session.compact"]($, { trigger: "manual" }, async () => ({})));
    cacheReset(); truth.stop = { at: now };
    count("compact"); note("压缩");
    await settle();
  }
  async function modelSwitch() {
    if (step) await turnComplete();
    await drive(handlers["classic.PostModelSwitch"]($, { from_model: "a", to_model: "b" }, async () => ({})));
    cacheReset(); sessionReset(); truth.stop = { at: now }; truth.spanChangedAt = now; truth.modelAt = now; recompute();
    count("model"); note("换模型");
    await settle();
  }
  // 停在确认上等人：算人离开，开始倒计时；批准了、命令开始执行的那一刻回到楼里。
  async function askPermission() {
    await drive(handlers["classic.PermissionRequest"]($, { tool_name: "Bash", tool_input: { command: "make", description: "build" } }, async () => ({})));
    truth.askingAt = now; truth.askChangedAt = now; recompute();
    count("ask"); note("弹出确认");
    await settle();
  }
  async function answerPermission() {
    await drive(handlers["tool.run"]($, { tool: "Bash", command: "make", description: "build", tool_use_id: "t" }, async () => ({})));
    truth.askingAt = null; truth.askChangedAt = now; recompute();
    count("answer"); note("批准，命令开始执行");
    await settle();
  }
  // 子代理：没有就开始一个；有就再发一次请求，或跑完。所属会话在不在保温由主对话决定，它自己的请求不改主对话的缓存。
  let agentCounter = 0;
  async function subagent() {
    if (truth.agent && R() < 0.4) return subagentDone();
    // 会话还空着（刚清空）时没有子代理可派
    if (truth.session === null) return;
    const fresh = truth.agent === null;
    if (fresh) { agentCounter += 1; truth.agent = { id: `a${agentCounter}`, touched: now, inflight: false, prompt: 30000 }; truth.askChangedAt = now; }
    const a = truth.agent;
    a.inflight = true; a.touched = now; a.failed = false;
    let resolve; const gate = new Promise((r) => { resolve = r; });
    async function* next() { return await gate; }
    const p = handlers["turn.step"]($, { agentId: a.id }, next).next();
    recompute();
    await settle();
    resolve({ usage: { input_tokens: a.prompt, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 } });
    await drive(p); a.inflight = false;
    count("agent"); note(fresh ? "子代理开始" : "子代理又一次请求");
    await settle();
  }
  async function subagentDone() {
    const id = truth.agent.id;
    recompute(); truth.agent = null; truth.askChangedAt = now;
    await drive(handlers["turn.complete"]($, { agentId: id, reason: "answer" }, async () => ({ text: "" })));
    count("agentDone"); note("子代理跑完");
    await settle();
  }
  async function enable() {
    const minutes = pick([15, 30, 60]);
    await control({ op: "enable", tab, now, minutes });
    truth.chosen = truth.chosen === null && minutes === truth.auto ? null : minutes;
    truth.picked = minutes;
    truth.closed = false; truth.closedAt = null; truth.stop = null; truth.failed = false;
    truth.pickedAt = now; truth.activityAt = now; truth.until = now + minutes * MIN; truth.spanChangedAt = now;
    count("enable"); note(`选 ${minutes} 分钟`);
    await settle();
  }
  async function disable() {
    await control({ op: "disable", tab, now });
    Object.assign(truth, { chosen: null, closed: true, closedAt: now, until: null, stop: null, picked: null });
    truth.spanChangedAt = now;
    count("disable"); note("点关");
    await settle();
  }
  async function settings() {
    const auto = pick([null, 15, 30, 60]);
    const min = pick([0, 0, 100000]);
    await control({ op: "settings", auto, minTokens: min });
    if (auto !== truth.auto) truth.spanChangedAt = now;
    if (min !== truth.min) truth.minChangedAt = now;
    truth.auto = auto; truth.min = min;
    count("settings"); note(`设置：默认 ${auto ?? "关"}，起步 ${min}`);
    await settle();
  }
  async function advance(ms) {
    const target = now + ms;
    while (now < target) {
      const chunk = Math.min(target - now, 15000);
      const stop = now + chunk;
      for (;;) {
        const due = timers.filter((t) => !t.cancelled && !t.fired && t.at <= stop).sort((a, b) => a.at - b.at)[0];
        if (!due) break;
        now = Math.max(now, due.at); due.fired = true; due.fn(); await settle();
      }
      now = stop;
      await settle();
      await check();
    }
  }
  async function release() {
    if (held.length === 0) return;
    const i = Math.floor(R() * held.length);
    const [go] = held.splice(i, 1);
    go(); count("released"); await settle();
  }

  await control({ op: "launch", tab, agent: "CLAUDE", now });
  await control({ op: "settings", auto: 30, minTokens: 0 });
  await drive(handlers["session.start"]($, {}, async () => ({})));
  truth.session = currentSession; // 启动时的报到就带着当前会话
  await settle();

  for (let i = 0; i < STEPS; i++) {
    // 两件事不会落在同一毫秒：先后分明（换会话、换模型之后才点的选择，规则据时刻留下）
    await advance(1);
    const r = R();
    if (step) {
      // 一次请求最长 1 分钟：更长的会在请求过程中过期，不在这里模拟。
      if (now - truth.inflight.start > 50000 || r < 0.5) await finishRequest(pick([20000, 60000, 120000, 150000]));
      else if (r < 0.55) await finishRequest(null);
      else if (r < 0.6) await turnComplete();
      else if (r < 0.61) await sessionEnd(true); // 请求还没做完就换了会话：它做完时属于旧会话
      else if (r < 0.65) await subagent();
      else await advance(Math.floor(R() * 20000));
    } else if (r < 0.22) await startRequest();
    else if (r < 0.34) { if (truth.turnEndAt === null || R() < 0.6) await turnComplete(); else await advance(30000); }
    else if (r < 0.66) await advance(R() < 0.85 ? Math.floor(R() * 330000) : Math.floor(R() * 4200000));
    else if (r < 0.68) await sessionEnd();
    else if (r < 0.70) await compact();
    else if (r < 0.715) await modelSwitch();
    else if (r < 0.76) await enable();
    else if (r < 0.78) await disable();
    else if (r < 0.81) await settings();
    else if (r < 0.83) await subagent();
    else if (r < 0.87 && truth.inTurn) await (truth.askingAt === null ? askPermission() : answerPermission());
    else if (!CALM && r < 0.93) await release();
    else await advance(Math.floor(R() * 60000));
  }
  while (held.length > 0) await release();
}

for (let seed = DEBUG ? DEBUG.seed : 1; seed <= (DEBUG ? DEBUG.seed : SEEDS); seed++) {
  try {
    await runSeed(seed);
  } catch (e) {
    violations.push(`种子 ${seed}（${MODE}）：模拟器出错 ${e && e.stack}`);
  }
  if (violations.length > 5) break;
}
if (DEBUG) for (const v of violations) console.error(v);
console.log(JSON.stringify({ violations, seen }));
