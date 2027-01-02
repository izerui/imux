// imux 工具显示 mod：折叠时在记录里画摘要，隐藏时把最近一次调用留到正文开始。
//
// 参照 Freehand，工具调用从开始到做完始终只占一行：做了什么，行尾在跑时「…」，做完换成 ✓ / ✗ 加用时（写文件、改文件写改了几行）。
// 终端命令写了用途说明时占两行：第一行说明，第二行缩进写命令；没写说明时命令占那一行。
// 同一轮里连着的几次调用（中间没有 Claude 说话）仍各占一行，用树形连线串起来（第一行圆点，后面 ├ / 最后一行 └）；Claude 一说话就另起一串。
// 连线按会话记录算，会话重新打开后也一样。
// 输出、出错原因都不显示，按 ctrl+o（Claude Code 的完整记录）或用 `--verbose` 时一律交回 Claude Code 原样画，什么都看得到。
// 只改 Claude Code 自己终端界面里的画法；同一个会话在手机 App、桌面 App 等别的界面上照原样。
// 模型还在写命令时先不画，免得先冒一行只有「Bash」的行。
// 只改画法：命令怎么执行、模型读到什么、记录里存了什么都不变。子任务、提问、计划与确认照原样，并把前后的调用隔开。
//
// 文案由 imux 按界面语言放进环境变量 IMUX_TOOL_FOLD_TEXTS（JSON），缺省英文，见 fold.js。
// 同名的独立版（github.com/izerui/imux-tool-fold，代码各自维护）给不用 imux 的人装：imux 带上这一份时，Claude Code 只加载
// `--plugin-dir` 先到的这份，装的那份不加载；imux 关了折叠时那份看到环境变量 IMUX_TOOL_FOLD=off 自己让位；
// 装的那份万一排在这份前面（组织统一下发），看到 on 会顶上折叠，并改用 IMUX_TOOL_FOLD_TEXTS 的文案。
// 这一份不看那边，也不要加按插件名让位的判断（同名之下认出的是自己）。
// 版本：mod 自己问 Claude Code 的版本（`$.session.version()`，进程内的调用，不起进程），不到 fold.js 的 MIN_ENGINE 就什么都不改。
// imux 不用事先查版本，开着开关就带上 mod，第一次打开也能折叠。为此 mod 只用 2.1.286（Claude Code 默认加载 mod 的第一版）就认识的
// 事件和 `$` 调用：用了旧版不认识的事件（例如换会话的 `session.load`），旧版会拒收整个 mod，并在会话开头显示一行加载失败。
// 换会话因此不靠事件，由 [current] 比对会话 id 自己发现。
// 这个文件只用纯 JavaScript 语法（也是合法的 TypeScript），元素用全局 `h` 拼，不写 JSX：测试把它原样拷成 .mjs，
// 在 Node 里用假的 `$` 把每个钩子跑一遍（ToolFoldHooksTest）。Claude Code 要求钩子和用到 `$` 的函数都写在这个入口文件的顶层，
// 所以状态也放在文件顶层；测试每次加载一份新拷贝，互不影响。
import { createRunLayout, engineSupported, parseTexts, phaseOf, summarize } from "./fold.js";
import { activityTool, rowAction } from "./display.js";

/** 这个 Claude Code 能不能折叠：第一次问时查版本，之后用记下的结果。查不到（接口没有、出错）按不能，照原样画。 */
let engine = null;
let mode = "native";

async function supported($) {
  if (engine === null) {
    engine = (async () => {
      try {
        const version = (await $.session.version())?.version;
        if (engineSupported(version)) mode = (await $.env.get("IMUX_TOOL_HIDE")) === "on" ? "hide" : "fold";
      } catch {
        mode = "native";
      }
      return mode !== "native";
    })();
  }
  return engine;
}

/** 每次调用的起止时刻（按 tool_use_id），画那一行时算用时。会话里调用多，只留最近这些。 */
const timings = new Map();
const MAX_TIMINGS = 500;

let texts = null;

async function cwdOf($) {
  const state = await current($);
  if (state.cwd === null) state.cwd = (await $.session.cwd()) ?? "";
  return state.cwd;
}

async function textsOf($) {
  if (texts === null) texts = parseTexts(await $.env.get("IMUX_TOOL_FOLD_TEXTS"));
  return texts;
}

function remember(id, timing) {
  timings.set(id, timing);
  if (timings.size > MAX_TIMINGS) timings.delete(timings.keys().next().value);
}

/** 这次调用的用时：从 Claude Code 收到调用到拿到结果（包括它前后跑的钩子）；没记到为 undefined。 */
function durationOf(id) {
  const timing = timings.get(id);
  return timing && timing.end !== undefined ? timing.end - timing.start : undefined;
}

/**
 * 插件的状态按各自的寿命分开放：
 * - 跟着会话走的（连线、读记录到哪、找过的调用、插话、工程目录）放在 [session] 里，`/resume`、`/clear` 等换会话时整个换新（见 [current]）；
 * - 跟着画面走的（是不是 ctrl+o 的完整记录）插件不记，每一行看自己身上的标记，见 [rowAction]；
 * - 用时按调用 id 记在 [timings]，id 不会重复，不用分会话。
 *
 * 连着的几次调用用连线串起来：第一行圆点，后面的 ├，最后一行 └。谁和谁连成一串按会话记录算（见 fold.js 的 createRunLayout），
 * 不看屏幕上画的顺序。记录先读一大段，之后只读最近的；有新的调用接上来时请 Claude Code 重画，让前一行从 └ 改成 ├。
 * 会话打开时，Claude Code 在插件加载好之前就按原样画了历史记录；第一次读完记录后也重画一次，把那些行换成一行一行的样子。
 */
function newSession(id) {
  return {
    /** 这是哪个会话（`$.session.id()`）。 */
    id,
    latest: null,
    layout: createRunLayout(),
    /** 正在读记录（同一时刻只读一次）。 */
    syncing: null,
    /** 这个会话的记录完整读过一遍没有。 */
    synced: false,
    /** 正在读的时候又有人要读：读完再补读一遍。 */
    again: false,
    /** 记录里找过一次还没找到的调用（子任务里的调用不在主会话记录里）：不再为它读记录，等下一次调用开始时一起读。 */
    looked: new Set(),
    /** 用户在一轮中途插了话、还没有主会话的调用接在它后面：下一次主会话开始的调用另起一串。 */
    interjected: false,
    cwd: null,
  };
}

let session = newSession(undefined);

/**
 * 当前会话的状态。同一个进程里换了会话（`/resume`、`/clear`、`/branch`、`/rewind` 等，它们不再发 session.start），
 * 会话 id 跟着变：这时把状态整个换新，下一次读记录就按新会话完整读一遍、读回它存的插话断开点。
 * 换会话后 Claude Code 会把新会话的历史重画一遍，画每一行时都经过这里，所以不用等下一次调用就能发现。
 */
async function current($) {
  const id = await $.session.id();
  if (session.id !== id) session = newSession(id);
  return session;
}

/** 第一次读多少条（会话打开时的历史记录）；再早的调用记录里找不到，按单独一串画（圆点开头）。 */
const FIRST_READ = 4096;
/** 之后每次读最近多少条：这一格式会自动往前补到一条用户发的话，正在进行的这一轮总能读全。 */
const RECENT_READ = 40;
const MAX_LOOKED = 2000;

/**
 * 读当前会话最近的记录，重算连线。有调用的开头变了、或第一次读完时请 Claude Code 重画。读到一半换了会话，结果只落在旧会话上。
 * 同一时刻只读一次；读的过程中又有人要读（新的调用已经开始，正在读的那次可能读不到它），读完再补读一遍，直到没人再要。
 * 等着的人拿到的是补读之后的结果——只复用正在读的那次，新开始的调用会一直按单独一串画，这一轮结束就错着留下。
 */
async function sync($) {
  const state = await current($);
  if (state.syncing) {
    state.again = true;
    return state.syncing;
  }
  state.syncing = (async () => {
    try {
      do {
        state.again = false;
        if (!state.synced) for (const id of await savedBreaks($, state.id)) state.layout.breakBefore(id);
        const messages = await $.session.messages({ as: "api", last: state.synced ? RECENT_READ : FIRST_READ });
        if (state !== session) return;
        const changed = state.layout.apply(messages);
        if (changed || !state.synced) {
          state.synced = true;
          $.ui.invalidate("ui.render");
        }
      } while (state.again);
    } catch {
      // 读不到记录时照旧画，只是连线可能不全。
    } finally {
      state.syncing = null;
    }
  })();
  return state.syncing;
}

/**
 * 这次调用开头画什么：`lead` 为空画圆点，否则是那段连线；`more` 为这一串里它后面还有调用（它下面的命令行画 │ 接下去）。
 * 记录里还没有它就读一次最近的记录。还是没有（子任务里的调用）按单独一串画（圆点开头，后面没有）。
 */
async function leadOf($, id) {
  const state = await current($);
  let lead = state.layout.lead(id);
  if (lead === undefined && !state.looked.has(id)) {
    state.looked.add(id);
    if (state.looked.size > MAX_LOOKED) state.looked.delete(state.looked.values().next().value);
    await sync($);
    lead = state.layout.lead(id);
  }
  return { lead: lead === "middle" ? MIDDLE : lead === "last" ? LAST : "", more: state.layout.continues(id) };
}

const BULLET = "⏺ ";
const MIDDLE = "├ ";
const LAST = "└ ";
/**
 * 命令那一行开头：这一串后面还有调用时用 │ 把连线接下去，否则空着（[INDENT]）；再画一个小圆点（[COMMAND_MARK]），
 * 命令比上一行的说明往里三格，一眼看出这一行是命令、属于上面那次调用。
 * 占的格数照着 Claude Code 自己的附属行（`  ⎿  Loaded CLAUDE.md`，记号在第 3 格、文字在第 6 格）：这种行会夹在一串调用中间，
 * mod 没有能改它的部件（`RenderComponent` 里没有），画不了也补不上 │，只能让自己的命令行和它对齐。真机 2.1.352 量的。
 */
const THROUGH = "│ ";
const INDENT = "  ";
const COMMAND_MARK = "·  ";
const COLORS = { ok: "success", failed: "error", interrupted: "warning", background: "suggestion" };
/**
 * 整行文字的颜色：主题里次要文字的灰（`inactive`，和 Claude Code 自己「Crunched for 7s」那行同一级），比 Claude 的回复弱一档，
 * 工具调用退到背景里，不和回复抢眼。用主题的名字而不写死颜色：Claude Code 按用户选的明暗主题各给一种，切换主题跟着变。
 * 说明和命令两行同色，都不用更淡的 `subtle`：它在暗色主题里接近背景，普通终端（zsh 等，不调对比度）里几乎看不见；
 * JetBrains 终端开着「最低对比度」会把它调亮，才显得看得清，两边观感差很多。
 */
const ROW_COLOR = "inactive";
/**
 * 一行最多占终端宽度的几成：接近一整行，只在右边留一小截，不把文字一直挤到终端的最右边；放不下时这一行提前截断。
 * 按比例而不是固定留几格：窄的终端留得少，宽的留得多。这一行写多长只由它定，文字本身不再按字数截。
 * 说明一行、命令一行时两行各按它截。行尾的状态总留在行内，放宽也挤不掉它。
 */
const ROW_SHARE = 0.95;

/**
 * 一行几格：终端宽度（`e.viewport.columns`，终端变宽变窄时 Claude Code 会重画）的 [ROW_SHARE]；不知道终端多宽时为 undefined，
 * 不限宽，交给终端自己截。
 * 不给 Box 写 `width: "80%"`：Claude Code 的排版按装这一行的那个框算百分比，那个框又按内容定宽，
 * 结果一行只剩半截（真机：90 格的终端里一行只画到 47 格）。所以按格数算好再写死。
 */
function rowWidth(e, available) {
  const columns = e.viewport?.columns;
  if (typeof columns !== "number" || columns <= 0) return available;
  return Math.min(available ?? columns, Math.floor(columns * ROW_SHARE));
}

/**
 * 连线（├ / └ / │）和它后面的空格分开画：连线上色，空格不上色，让连线和后面的文字在终端里断成两段颜色。
 * JetBrains 终端开着「最低对比度」时会把太暗的字调亮，但一段同色文字里只要有制表符（├ └ 这类，U+2500–U+259F）就整段不调
 * （终端插件 262 的 `TerminalUiUtils.shouldIgnoreContrastAdjustment`）。连线和文字同色连成一段时，刚画出的那行整行不调、显得很暗；
 * 下一次调用接上来，Claude Code 只把那一格从 └ 改写成 ├，这一段被切开，后面的文字又被调亮，于是同一串里最后一行总比别的暗。
 * 中间隔一个不上色的空格，文字那段从一开始就不含制表符，每行都一样调亮。
 */
function connector(Text, lead) {
  return h(Text, {}, h(Text, { color: ROW_COLOR }, lead.trimEnd()), " ");
}

/**
 * 一次调用画成的样子：
 * - 第一行：开头的圆点或连线、做了什么、行尾的状态。做了什么放不下时截掉，行尾的状态总留着；
 * - 终端命令写了用途说明时（[line.detail] 不空）第一行写说明，下面再画一行，小圆点开头、缩进写命令，放不下的部分截掉；
 *   命令那行开头在这一串后面还有调用时画 │ 把连线接下去（[more]），否则空着。没写说明时命令就在第一行，没有第二行。
 * 每行最多 [width] 格（见 [rowWidth]）。
 * 文字（连线、做了什么、命令、行尾用时和状态）不论做没做完一律 [ROW_COLOR]；只留两处颜色报信：
 * 圆点和行尾记号（✓ 绿、✗ 红、已中断黄、转到后台 ↗ 蓝，没做完灰），以及失败的退出码红色。
 * [lead] 为空时画圆点（一串的第一行），否则画这段连线。
 */
function callRows(Box, Text, line, { lead, more, marginTop = lead ? 0 : 1 }, width) {
  const pending = line.state === "pending";
  const bullet = lead ? connector(Text, lead) : h(Text, { color: COLORS[line.state], dimColor: pending }, BULLET);
  const tail =
    line.mark || line.status
      ? h(
          Text,
          {},
          "  ",
          line.mark ? h(Text, { color: COLORS[line.state], dimColor: pending }, line.mark + (line.status ? " " : "")) : "",
          line.status ? h(Text, { color: line.state === "failed" ? "error" : ROW_COLOR }, line.status) : "",
        )
      : null;
  const head = h(
    Box,
    { flexDirection: "row", width, marginTop: line.detail ? 0 : marginTop },
    h(Box, { flexShrink: 0 }, bullet),
    h(Box, { flexShrink: 1 }, h(Text, { color: ROW_COLOR, wrap: "truncate-end" }, line.label)),
    tail ? h(Box, { flexShrink: 0 }, tail) : null,
  );
  if (!line.detail) return head;
  const command = h(
    Box,
    { flexDirection: "row", width },
    h(Box, { flexShrink: 0 }, more ? connector(Text, THROUGH) : h(Text, {}, INDENT)),
    h(Box, { flexShrink: 0 }, h(Text, { color: ROW_COLOR }, COMMAND_MARK)),
    h(Box, { flexShrink: 1 }, h(Text, { color: ROW_COLOR, wrap: "truncate-end" }, line.detail)),
  );
  return h(Box, { flexDirection: "column", marginTop }, head, command);
}

/** 一次调用：开头按在这一串里的位置画圆点、├ 或 └；有说明的终端命令多一行命令。 */
async function draw($, e, id, line) {
  const { Box, Text } = $.ui.resolve(e);
  return callRows(Box, Text, line, await leadOf($, id), rowWidth(e));
}

// 一轮只占一个位置。新调用直接替换，旧调用晚返回也不能改写这一行。
async function showWhileRunning($, e, next) {
  const { tool, tool_use_id: id, agentId, requestMeta, ...input } = e;
  if (agentId !== undefined || !activityTool(tool)) return next(e);
  const state = await current($);
  const call = { line: summarize({ tool, input }, undefined, undefined, state.cwd) };
  state.latest = call;
  $.ui.invalidate("ui.render");
  const start = await $.clock.now();
  let result;
  try {
    result = await next(e);
    return result;
  } finally {
    if (state === session && state.latest === call) {
      const elapsed = (await $.clock.now()) - start;
      const output = result?.result ?? result?.text ?? null;
      const isErrored = !result || result.isError || result.deny !== undefined;
      call.line = summarize({ tool, input, output, isErrored }, elapsed, await textsOf($), state.cwd);
      $.ui.invalidate("ui.render");
    }
  }
}

async function renderRow($, e, next) {
  if (!(await supported($))) return next(e);
  const action = rowAction(mode, e);
  if (action === "native") return next(e);
  const { Box, Text } = $.ui.resolve(e);
  if (action === "empty") return h(Box, {});
  // 活动行占用 AbovePrompt 时让原生 Spinner 让位。
  if (action === "activity" || action === "spinner") {
    const call = (await current($)).latest;
    if (!call) return next(e);
    if (action === "spinner") return h(Box, {});
    const line = { ...call.line, label: call.line.label.replace(/\s+/g, " "), detail: undefined };
    return callRows(Box, Text, line, { marginTop: 0 }, rowWidth(e, e.props.bodyColumns));
  }

  // 单次调用和 Claude Code 合成的组共用一套排版，参数还没写好时先留空。
  const calls = e.component === "ToolGroup" ? e.props.calls : [e.props];
  const ready = calls.filter(call => call.tool_use_id && phaseOf(call) !== "writing");
  if (!ready.length) return h(Box, {});
  const t = await textsOf($);
  const dir = await cwdOf($);
  const rows = [];
  for (const call of ready) {
    const id = call.tool_use_id;
    rows.push(await draw($, e, id, summarize(call, durationOf(id), t, dir)));
  }
  return rows.length === 1 ? rows[0] : h(Box, { flexDirection: "column" }, ...rows);
}

/**
 * 插话后另起一串的那些调用，按会话存下来（`$.store` 跨会话、跨终端保留）：插话不在会话记录里，会话重新打开时屏幕上照样有那一行，
 * 不存的话连线又会从它上面穿过去。
 * 每个会话一个键，各写各的：所有会话放在一个键里时，两个终端同时保存，后写的会把先写的整份冲掉。
 * 同一个键用按版本写入（`ifVersion`），写时发现被别人改过就重读、合并再写。
 * 每个会话最多 [MAX_SAVED_BREAKS] 个；只留最近建的 [MAX_SAVED_SESSIONS] 个会话的键，多了删最早的。
 */
const BREAKS_PREFIX = "breaks:";
const MAX_SAVED_SESSIONS = 30;
const MAX_SAVED_BREAKS = 200;
const MAX_WRITE_TRIES = 3;

function idsIn(value) {
  return Array.isArray(value) ? value.filter((id) => typeof id === "string") : [];
}

async function savedBreaks($, sessionId) {
  try {
    return idsIn(await $.store.get(BREAKS_PREFIX + sessionId));
  } catch {
    return [];
  }
}

async function saveBreak($, sessionId, id) {
  try {
    const key = BREAKS_PREFIX + sessionId;
    for (let i = 0; i < MAX_WRITE_TRIES; i++) {
      const held = await $.store.get(key, { isVersioned: true });
      const ids = idsIn(held.value);
      if (ids.includes(id)) return;
      const { isSet } = await $.store.set(key, ids.concat(id).slice(-MAX_SAVED_BREAKS), { ifVersion: held.version });
      if (isSet) break;
    }
    const keys = (await $.store.keys()).filter((k) => k.startsWith(BREAKS_PREFIX));
    for (const old of keys.slice(0, Math.max(0, keys.length - MAX_SAVED_SESSIONS))) await $.store.delete(old);
  } catch {
    // 存不下只影响会话重新打开后插话那一处的连线。
  }
}

function clearActivity($) {
  if (!session.latest) return;
  session.latest = null;
  $.ui.invalidate("ui.render");
}

// AssistantMessage 在整段写完后才渲染。直接在主会话交出第一段正文前清行。
async function* onStep($, e, next) {
  const stream = next(e);
  if (!session.latest || e.agentId !== undefined) return yield* stream;
  try {
    while (true) {
      const part = await stream.next();
      if (part.done) return part.value;
      if (part.value.kind === "text" && part.value.text) clearActivity($);
      yield part.value;
    }
  } finally {
    await stream.return?.();
  }
}

export const register = (on) => {
  // 进程里第一个会话开始（包括带着 --resume 打开）：查一次版本；能折叠就读一遍记录，算好连线后重画，
  // 把插件加载好之前按原样画的历史记录换掉。
  on("session.start", async ($, e, next) => {
    const result = await next(e);
    if (await supported($)) {
      if (mode === "hide") {
        await cwdOf($);
        $.ui.invalidate("ui.render");
      } else await sync($);
    }
    return result;
  });

  on("turn.step", onStep);
  on("turn.complete", ($, e, next) => {
    if (e.agentId === undefined) clearActivity($);
    return next(e);
  });

  on("tool.call", async ($, e, next) => {
    const id = e.tool_use_id;
    // 只看 session.start 时记下的版本结果，不在这里等：调用不能因为插件慢一拍。
    if (!id || mode === "native") return next(e);
    if (mode === "hide") return showWhileRunning($, e, next);
    const start = await $.clock.now();
    remember(id, { start });
    const state = await current($);
    // 插话只由主会话的调用认领：子任务（带 agentId）的调用不在主会话的连线里，认领了插话那一处照样连着。
    if (state.interjected && e.agentId === undefined) {
      state.interjected = false;
      state.layout.breakBefore(id);
      saveBreak($, state.id, id);
    }
    // 新的调用开始了：读一次记录，让它接上前一串（前一行从 └ 改成 ├）。不等它读完，调用照常进行。
    sync($);
    try {
      return await next(e);
    } finally {
      remember(id, { start, end: await $.clock.now() });
    }
  });

  // 用户在一轮中途插的话：屏幕上单独一行，会话记录里却没有，在这里记下，让插话后开始的第一次调用另起一串。
  // 只认一轮正在跑时提交的（带着那一轮的 `turnId`）；空闲时提交的话开始新的一轮，记录里有，不用记。
  // 等这句话真的交进去了（返回里没有 `drop`：没被别的钩子或 Claude Code 拒收）才记，拒收的话屏幕上没有那一行。
  on("prompt.submit", async ($, e, next) => {
    if (mode !== "fold") return next(e);
    const state = await current($);
    const result = await next(e);
    const entered = !(result && typeof result === "object" && "drop" in result && result.drop !== undefined);
    if (entered && typeof e.turnId === "string" && e.isMeta !== true && e.command === undefined) state.interjected = true;
    return result;
  });

  on("ui.render", { component: "ToolProgress" }, renderRow);
  on("ui.render", { component: "AbovePrompt" }, renderRow);
  on("ui.render", { component: "Spinner" }, renderRow);
  on("ui.render", { component: "AssistantMessage" }, renderRow);
  on("ui.render", { component: "TurnDuration" }, renderRow);
  on("ui.render", { component: "ToolUse" }, renderRow);
  on("ui.render", { component: "ToolGroup" }, renderRow);
  on("ui.render", { component: "ToolResult" }, renderRow);
};
