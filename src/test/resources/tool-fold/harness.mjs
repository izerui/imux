// 折叠 mod 钩子测试用的假 Claude Code（ToolFoldHooksTest）。
// 同目录的 register.mjs 是 mod 的 register.ts 原样拷贝，fold.js 也是原样拷贝：这里跑的就是 Claude Code 实际加载的那份钩子。
// 假的 `$` 只给 mod 用到的那几样：版本、会话记录（可以卡在读到一半）、按版本写入的存储、重画。

export function deferred() {
  let resolve;
  const promise = new Promise((r) => (resolve = r));
  return { promise, resolve };
}

/** 让排着的异步步骤都走完（读记录、存断开点都不被等）。 */
export async function settle(rounds = 30) {
  for (let i = 0; i < rounds; i++) await new Promise((r) => setTimeout(r, 0));
}

/** 按版本写入的存储，同 `$.store`：每次读写都让出一下，两个终端的读写才会交错。[conflicts] 记被版本挡回去的写入次数。 */
export function createStore() {
  const data = new Map();
  const store = {
    data,
    conflicts: 0,
    async get(key, opts) {
      await settle(1);
      const held = data.get(key);
      if (opts && opts.isVersioned) return held ? { value: held.value, version: held.version } : { value: undefined, version: 0 };
      return held ? held.value : undefined;
    },
    async set(key, value, opts) {
      await settle(1);
      const current = data.has(key) ? data.get(key).version : 0;
      if (opts && opts.ifVersion !== undefined && opts.ifVersion !== current) {
        store.conflicts++;
        return { isSet: false, version: current };
      }
      data.set(key, { value, version: current + 1 });
      return { isSet: true, version: current + 1 };
    },
    async keys() {
      return [...data.keys()];
    },
    async delete(key) {
      return { isDeleted: data.delete(key) };
    },
  };
  return store;
}

export const NATIVE = "NATIVE";

/** 一次做完的终端命令，画出来是一行。 */
export const bash = (id) => ({
  tool: "Bash",
  tool_use_id: id,
  input: { command: "echo " + id },
  isRunning: false,
  isErrored: false,
  isInterrupted: false,
  output: { stdout: "" },
});

// 会话记录（api 格式）。
export const said = (text) => ({ role: "user", content: [{ type: "text", text }] });
export const ran = (...ids) => ({ role: "assistant", content: ids.map((id) => ({ type: "tool_use", id, name: "Bash", input: { command: id } })) });
export const results = (...ids) => ({ role: "user", content: ids.map((id) => ({ type: "tool_result", tool_use_id: id, content: "" })) });

let loads = 0;

/**
 * 加载一份新的 mod（各自的状态，像各自一个终端），注册它的钩子，配一个假的 `$`。
 * [version] 是 `$.session.version()` 报的 Claude Code 版本；为 null 时这个接口不存在（调用就抛错）。
 */
export async function loadMod({ store = createStore(), version = "2.1.352", hide = false } = {}) {
  globalThis.h ??= (type, props, ...children) => ({ type, props, children });
  const mod = await import("./register.mjs?load=" + ++loads);
  const hooks = [];
  mod.register((event, a, b) => hooks.push(b ? { event, match: a, fn: b } : { event, fn: a }));
  const world = { sessionId: "s1", transcript: [], gate: null, store, reads: 0, version, versionAsked: 0, versionGate: null };
  const fake = {
    session: {
      id: async () => world.sessionId,
      version: async () => {
        world.versionAsked++;
        if (world.versionGate) await world.versionGate.promise;
        if (world.version === null) throw new Error("$.session.version is not a function");
        return { version: world.version, base: world.version, builtAt: "" };
      },
      cwd: async () => "/p",
      // 读的是调用这一刻的记录；[world.gate] 不为空时卡在读到一半，等它放行。
      messages: async () => {
        world.reads++;
        const snapshot = JSON.parse(JSON.stringify(world.transcript));
        if (world.gate) await world.gate.promise;
        return snapshot;
      },
    },
    env: { get: async (key) => key === "IMUX_TOOL_HIDE" && hide ? "on" : undefined },
    clock: { now: async () => world.now ?? 0 },
    ui: { invalidate: () => {}, resolve: () => ({ Box: "Box", Text: "Text" }) },
    store,
  };
  const hook = (event, component) => {
    const found = hooks.find((x) => x.event === event && (component === undefined || (x.match && x.match.component === component)));
    if (!found) throw new Error("mod 没有注册 " + event + " " + (component ?? ""));
    return found.fn;
  };
  const m = {
    world,
    start: () => hook("session.start")(fake, {}, async () => ({})),
    step: (stream, extra = {}) => hook("turn.step")(fake, extra, () => stream),
    finish: (extra = {}) => hook("turn.complete")(fake, extra, async () => ({text:"answer"})),
    /** 同一个进程里换到会话 [id]（`/resume`、`/clear` 等）：Claude Code 不发事件，换了会话 id，接着把新会话的历史重画一遍。 */
    load: async (id, transcript, shown = []) => {
      world.sessionId = id;
      world.transcript = transcript;
      for (const call of shown) await m.lead(call);
    },
    call: (id, extra = {}, next = async () => ({})) => hook("tool.call")(fake, { tool: "Bash", tool_use_id: id, command: id, ...extra }, next),
    submit: (e, result = {}) => hook("prompt.submit")(fake, e, async () => result),
    render: (component, props, extra = {}) => hook("ui.render", component)(fake, { surface: "terminal", component, props, ...extra }, async () => NATIVE),
    /** 这次调用那一行开头画的：圆点「⏺ 」、「├ 」或「└ 」；照原样画时为 NATIVE。 */
    lead: async (id) => {
      const tree = await m.render("ToolUse", bash(id));
      // 连线和后面的空格分成两层 Text（见 register.ts 的 connector），这里拼回一串文字。
      const text = (node) => (typeof node === "string" ? node : (node?.children ?? []).map(text).join(""));
      return tree === NATIVE ? NATIVE : text(tree.children[0].children[0]);
    },
    saved: (sessionId = world.sessionId) => (store.data.has("breaks:" + sessionId) ? store.data.get("breaks:" + sessionId).value : null),
  };
  return m;
}
