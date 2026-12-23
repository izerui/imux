// imux 工具折叠 mod 的纯函数：不碰 `$`，在 Node 里也能直接测试（ToolFoldBehaviorTest）。
// 一次工具调用从开始到做完都只占一行：做了什么、成功与否、用了多久；输出、出错原因按 ctrl+o 看。

/**
 * 「做了什么」最多交给终端多少个字：不是显示的长度。显示多长由终端宽度定（一行最多占终端宽度的几成，见 register.ts 的
 * `layoutOf`），放不下时终端按实际显示宽度截（一个汉字两格）。这里只是不把几万字的 heredoc 整段塞进每一次重画，
 * 远超任何终端的宽度，平常碰不到。
 */
const MAX_TEXT_CHARS = 500;
const MAX_ARG_CHARS = 40;

/**
 * 文案的英文缺省值。imux 按界面语言把译文放进环境变量 `IMUX_TOOL_FOLD_TEXTS`（JSON，键同这里），缺的键用这里的。
 * `{n}` 换成数字。
 */
export const DEFAULT_TEXTS = Object.freeze({
  failed: "failed",
  exitCode: "exit {n}",
  interrupted: "interrupted",
  background: "in background",
  timedOut: "timed out, in background",
});

/** 读环境变量里的译文；不是 JSON、不是对象、值不是字符串的一律忽略，用缺省值。 */
export function parseTexts(json) {
  const texts = { ...DEFAULT_TEXTS };
  if (typeof json !== "string" || json === "") return texts;
  let value;
  try {
    value = JSON.parse(json);
  } catch {
    return texts;
  }
  if (value === null || typeof value !== "object") return texts;
  for (const key of Object.keys(DEFAULT_TEXTS)) {
    if (typeof value[key] === "string" && value[key] !== "") texts[key] = value[key];
  }
  return texts;
}

/**
 * 能折叠的最低 Claude Code 版本。2.1.286 起 Claude Code 默认加载 mod，但读会话记录时「只读最近几条」（`last`）
 * 这个参数要到更新的版本才认：实测 2.1.287、2.1.318 一读就出错，画不出连线；2.1.327 完全正常（中间的版本没测）。
 * 更早的版本不认的话 mod 照样加载，只是什么都不改，照 Claude Code 原样画。
 */
export const MIN_ENGINE = "2.1.327";

/** [version]（`$.session.version()` 里的 `version`，如 "2.1.352"）是否不低于 [MIN_ENGINE]；看不懂的一律算不够。 */
export function engineSupported(version) {
  const parts = (v) => {
    const m = /^(\d+)\.(\d+)\.(\d+)/.exec(typeof v === "string" ? v.trim() : "");
    return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : null;
  };
  const have = parts(version);
  const need = parts(MIN_ENGINE);
  if (!have || !need) return false;
  for (let i = 0; i < 3; i++) if (have[i] !== need[i]) return have[i] > need[i];
  return true;
}

function fill(template, n) {
  return template.replace("{n}", String(n));
}

/** 终端命令：Windows 上 Claude Code 用 PowerShell。 */
const SHELL_TOOLS = new Set(["Bash", "PowerShell"]);
/** 写文件、改文件：做完写「Write 路径  ✓ +100」，改动内容按 ctrl+o 看。 */
const FILE_TOOLS = new Set(["Write", "Edit", "NotebookEdit"]);

/** 只读的查看类工具：单独出现时也画成一行，好和前后的调用并成一行。 */
const LOOKUP_TOOLS = new Set(["Read", "Grep", "Glob", "LSP", "WebFetch", "WebSearch", "ToolSearch"]);

/**
 * 折叠哪些工具：终端命令、写文件改文件、MCP 工具、读文件和搜索。
 * 子任务、提问、计划、确认等要人看或要人答的照原样，并且把前后的调用隔开。
 */
export function isFoldable(tool) {
  return SHELL_TOOLS.has(tool) || FILE_TOOLS.has(tool) || LOOKUP_TOOLS.has(tool) || isMcp(tool);
}

function isMcp(tool) {
  return typeof tool === "string" && tool.startsWith("mcp__");
}

/**
 * 文件路径：在工程目录 [cwd] 里的写相对路径，否则照原样。按整段目录比，`/work/app` 不会把 `/work/app-old/key` 当成自己里面的
 * （只比前缀时显示成「-old/key」）；`/` 和 Windows 的 `\` 都认作分隔符。
 */
function shownPath(path, cwd) {
  const text = String(path ?? "");
  const root = String(cwd ?? "").replace(/[\\/]+$/, "");
  if (root === "" || !text.startsWith(root)) return text;
  const rest = text.slice(root.length);
  if (!/^[\\/]/.test(rest)) return text;
  const inside = rest.replace(/^[\\/]+/, "");
  return inside === "" ? text : inside;
}

function filePathOf(input) {
  return input.file_path ?? input.notebook_path ?? "";
}

/**
 * 写文件、改文件新增和删除了几行（`+12 −3`），按 Claude Code 存的改动块数。新建文件（结果明说 `type: "create"`）按内容行数算新增，
 * 空文件不算行。覆盖已有文件时改动块可能是空的（内容没变、比对超时、原文件太大），这时说不出改了几行，为空——不当成新建、把整个文件算成新增。
 */
export function changeOf(tool, input, output) {
  if (!FILE_TOOLS.has(tool) || output === null || typeof output !== "object") return "";
  let added = 0;
  let removed = 0;
  const patch = Array.isArray(output.structuredPatch) ? output.structuredPatch : [];
  for (const hunk of patch) {
    for (const line of Array.isArray(hunk?.lines) ? hunk.lines : []) {
      if (typeof line !== "string") continue;
      if (line.startsWith("+")) added += 1;
      else if (line.startsWith("-")) removed += 1;
    }
  }
  if (patch.length === 0 && tool === "Write" && output.type === "create" && typeof output.content === "string") {
    added = lineCount(output.content);
  }
  if (added === 0 && removed === 0) return "";
  return removed === 0 ? `+${added}` : `+${added} −${removed}`;
}

/** 文字有几行：空的为 0，末尾的换行不多算一行。 */
function lineCount(text) {
  if (text === "") return 0;
  return text.replace(/\r?\n$/, "").split(/\r?\n/).length;
}

/** 终端里占两格的字：汉字、假名、谚文、全角符号、表情等（东亚宽字符的常用区段）。 */
const WIDE_RANGES = [
  [0x1100, 0x115f], [0x231a, 0x231b], [0x2329, 0x232a], [0x23e9, 0x23ec], [0x23f0, 0x23f0], [0x23f3, 0x23f3],
  [0x25fd, 0x25fe], [0x2614, 0x2615], [0x2648, 0x2653], [0x267f, 0x267f], [0x2693, 0x2693], [0x26a1, 0x26a1],
  [0x26aa, 0x26ab], [0x26bd, 0x26be], [0x26c4, 0x26c5], [0x26ce, 0x26ce], [0x26d4, 0x26d4], [0x26ea, 0x26ea],
  [0x26f2, 0x26f3], [0x26f5, 0x26f5], [0x26fa, 0x26fa], [0x26fd, 0x26fd], [0x2705, 0x2705], [0x270a, 0x270b],
  [0x2728, 0x2728], [0x274c, 0x274c], [0x274e, 0x274e], [0x2753, 0x2755], [0x2757, 0x2757], [0x2795, 0x2797],
  [0x27b0, 0x27b0], [0x27bf, 0x27bf], [0x2b1b, 0x2b1c], [0x2b50, 0x2b50], [0x2b55, 0x2b55],
  [0x2e80, 0x303e], [0x3041, 0x33ff], [0x3400, 0x4dbf], [0x4e00, 0x9fff], [0xa000, 0xa4cf], [0xa960, 0xa97f],
  [0xac00, 0xd7a3], [0xf900, 0xfaff], [0xfe10, 0xfe19], [0xfe30, 0xfe6f], [0xff00, 0xff60], [0xffe0, 0xffe6],
  [0x16fe0, 0x16fe4], [0x17000, 0x18cff], [0x1b000, 0x1b2ff], [0x1f004, 0x1f004], [0x1f0cf, 0x1f0cf],
  [0x1f18e, 0x1f18e], [0x1f191, 0x1f19a], [0x1f200, 0x1f251], [0x1f300, 0x1f64f], [0x1f680, 0x1f6ff],
  [0x1f7e0, 0x1f7eb], [0x1f90c, 0x1f9ff], [0x1fa70, 0x1faff], [0x20000, 0x3fffd],
];

/**
 * 在终端里占几格：宽字符（见 [WIDE_RANGES]）两格，零宽的记号（组合附加符、零宽连接符、变体选择符）不占格，其余一格。
 * 只是估算，和终端的算法可能有出入：连成一个图形的组合表情（👨‍👩‍👧）按各个表情分别算，算得偏宽。偏宽只会让命令少显示几个字，
 * 不会让说明被截（见 register.ts 的 `oneLine`）。
 */
export function displayWidth(text) {
  let width = 0;
  for (const ch of text) {
    const code = ch.codePointAt(0);
    if (code < 0x20 || /^[\p{Mn}\p{Me}\u200b-\u200f\ufe00-\ufe0f]$/u.test(ch)) continue;
    width += WIDE_RANGES.some(([from, to]) => code >= from && code <= to) ? 2 : 1;
  }
  return width;
}

/**
 * 超过 [max] 个字时截到 max − 1 个字再加「…」，按字切，不切半个字。
 * 末尾若剩下把前后几个字连成一个图形的记号（零宽连接符、变体选择符），一并去掉：👨‍👩‍👧 切在中间时留下 👨，不留一个连到空处的记号。
 * 不用 `Intl.Segmenter` 按整个图形切：mod 的运行环境没写明有 `Intl`。
 */
function clip(text, max) {
  const chars = Array.from(text);
  if (chars.length <= max) return text;
  const kept = chars.slice(0, max - 1);
  while (kept.length > 0 && /^[\u200d\ufe0e\ufe0f]$/.test(kept[kept.length - 1])) kept.pop();
  return kept.join("") + "…";
}

function shortValue(value) {
  if (typeof value === "string") return JSON.stringify(clip(value.replace(/\s+/g, " ").trim(), MAX_ARG_CHARS));
  if (typeof value === "number" || typeof value === "boolean") return String(value);
  if (value === null || value === undefined) return String(value);
  return Array.isArray(value) ? "[…]" : "{…}";
}

/** 多行命令在一行里各行之间的记号：只看第一行常常看不出在做什么（`python3 -c "`、`cat <<EOF`）。 */
export const LINE_BREAK = " ⏎ ";

/**
 * 这一行写的「做了什么」。
 * - 写文件、改文件：工具名加路径（工程目录里的写相对路径）；
 * - 终端命令：写 Claude 给这条命令写的用途说明（`description`，如「Run full test suite」），一眼看懂；命令另由 [detailOf]
 *   跟在后面，实际跑了什么照样看得见。没写说明时写命令本身（见 [commandText]）。终端放不下时截掉多少由画的一侧定。
 *   Claude 先写命令、再写说明，说明写出来之前的那一瞬先显示命令；
 * - MCP 工具：`服务 · 工具` 加前两个参数（`mcp__idea__search_symbol` → `idea · search_symbol q="Foo"`）。
 */
export function labelOf(tool, input, cwd) {
  const args = input !== null && typeof input === "object" ? input : {};
  if (FILE_TOOLS.has(tool)) {
    const path = filePathOf(args);
    return path ? `${tool} ${shownPath(path, cwd)}` : String(tool);
  }
  if (SHELL_TOOLS.has(tool)) {
    const command = commandText(args, cwd);
    const purpose = purposeOf(args);
    if (purpose !== "" && command !== "") return clip(purpose, MAX_TEXT_CHARS);
    return command !== "" ? clip(command, MAX_TEXT_CHARS) : String(tool);
  }
  const parts = String(tool).split("__");
  const name = parts.length >= 3 ? `${parts[1]} · ${parts.slice(2).join("__")}` : String(tool);
  const shown = Object.entries(args)
    .slice(0, 2)
    .map(([key, value]) => `${key}=${shortValue(value)}`)
    .join(" ");
  return clip(shown ? `${name} ${shown}` : name, MAX_TEXT_CHARS);
}

/** 命令和说明之间的记号。 */
export const DETAIL_SEPARATOR = " · ";

/** Claude 给终端命令写的用途说明，空白归成一个空格；没写为空串。 */
function purposeOf(args) {
  return typeof args.description === "string" ? args.description.replace(/\s+/g, " ").trim() : "";
}

/**
 * 开头那段「先进目录」：`cd 目录 && `、`cd 目录; ` 或单独一行的 `cd 目录`（目录可带引号）。后面没有别的命令时不算。
 * 匹配到时 [1]/[2]/[3] 是目录（双引号、单引号、不带引号），[0] 是连分隔符在内的整段。
 */
const LEADING_CD = /^cd\s+(?:"([^"]+)"|'([^']+)'|([^\s;&|]+))\s*(?:&&|;|\n)\s*(?=\S)/;

/**
 * 去掉命令开头进工程目录的那一步：Claude 常在每条命令前写 `cd /工程/绝对路径 && `，它占掉大半行、却什么也没说。
 * - 进的是工程目录本身：这一步整段去掉；
 * - 进的是工程里的子目录：换成相对路径（`cd docs && …`），在哪个目录跑仍看得见；
 * - 进的是工程外的目录、或不知道工程目录：照原样，不藏命令实际在哪里跑。
 */
function withoutProjectCd(command, cwd) {
  const root = String(cwd ?? "").replace(/[\\/]+$/, "");
  const found = LEADING_CD.exec(command);
  if (root === "" || !found) return command;
  const dir = (found[1] ?? found[2] ?? found[3]).replace(/[\\/]+$/, "");
  const rest = command.slice(found[0].length);
  if (dir === root) return rest;
  const shown = shownPath(dir, root);
  return shown === dir ? command : `cd ${shown} && ${rest}`;
}

/**
 * 终端命令排成一行：开头进工程目录那一步去掉（见 [withoutProjectCd]），多行之间用 [LINE_BREAK] 隔开、每行首尾空白去掉；
 * 没有命令为空串。
 */
function commandText(args, cwd) {
  return withoutProjectCd(String(args.command ?? "").replace(/\r\n/g, "\n").trim(), cwd)
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => line !== "")
    .join(LINE_BREAK);
}

/**
 * 跟在「做了什么」后面的补充：终端命令有用途说明时，是命令（排成一行，见 [commandText]）。其余情况没有补充，为空串。
 * 说明不截；说明后面剩多少地方放多少命令，放不下的部分截掉（见 register.ts 的 `layoutOf`）。
 */
export function detailOf(tool, input, cwd = "") {
  if (!SHELL_TOOLS.has(tool)) return "";
  const args = input !== null && typeof input === "object" ? input : {};
  const command = commandText(args, cwd);
  if (command === "" || purposeOf(args) === "") return "";
  return clip(command, MAX_TEXT_CHARS);
}

/**
 * 用时：一律写，行与行才一样。不到 1 秒写毫秒（85ms）；1 分钟内写秒、留一位小数（满 10 秒取整）；再长写分秒。
 * 没记到（mod 加载前就跑完的调用，例如恢复的旧会话）时为空。
 */
export function formatDuration(ms) {
  if (typeof ms !== "number" || !Number.isFinite(ms) || ms < 0) return "";
  if (ms < 1000) return `${Math.round(ms)}ms`;
  if (ms < 10000) return `${(ms / 1000).toFixed(1)}s`;
  const seconds = Math.round(ms / 1000);
  if (seconds < 60) return `${seconds}s`;
  return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
}

/**
 * 这次调用做完了没有：有结果、出错、被中断才算。模型还在写参数、在等确认、排在别的调用后面、正在跑的都没做完——
 * 只看 isRunning 会把「模型正在写命令」当成做完（2.1.352 实测：那一刻出现一行只有工具名的「⏺ Bash ✓」）。
 */
export function isFinished({ isRunning, isErrored, isInterrupted, output }) {
  if (isErrored || isInterrupted) return true;
  return !isRunning && output !== undefined;
}

/**
 * 一次调用现在在哪一步：
 * - `writing`：模型还在写这条命令，命令、路径还是空的——这时不画（不然先冒出一行只有「Bash」的行，命令写完才变）；
 * - `pending`：写好了，在等确认、排队或正在跑——画一行，行尾「…」；
 * - `done`：做完了——同一行行尾换成 ✓ / ✗ 加用时（见 [summarize]）。
 */
export function phaseOf(props) {
  if (isFinished(props)) return "done";
  // 那个工具必须有的参数还空着（终端命令的命令、读写文件的路径……）：模型还在写参数。
  // 只看认识的工具：不认识的、参数写不出来的照常画，不能因为认不出参数就在跑的时候整行消失（LSP 的路径叫 filePath，曾经这样）。
  const required = REQUIRED_ARG[props.tool];
  const args = props.input !== null && typeof props.input === "object" ? props.input : {};
  if (required && (typeof args[required] !== "string" || args[required] === "")) return "writing";
  return "pending";
}

/** 各工具必须有的那个参数：它还空着就是模型还在写参数，见 [phaseOf]。 */
const REQUIRED_ARG = {
  Bash: "command",
  PowerShell: "command",
  Write: "file_path",
  Edit: "file_path",
  NotebookEdit: "notebook_path",
  Read: "file_path",
  Grep: "pattern",
  Glob: "pattern",
  LSP: "operation",
  WebFetch: "url",
  WebSearch: "query",
  ToolSearch: "query",
};

/** 还没做完时行尾的记号。 */
const PENDING = "…";

/** 终端命令的结果是不是转到了后台：跑到超时被转过去为 `timedOut`，其余转过去的为 `background`，没转为 undefined。 */
function backgroundOf(output) {
  if (output === null || typeof output !== "object") return undefined;
  if (typeof output.timedOutAfterMs === "number") return "timedOut";
  return typeof output.backgroundTaskId === "string" && output.backgroundTaskId !== "" ? "background" : undefined;
}

/**
 * 一次调用画成的那一行：
 * - `state`：`pending` / `ok` / `failed` / `interrupted` / `background`；
 * - `label`：做了什么；`detail`：跟在后面的补充（终端命令有说明时是命令，见 [detailOf]），没有时不带这一项；`mark`：行尾的记号，成功 ✓、失败 ✗、没做完 …、转到后台 ↗（被中断为空）；
 *   `status`：记号后面的字（用时、改了几行、退出码、已中断、转到后台）；
 *   失败有退出码时只写退出码（✗ 已经说了失败），没有退出码（MCP 工具出错）时写「失败」。
 */
export function summarize(props, durationMs, texts = DEFAULT_TEXTS, cwd = "") {
  const { tool, input, isErrored, isInterrupted, output } = props;
  const label = callLabel(tool, input, cwd);
  const detail = detailOf(tool, input, cwd) || undefined;
  const line = (rest) => ({ state: rest.state, label, detail, mark: rest.mark, status: rest.status });
  if (isInterrupted) return line({ state: "interrupted", mark: "", status: texts.interrupted });
  if (!isFinished(props)) return line({ state: "pending", mark: PENDING, status: "" });
  const took = formatDuration(durationMs);
  // 写文件、改文件行尾写改了几行（用时对它没意义）；其余写用时。
  // 终端命令转到后台（模型要求、按了 Ctrl+B，或跑到超时自动转过去）：其实还没跑完，不打 ✓，也不写用时（那只是转过去之前的几秒）。
  const moved = backgroundOf(output);
  if (moved) return line({ state: "background", mark: "↗", status: moved === "timedOut" ? texts.timedOut : texts.background });
  // 写文件、改文件说不出改了几行时（覆盖后内容没变等）退回写用时。
  if (!isErrored) return line({ state: "ok", mark: "✓", status: (FILE_TOOLS.has(tool) && changeOf(tool, input, output)) || took });
  const first = typeof output === "string" ? output.split("\n", 1)[0] : "";
  const exit = /^Error: Exit code (\d+)\s*$/.exec(first);
  const status = [exit ? fill(texts.exitCode, exit[1]) : texts.failed, took].filter(Boolean).join(" · ");
  return line({ state: "failed", mark: "✗", status });
}

/**
 * 合成一组里的一次调用写成什么：能折的工具同 [labelOf]；读文件写「Read 路径」，搜索写「Grep "模式"」，其余写工具名。
 */
export function callLabel(tool, input, cwd) {
  if (SHELL_TOOLS.has(tool) || FILE_TOOLS.has(tool) || isMcp(tool)) return labelOf(tool, input, cwd);
  const args = input !== null && typeof input === "object" ? input : {};
  // 代码导航：操作名，查符号时写要查的名字，否则写文件和行号（`LSP findReferences src/a.ts:12`）。
  if (tool === "LSP" && typeof args.operation === "string") {
    if (args.operation === "workspaceSymbol") return `${tool} ${args.operation} ${shortValue(args.query ?? "")}`;
    const at = typeof args.filePath === "string" ? shownPath(args.filePath, cwd) + (typeof args.line === "number" ? `:${args.line}` : "") : "";
    return [tool, args.operation, at].filter(Boolean).join(" ");
  }
  if (typeof args.file_path === "string") return `${tool} ${shownPath(args.file_path, cwd)}`;
  if (typeof args.filePath === "string") return `${tool} ${shownPath(args.filePath, cwd)}`;
  if (typeof args.pattern === "string") return `${tool} ${shortValue(args.pattern)}`;
  if (typeof args.path === "string") return `${tool} ${shownPath(args.path, cwd)}`;
  if (typeof args.url === "string") return `${tool} ${clip(args.url, MAX_TEXT_CHARS)}`;
  if (typeof args.query === "string") return `${tool} ${shortValue(args.query)}`;
  return String(tool);
}

/**
 * 哪几次调用连成一串，按会话记录（`$.session.messages({ as: "api" })`，按真实先后排好）算，不看屏幕上画的顺序——
 * 会话重新打开时 Claude Code 画历史记录的顺序不是从上到下（实测 2.1.352），按画的顺序算会把一段话后面的第一次调用也画成 ├。
 *
 * 规则跟屏幕上看到的一致：能折的调用接到当前这一串末尾；Claude 写出的一段话、思考（屏幕上显示成行尾带「· summary」的一段）、
 * 用户发的话、不折的调用（子任务、提问、计划）把这一串断开。只回传工具结果的那条用户消息不算断开。
 * 用户在一轮中途插的话在屏幕上单独一行，记录里却没有（实测 2.1.352，两种格式都没有），由插件在提交时记下，
 * 见 [breakBefore]：插话之后开始的第一次调用另起一串。
 * 读的是这一格式「最近若干条」，它总从一条用户发的话开始，所以每次在读到的这一段里从头算，不会和更早的串混在一起。
 */
export function createRunLayout() {
  const runs = new Map(); // 调用 id → 它所在的那一串（id 数组）
  const breaks = new Set(); // 前面有用户插话、要另起一串的调用 id
  const leadIn = (run, id) => {
    const at = run.indexOf(id);
    return at === 0 ? "first" : at === run.length - 1 ? "last" : "middle";
  };
  const blank = (value) => typeof value !== "string" || value.trim() === "";
  return {
    /** 按读到的这一段记录重算其中各次调用的位置；有哪次调用的开头变了（新接上来的、前一行从 └ 改成 ├）时返回 true。 */
    apply(messages) {
      const found = [];
      let current = null;
      for (const m of Array.isArray(messages) ? messages : []) {
        const blocks = Array.isArray(m?.content) ? m.content : [];
        if (m?.role === "user") {
          if (!blocks.some((b) => b?.type === "tool_result")) current = null;
          continue;
        }
        for (const b of blocks) {
          if (b?.type === "text" && !blank(b.text)) current = null;
          else if (b?.type === "thinking" && !blank(b.thinking)) current = null;
          else if (b?.type === "tool_use") {
            if (breaks.has(b.id)) current = null;
            if (!isFoldable(b.name) || typeof b.id !== "string") {
              current = null;
              continue;
            }
            if (current === null) {
              current = [];
              found.push(current);
            }
            current.push(b.id);
          }
        }
      }
      let changed = false;
      for (const run of found) {
        for (const id of run) {
          const before = runs.get(id);
          if (!before || leadIn(before, id) !== leadIn(run, id)) changed = true;
          runs.set(id, run);
        }
      }
      return changed;
    },
    /** 这次调用前面有用户在一轮中途插的话：从它起另起一串（下次 [apply] 时生效）。只记最近这些。 */
    breakBefore(id) {
      breaks.add(id);
      if (breaks.size > 500) breaks.delete(breaks.values().next().value);
    },
    /** 这次调用那一行开头画什么：`first`（圆点）、`middle`（├）、`last`（└）；记录里还没有它时为 undefined。 */
    lead(id) {
      const run = runs.get(id);
      return run ? leadIn(run, id) : undefined;
    },
  };
}
