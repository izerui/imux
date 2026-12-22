const STATE_KEY = Symbol.for("com.github.izerui.imux.pi-idea-mcp");

export default async function (pi) {
  try {
    const fromEnvironment = {
      url: process.env.IMUX_IDEA_MCP_URL,
      projectPath: process.env.IMUX_IDEA_MCP_PROJECT,
      guidance: process.env.IMUX_IDEA_MCP_GUIDANCE,
      directTools: parseNames(process.env.IMUX_IDEA_MCP_DIRECT_TOOLS),
      directSince: process.env.IMUX_IDEA_MCP_DIRECT_SINCE,
    };
    delete process.env.IMUX_IDEA_MCP_URL;
    delete process.env.IMUX_IDEA_MCP_PROJECT;
    delete process.env.IMUX_IDEA_MCP_GUIDANCE;
    delete process.env.IMUX_IDEA_MCP_DIRECT_TOOLS;
    delete process.env.IMUX_IDEA_MCP_DIRECT_SINCE;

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
    // 原来的方式：整组一开始就交给模型。没拿到名单，或这版 pi 不到认逐个工具设置（toolExposure）的版本、读不到版本时用它：
    // 旧版不认这项设置时不一定报错，可能把整组都藏到搜索后面，常用的也找不到。版本由这里在 pi 里读，imux 启动前不查。
    const whole = { ...base, exposure: "direct" };
    if (!state.directTools.length || !(await piAtLeast(state.directSince))) {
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

/** 这版 pi 不低于 [since]（`主.次.修订`）。版本从 pi 自己的包里读（扩展经 pi 加载时能导入它）；读不到、看不懂都算不够。 */
async function piAtLeast(since) {
  const parts = (text) => {
    const match = /(\d+)\.(\d+)\.(\d+)/.exec(typeof text === "string" ? text : "");
    return match ? match.slice(1, 4).map(Number) : null;
  };
  const need = parts(since);
  let have = null;
  try {
    have = parts(await piVersion());
  } catch {
    return false;
  }
  if (!need || !have) return false;
  for (let i = 0; i < 3; i++) if (have[i] !== need[i]) return have[i] > need[i];
  return true;
}

// 包名在 0.99（有 registerMcpServer 的最早版本）之前已从 @mariozechner 改为 @earendil-works，不必再试旧名字。
async function piVersion() {
  return (await import("@earendil-works/pi-coding-agent")).VERSION;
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
