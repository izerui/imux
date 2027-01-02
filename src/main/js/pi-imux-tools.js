import { Text, truncateToWidth, visibleWidth } from "@earendil-works/pi-tui";
import * as codingAgent from "@earendil-works/pi-coding-agent";

class CompactRow {
  constructor(render) {
    this.render = render;
  }
  invalidate() {}
}

// Pi 的 self 渲染器返回零行时，连工具前面的空行也一起收起。
const empty = new CompactRow(() => []);

// Pi 会把上次画的组件交给渲染器复用。原生渲染器只认识它自己创建的组件。
function expandedContext(ctx) {
  return ctx.lastComponent instanceof CompactRow ? { ...ctx, lastComponent: undefined } : ctx;
}

// 只显示操作目标，避免把文件内容、凭据等参数带入活动行。
const targetKeys = new Set([
  "path", "pattern", "query", "q", "file", "filePath", "file_path", "symbol", "line", "column",
  "offset", "limit", "direction", "depth", "max_results", "min_severity", "configurationName", "timeout",
  "glob", "ignoreCase", "literal", "context", "percent",
]);
const fileListKeys = new Set(["files", "filesToRebuild", "paths"]);

function label(name, args) {
  const singleLine = text => text.replace(/[\x00-\x1f\x7f-\x9f\u2028\u2029]+/g, " ").trim();
  if (args?.command) {
    const purpose = typeof args.description === "string" && args.description.trim();
    return singleLine(purpose || `${name} ${args.command}`);
  }
  const targets = Object.entries(args ?? {}).filter(([key, value]) =>
    (targetKeys.has(key) && ["string", "boolean", "number"].includes(typeof value)) ||
    (fileListKeys.has(key) && Array.isArray(value) && value.every(path => typeof path === "string")));
  if (targets.length === 1 && targets[0][0] === "path") return singleLine(`${name} ${args.path}`);
  return singleLine([name, ...targets.map(([key, value]) => `${key}=${JSON.stringify(value)}`)].join(" "));
}

// 只改视图。Pi 把带 toolCall 的整轮错误放在工具行里，收起后让回复本身显示错误。
function conversationView(message) {
  const stopped = message.stopReason === "aborted" || message.stopReason === "error";
  const content = message.content.filter(part =>
    part.type !== "thinking" && !(stopped && part.type === "toolCall"));
  return content.length === message.content.length ? message : { ...message, content };
}

// Pi 的工具渲染接口管不到回复中的思考间距和整轮错误。这里是唯一依赖消息组件的地方。
// 在当前标签的 Pi 进程中临时接管排版和 Ctrl+O，缺少任一能力时整套隐藏退回原样。
function messageComponent() {
  const proto = codingAgent.AssistantMessageComponent?.prototype;
  if (typeof proto?.invalidate !== "function" || !Object.isExtensible(proto) || "setExpanded" in proto) return;
  const update = Object.getOwnPropertyDescriptor(proto, "updateContent");
  if (update?.writable && typeof update.value === "function") return proto;
}

function attachConversationView(proto, ui) {
  const update = proto.updateContent;
  const originals = new WeakMap();
  function show(message, ...args) {
    // Pi 重画时传入上次的视图，始终从原消息重新排版。
    const source = originals.get(message) ?? message;
    const view = ui && !ui.getToolsExpanded() && Array.isArray(source?.content)
      ? conversationView(source) : source;
    if (view !== source) originals.set(view, source);
    return update.call(this, view, ...args);
  }
  function redraw() {
    this.invalidate();
  }
  Object.defineProperties(proto, {
    updateContent: { value: show },
    setExpanded: { configurable: true, writable: true, value: redraw },
  });
  return () => {
    // 若其他扩展后来接管了同一方法，不覆盖它，也不再持有旧会话。
    ui = undefined;
    if (proto.updateContent === show) proto.updateContent = update;
    if (proto.setExpanded === redraw) delete proto.setExpanded;
  };
}

function duration(ms) {
  if (!Number.isFinite(ms) || ms < 0) return "";
  if (ms < 1000) return `${Math.round(ms)}ms`;
  if (ms < 10000) return `${(ms / 1000).toFixed(1)}s`;
  const seconds = Math.round(ms / 1000);
  return seconds < 60 ? `${seconds}s` : `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
}

function failureText() {
  try { return JSON.parse(process.env.IMUX_TOOL_FOLD_TEXTS || "{}")?.failed || "failed"; }
  catch { return "failed"; }
}
const failed = failureText();

function summary(text, { isPartial, isError, durationMs }, width, theme, reserved = 0) {
  const time = duration(durationMs);
  const mark = isPartial ? "…" : isError ? `✗ ${failed}` : "✓";
  const tail = isPartial || !time ? "" : (isError ? " · " : " ") + time;
  const room = Math.floor(width * 0.95) - reserved - visibleWidth(mark + tail) - 2;
  const fg = (key, value) => value && theme?.fg ? theme.fg(key, value) : value;
  const head = room > 0 ? fg("muted", truncateToWidth(text, room, "…")) + "  " : "";
  return head + fg(isPartial ? "muted" : isError ? "error" : "success", mark) + fg("muted", tail);
}

function toolRows(name, original, mode) {
  return {
    renderShell: "self",
    renderCall(args, theme, ctx) {
      if (ctx.expanded) {
        return original?.renderCall?.(args, theme, expandedContext(ctx)) ??
          new Text(`${name} ${JSON.stringify(args)}`, 0, 0);
      }
      // 回放历史和没有流式参数的调用不会收到 argsComplete。
      if (mode === "hide" || (ctx.isPartial && !ctx.argsComplete && !ctx.executionStarted)) return empty;
      const text = label(name, args);
      return new CompactRow(width => [summary(text, ctx, width, theme)]);
    },
    renderResult(result, options, theme, ctx) {
      if (!options.expanded) return empty;
      return original?.renderResult?.(result, options, theme, expandedContext(ctx)) ??
        new Text(result.content.filter(part => part.type === "text").map(part => part.text).join("\n"), 0, 0);
    },
  };
}

function runningLine(ui) {
  let latest;
  function show() {
    // Pi 在输入框边线上只取换行后的第一行。预留边框、转圈和间距，避免整条路径被挤到下一行。
    ui.setWorkingMessage(summary(latest.text, latest, process.stdout.columns || 80, ui.theme, 10));
  }
  return {
    start(event) {
      if (event.parentToolCallId) return;
      if (!latest) process.stdout.on("resize", show);
      latest = { id: event.toolCallId, text: label(event.toolName, event.args), isPartial: true };
      show();
    },
    end(event) {
      if (!latest || latest.id !== event.toolCallId) return;
      latest = { ...latest, isPartial: false, isError: event.isError, durationMs: event.durationMs };
      show();
    },
    clear() {
      if (!latest) return;
      process.stdout.off("resize", show);
      latest = undefined;
      ui.setWorkingMessage(undefined);
    },
  };
}

export default function toolDisplay(pi) {
  const mode = process.env.IMUX_PI_TOOL_DISPLAY;
  if (typeof pi.registerToolRenderer !== "function" || !["fold", "hide"].includes(mode)) return;
  // /reload 在 session_start 前创建历史工具行。加载扩展时就要决定是否能接管。
  if (mode === "hide" && !messageComponent()) return;
  let session = { mode };
  pi.registerToolRenderer((name, next) => {
    const original = next();
    return session.mode === "native" ? original : toolRows(name, original, session.mode);
  });
  if (mode !== "hide") return;

  function close() {
    const previous = session;
    session = { mode: "native" };
    previous.detach?.();
    previous.line?.clear();
  }
  pi.on("session_start", (_, ctx) => {
    close();
    const proto = messageComponent();
    if (!proto || ctx.mode !== "tui" || typeof ctx.ui?.getToolsExpanded !== "function" ||
        typeof ctx.ui.setWorkingMessage !== "function") return;
    session = { mode, detach: attachConversationView(proto, ctx.ui), line: runningLine(ctx.ui) };
  });
  pi.on("tool_execution_start", event => session.line?.start(event));
  pi.on("tool_execution_end", event => session.line?.end(event));
  pi.on("message_update", ({ assistantMessageEvent }) => {
    if (assistantMessageEvent?.type === "text_delta" && assistantMessageEvent.delta) session.line?.clear();
  });
  pi.on("agent_end", () => session.line?.clear());
  pi.on("session_shutdown", close);
}
