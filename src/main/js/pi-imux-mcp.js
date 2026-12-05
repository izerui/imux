const STATE_KEY = Symbol.for("com.github.izerui.imux.pi-mcp");
const SERVERS = [
  { name: "imux_mobile", url: "IMUX_MOBILE_URL", token: "IMUX_MOBILE_TOKEN" },
  { name: "imux_session", url: "IMUX_SESSION_URL", token: "IMUX_SESSION_TOKEN" },
  { name: "imux_code", url: "IMUX_CODE_URL", token: "IMUX_CODE_TOKEN" },
];

export default function (pi) {
  // 凭证读出后立即从环境中删除，不泄给子进程；扩展重载时从全局状态恢复。
  const state = (globalThis[STATE_KEY] ??= {});
  for (const server of SERVERS) {
    const supplied = { url: process.env[server.url], token: process.env[server.token] };
    delete process.env[server.url];
    delete process.env[server.token];
    if (supplied.url && supplied.token) state[server.name] = supplied;
  }
  // 引导词也由这里注入，与 pi-imux-idea-mcp.js 写同一段（imux_idea_mcp）：两个扩展都在时后写的覆盖先写的，
  // 任何一个缺失或提前退出，另一个都能补上。
  const suppliedGuidance = process.env.IMUX_MCP_GUIDANCE;
  delete process.env.IMUX_MCP_GUIDANCE;
  if (suppliedGuidance?.trim()) state.guidance = suppliedGuidance;
  const available = SERVERS.filter((server) => state[server.name]);
  const failures = [];
  state.registrationFailures = failures;
  if (available.length === 0) return;
  if (typeof pi?.registerMcpServer !== "function") {
    failures.push(...available.map((server) => server.name));
    console.error(`${available.map((server) => server.name).join(", ")} unavailable: this Pi version has no native MCP support.`);
    return;
  }
  for (const server of available) {
    const { url, token } = state[server.name];
    try {
      pi.registerMcpServer(server.name, {
        url,
        headers: { Authorization: `Bearer ${token}` },
        exposure: "direct",
        timeout: 180,
      });
    } catch {
      failures.push(server.name);
      console.error(`${server.name} unavailable: MCP registration failed.`);
    }
  }
  // 与 pi-imux-idea-mcp.js 一致：每次加载都注册，扩展重载后钩子会被重建。
  if (state.guidance && typeof pi.on === "function") {
    pi.on("before_agent_start", (event) => {
      event.systemPromptOptions.sections.imux_idea_mcp = state.guidance;
    });
  }
  if (state.imux_session && typeof pi.on === "function") registerProgressNudge(pi, state);
}

/**
 * 本机 Pi 1.7.0（@earendil-works/pi-coding-agent）的 extensions/types.d.ts 与 agent-session.js 已核实：
 * tool_execution_start 带 toolCallId、toolName、args；end 带 toolCallId、toolName、isError，不带 args。
 * 内置 edit/write 用 path 定位文件；因此按调用 ID 暂存定位字段，完成即删，不保存或发送正文。
 * README 明确没有内置独立子代理；parentToolCallId 是 executeTool 的嵌套调用标记，不是子代理身份。
 * 保留该过滤，只处理主会话的顶层工具，不推断第三方子代理扩展的上下文。
 * 进度提醒：主会话每完成一次工具调用，就问插件「现在要不要提醒 AI 上报进度」（与 Claude 钩子同一个入口、同样的请求体）。
 * 要提醒时，只在下一次请求模型的消息末尾临时附加一句：`context` 拿到的是副本，不写进会话历史和会话文件，
 * 界面上也不显示，所以手机桥接和会话报告都读不到，后续请求也不会带着旧提醒。
 * 处理函数把这次询问的 Promise 交还给 Pi：Pi 会等扩展事件处理完再发下一次请求，提醒才能赶上紧接着的那次请求
 * （不交还的话，询问几乎总是输给下一次请求，提醒晚一拍）。等待以 300 ms 为上限，并吞掉一切错误：
 * 插件慢或不可达时只是少一次提醒，不能拖慢或打断 Pi。
 * 设计交底提醒走同一个入口，但插件把它放在回复的 imuxDesignNudge 字段里，与进度提醒分开记：
 * 同批里上报过进度只作废进度提醒；出错的批次两种都不附，进度提醒作废，设计提醒留到下一次请求
 * （插件端发出即记为已提醒，这里丢了就再也不会提）。
 */
function registerProgressNudge(pi, state) {
  const toolInputs = new Map();
  pi.on("tool_execution_start", (event) => {
    if (event?.parentToolCallId || typeof event?.toolCallId !== "string") return;
    const args = event.args;
    if (!args || typeof args !== "object") return;
    // 只截取插件识别所需的标量，避免把 write 的 content 或 edit 的正文留在内存、发给插件。
    const input = {};
    for (const key of ["path", "file", "symbol"]) {
      if (typeof args[key] === "string") input[key] = args[key];
    }
    for (const key of ["line", "column"]) {
      if (Number.isInteger(args[key])) input[key] = args[key];
    }
    toolInputs.set(event.toolCallId, input);
  });
  pi.on("tool_execution_end", (event) => {
    if (event?.parentToolCallId || typeof event?.toolName !== "string") return;
    const toolInput = toolInputs.get(event.toolCallId);
    toolInputs.delete(event.toolCallId);
    // 同一批里有工具出错：AI 接下来要处理失败结果，这次请求不附提醒。用标记而不是直接清空，
    // 因为并行工具的询问可能晚于出错才返回，又把提醒写回来。
    if (event.isError) state.nudgeBlocked = true;
    // 同一批里 AI 自己已经上报了进度：已拿到但还没送出的进度提醒作废，不再告诉它；设计提醒与进度无关，照常送。
    if (event.toolName.includes("report_progress")) state.progressBlocked = true;
    const { url, token } = state.imux_session;
    return Promise.resolve()
      .then(() => fetch(`${url}?progress-hook`, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${token}`,
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
        },
        body: JSON.stringify({
          hook_event_name: event.isError ? "PostToolUseFailure" : "PostToolUse",
          tool_name: event.toolName,
          tool_input: toolInput,
          // 报上身份：插件把设计提醒放进单独的 imuxDesignNudge 字段，进度提醒仍在 additionalContext。
          imux_client: "pi",
        }),
        signal: AbortSignal.timeout(300),
      }))
      .then((response) => (response.ok ? response.json() : null))
      .then((reply) => {
        // 同批并行工具的提醒各自返回：追加而不是覆盖，后到的不能挤掉先到的。
        state.pendingNudge = appendNudge(state.pendingNudge, reply?.hookSpecificOutput?.additionalContext);
        state.pendingDesignNudge = appendNudge(state.pendingDesignNudge, reply?.imuxDesignNudge);
      })
      .catch(() => {});
  });
  // 一轮结束时还没送出的提醒作废：不能附到用户下一轮第一句话后面。
  pi.on("agent_end", () => {
    toolInputs.clear();
    // 轮次收尾只通知插件清掉未领交底，不把 Promise 交还 Pi，也不消费返回的提醒。
    const { url, token } = state.imux_session;
    void Promise.resolve()
      .then(() => fetch(`${url}?progress-hook`, {
        method: "POST",
        headers: {
          Authorization: `Bearer ${token}`,
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
        },
        body: JSON.stringify({ hook_event_name: "Stop" }),
        signal: AbortSignal.timeout(300),
      }))
      .catch(() => {});
    state.pendingNudge = undefined;
    state.pendingDesignNudge = undefined;
    state.nudgeBlocked = false;
    state.progressBlocked = false;
  });
  pi.on("context", (event) => {
    const blocked = state.nudgeBlocked;
    const progress = blocked || state.progressBlocked ? undefined : state.pendingNudge;
    // 出错的批次不附任何提醒；设计提醒在插件端已记为「已提醒」，丢了就再也不会提，所以留到下一次请求。
    const design = blocked ? undefined : state.pendingDesignNudge;
    state.pendingNudge = undefined;
    if (!blocked) state.pendingDesignNudge = undefined;
    state.nudgeBlocked = false;
    state.progressBlocked = false;
    const text = appendNudge(progress, design);
    if (!text) return undefined;
    return { messages: [...event.messages, { role: "user", content: [{ type: "text", text }], timestamp: Date.now() }] };
  });
}

/** 把新提醒接到已有的后面；空的、与已有完全相同的不重复追加。 */
function appendNudge(current, text) {
  if (typeof text !== "string" || !text) return current;
  if (!current) return text;
  return current === text || current.split("\n\n").includes(text) ? current : `${current}\n\n${text}`;
}
