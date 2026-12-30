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
  if (state.imux_session && typeof pi.sendUserMessage === "function") startInbox(pi, state);
}

// 交给 Pi 的原生输入接口。扩展重载时结束旧请求，下一次取信只回报上次的提交结果。
function startInbox(pi, state) {
  state.inbox?.abort();
  const inbox = state.inbox = new AbortController();
  const { url, token } = state.imux_session;
  // sendUserMessage 返回 void，压缩或认证失败也会正常返回。用 Pi 实际发出的用户消息确认。
  let pending;
  pi.on("message_start", ({message}) => {
    if (!pending || message?.role !== "user") return;
    const content = message.content;
    const text = typeof content === "string" ? content :
      content?.length === 1 && content[0].type === "text" ? content[0].text : null;
    if (text === pending.text) pending.finish("accepted");
  });
  function submit(text) {
    return new Promise(resolve => {
      const timer = setTimeout(() => finish("unknown"), 1000);
      function finish(status) {
        clearTimeout(timer);
        pending = undefined;
        resolve(status);
      }
      pending = {text, finish};
      try {
        pi.sendUserMessage(text, { deliverAs: "steer" });
      } catch {
        finish("unknown");
      }
    });
  }
  void (async () => {
    let ack = {};
    while (!inbox.signal.aborted) {
      try {
        const response = await fetch(url, {
          method: "POST",
          headers: {
            Authorization: `Bearer ${token}`,
            "Content-Type": "application/json",
            Accept: "application/json, text/event-stream",
          },
          body: JSON.stringify({ imux_inbox: ack }),
          signal: AbortSignal.any([inbox.signal, AbortSignal.timeout(60000)]),
        });
        if (response.status === 403) return;
        if (!response.ok) throw Error("inbox unavailable");
        const reply = await response.json();
        if (reply.stop || inbox.signal.aborted) return;
        ack = {};
        if (!reply.id || !reply.text) continue;
        ack = { id: reply.id, status: await submit(reply.text) };
      } catch {
        if (!inbox.signal.aborted) await new Promise(resolve => setTimeout(resolve, 1000).unref());
      }
    }
  })();
}

/**
 * README 明确没有内置独立子代理；parentToolCallId 是 executeTool 的嵌套调用标记，不是子代理身份。
 * 保留该过滤，只处理主会话的顶层工具，不推断第三方子代理扩展的上下文。
 * 进度提醒：主会话每完成一次工具调用，就问插件「现在要不要提醒 AI 上报进度」（与 Claude 钩子同一个入口、同样的请求体）。
 * 要提醒时，只在下一次请求模型的消息末尾临时附加一句：`context` 拿到的是副本，不写进会话历史和会话文件，
 * 界面上也不显示，所以手机桥接和会话报告都读不到，后续请求也不会带着旧提醒。
 * 处理函数把这次询问的 Promise 交还给 Pi：Pi 会等扩展事件处理完再发下一次请求，提醒才能赶上紧接着的那次请求
 * （不交还的话，询问几乎总是输给下一次请求，提醒晚一拍）。等待以 300 ms 为上限，并吞掉一切错误：
 * 插件慢或不可达时只是少一次提醒，不能拖慢或打断 Pi。
 */
function registerProgressNudge(pi, state) {
  pi.on("tool_execution_end", (event) => {
    if (event?.parentToolCallId || typeof event?.toolName !== "string") return;
    // 同一批里有工具出错：AI 接下来要处理失败结果，这次请求不附提醒。用标记而不是直接清空，
    // 因为并行工具的询问可能晚于出错才返回，又把提醒写回来。
    if (event.isError) state.nudgeBlocked = true;
    // 同一批里 AI 自己已经上报了进度：已拿到但还没送出的进度提醒作废，不再告诉它。
    if (event.toolName.includes("report_progress")) state.nudgeBlocked = true;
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
        }),
        signal: AbortSignal.timeout(300),
      }))
      .then((response) => (response.ok ? response.json() : null))
      .then((reply) => {
        // 同批并行工具的提醒各自返回：追加而不是覆盖，后到的不能挤掉先到的。
        state.pendingNudge = appendNudge(state.pendingNudge, reply?.hookSpecificOutput?.additionalContext);
      })
      .catch(() => {});
  });
  // 一轮结束时还没送出的提醒作废：不能附到用户下一轮第一句话后面。
  pi.on("agent_end", () => {
    state.pendingNudge = undefined;
    state.nudgeBlocked = false;
  });
  pi.on("context", (event) => {
    const text = state.nudgeBlocked ? undefined : state.pendingNudge;
    state.pendingNudge = undefined;
    state.nudgeBlocked = false;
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
