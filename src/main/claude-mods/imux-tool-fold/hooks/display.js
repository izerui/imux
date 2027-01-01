// 内置版和独立版共用的显示规则。这里只决定一行归谁画，不读写会话或执行工具。
import { isFoldable } from "./fold.js";

const INTERACTIVE = new Set(["AskUserQuestion", "EnterPlanMode", "ExitPlanMode"]);

export function activityTool(tool) {
  return typeof tool === "string" && tool.length > 0 && !INTERACTIVE.has(tool);
}

// 完整记录和普通视图会交替重画同一条消息，展开状态只看这次绘制的参数。
export function rowAction(mode, { surface, component, props }) {
  if (surface !== "terminal" || props.isExpanded || mode === "native") return "native";
  const calls = Array.isArray(props.calls) ? props.calls : [];
  if (mode === "fold") {
    switch (component) {
      case "ToolUse": return isFoldable(props.tool) ? "summary" : "native";
      case "ToolResult": return isFoldable(props.tool) ? "empty" : "native";
      case "ToolGroup": return calls.length && calls.every(call => activityTool(call.tool)) ? "summary" : "native";
      default: return "native";
    }
  }
  if (mode !== "hide") return "native";
  switch (component) {
    case "AbovePrompt": return props.isWorking && !props.hasSurvey && !props.view?.agentId ? "activity" : "native";
    case "Spinner": return "spinner";
    case "ToolUse":
    case "ToolResult": return activityTool(props.tool) ? "empty" : "native";
    case "ToolGroup": return calls.length && calls.every(call => activityTool(call.tool)) ? "empty" : "native";
    case "ToolProgress": return props.kind === "background_hint" ? "empty" : "native";
    case "AssistantMessage": return props.isSummary ? "empty" : "native";
    case "TurnDuration": return props.waitingFor ? "native" : "empty";
    default: return "native";
  }
}
