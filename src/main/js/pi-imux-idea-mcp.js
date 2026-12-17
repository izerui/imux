const STATE_KEY = Symbol.for("com.github.izerui.imux.pi-idea-mcp");

export default function (pi) {
  try {
    const fromEnvironment = {
      url: process.env.IMUX_IDEA_MCP_URL,
      projectPath: process.env.IMUX_IDEA_MCP_PROJECT,
      guidance: process.env.IMUX_IDEA_MCP_GUIDANCE,
      directTools: parseNames(process.env.IMUX_IDEA_MCP_DIRECT_TOOLS),
    };
    delete process.env.IMUX_IDEA_MCP_URL;
    delete process.env.IMUX_IDEA_MCP_PROJECT;
    delete process.env.IMUX_IDEA_MCP_GUIDANCE;
    delete process.env.IMUX_IDEA_MCP_DIRECT_TOOLS;

    // Older Pi versions run normally without IDEA integration; no custom MCP fallback.
    if (typeof pi?.registerMcpServer !== "function") return;

    // Pi reloads extensions after the launch environment has been consumed.
    if (fromEnvironment.url) globalThis[STATE_KEY] = fromEnvironment;
    const state = globalThis[STATE_KEY];
    if (!state?.url) return;

    const base = {
      url: state.url,
      headers: state.projectPath
        ? { IJ_MCP_SERVER_PROJECT_PATH: state.projectPath }
        : {},
      description: "IntelliJ IDEA code intelligence, inspections, refactoring, and run configurations.",
      // Builds and run configurations can take minutes; Pi owns request cancellation.
      timeout: 600,
    };
    // 原来的方式：整组一开始就交给模型。没拿到名单（imux 查到本机 pi 太旧或查不出版本时不给）就用它。
    const whole = { ...base, exposure: "direct" };
    if (!state.directTools.length) {
      pi.registerMcpServer("idea", whole);
    } else {
      // 全部 58 个约 2 万 token、每轮都要带，一半是调试：整组放在工具搜索后面（pi 自动打开 tool_search），
      // 只把 imux 给的常用几个（IdeaMcpSupport.kt 的 IDEA_DIRECT_TOOLS）一开始就交给模型——要先搜索时模型常常不去搜，
      // 常用的必须直接在列表里。这份设置被拒（这版 pi 不认）时退回整组直接给，不让 IDEA 工具整组挂不上。
      try {
        pi.registerMcpServer("idea", {
          ...base,
          exposure: "deferred",
          toolExposure: Object.fromEntries(state.directTools.map((name) => [name, "direct"])),
        });
      } catch {
        pi.registerMcpServer("idea", whole);
      }
    }

    if (state.guidance?.trim()) {
      pi.on("before_agent_start", (event) => {
        event.systemPromptOptions.sections.imux_idea_mcp = state.guidance;
      });
    }
  } catch {
    // IDEA integration must never prevent the Pi session from starting.
  }
}

/** 名单是 JSON 字符串数组；缺失或坏了返回空（退回整组直接给）。 */
function parseNames(text) {
  try {
    const names = JSON.parse(text || "[]");
    return Array.isArray(names) ? names.filter((name) => typeof name === "string" && name) : [];
  } catch {
    return [];
  }
}
