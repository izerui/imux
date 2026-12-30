import * as PiCodingAgent from "@earendil-works/pi-coding-agent";

const CURSOR_MARKER = "\x1b_pi:c\x07";
const BLINKING_BAR_CURSOR = "\x1b[5 q";
const FAKE_CURSOR_AFTER_MARKER = /\x1b_pi:c\x07\x1b\[7m(.*?)\x1b\[(?:0|27)m/g;
const RESIZE_CURSOR_RECOVERY = Symbol.for("com.github.izerui.imux.pi-resize-cursor-recovery");
const EDITOR_FOCUS = Symbol.for("com.github.izerui.imux.pi-editor-focus");

// Pi 在切换菜单、提问和普通输入时直接写入 Focusable.focused。保留自定义编辑器自己的访问器。
function observeEditorFocus(editor) {
  const current = globalThis[EDITOR_FOCUS];
  if (!current) return;
  current.editor = undefined;
  const descriptor = Object.getOwnPropertyDescriptor(editor, "focused");
  if (!descriptor?.configurable || !descriptor.writable || typeof descriptor.value !== "boolean") return;
  let focused = descriptor.value;
  Object.defineProperty(editor, "focused", {
    configurable: true,
    enumerable: descriptor.enumerable,
    get: () => focused,
    set(value) {
      if (value === focused) return;
      focused = value;
      // Pi 会在同一次切换中先失焦再聚焦，只发布本次切换的最终状态。
      queueMicrotask(() => {
        const current = globalThis[EDITOR_FOCUS];
        if (current?.editor === editor) current.publish();
      });
    },
  });
  current.editor = editor;
}

/**
 * IDEA 必须看到 pi 的硬件光标，macOS 输入法候选窗才会跟随；pi 默认又会在同一位置
 * 画一个反色假光标。中文双宽字符间移动后，两套 painter 还可能错开。
 *
 * 光标压在真实字符上时只移除反色样式并保留字符；光标在行尾时，pi 会人为追加一个
 * 反色空格作为假光标，必须连这个合成单元一起移除。marker 保留给 TUI 定位硬件光标，
 * 输入与已有自定义 editor 的其余行为不变。
 */
function stripFakeCursor(line, cursorAtLineEnd = false) {
  return line.replace(
    FAKE_CURSOR_AFTER_MARKER,
    (_match, cursorCell) => `${CURSOR_MARKER}${cursorAtLineEnd ? "" : cursorCell}`,
  );
}

function isCursorAtLineEnd(editor) {
  try {
    const cursor = editor.getCursor?.();
    const lines = editor.getLines?.();
    if (!cursor || !Array.isArray(lines) || typeof cursor.line !== "number" || typeof cursor.col !== "number") {
      return false;
    }
    const line = lines[cursor.line];
    return typeof line === "string" && cursor.col >= line.length;
  } catch {
    return false;
  }
}

function configureHardwareCursor(tui) {
  const terminal = tui?.terminal;
  if (!terminal || typeof terminal.write !== "function") return;

  terminal.write(BLINKING_BAR_CURSOR);
}

/**
 * pi regular-screen 的 full redraw 会先清屏、从左上角重画全部内容，再用相对行移动
 * 恢复硬件光标。IDEA 262 在 resize/reflow 时可能已经改变物理 viewport，使这次相对
 * 移动仍停在 footer。只在终端宽度实际变化后补一次可见屏幕绝对定位；
 * 普通生成帧完整走 pi 原生输出，不拦截也不延迟。
 */
function observeTerminalWidth(tui, renderWidth) {
  if (!tui || tui.mode !== "regular" || typeof tui.positionHardwareCursor !== "function") return;

  let state = tui[RESIZE_CURSOR_RECOVERY];
  if (!state) {
    const originalPositionHardwareCursor = tui.positionHardwareCursor;
    state = {
      lastWidth: undefined,
      restoreAfterResize: false,
    };
    tui[RESIZE_CURSOR_RECOVERY] = state;
    tui.positionHardwareCursor = function (cursorPosition, totalLines) {
      const result = originalPositionHardwareCursor.call(this, cursorPosition, totalLines);
      if (!state.restoreAfterResize) return result;
      state.restoreAfterResize = false;

      const terminal = this?.terminal;
      const rows = Number(terminal?.rows);
      const row = Number(cursorPosition?.row);
      const col = Number(cursorPosition?.col);
      if (
        typeof terminal?.write !== "function"
        || !Number.isFinite(rows)
        || rows <= 0
        || !Number.isFinite(totalLines)
        || totalLines <= 0
        || !Number.isFinite(row)
        || !Number.isFinite(col)
      ) {
        return result;
      }

      const viewportTop = Math.max(0, totalLines - rows);
      const screenRow = Math.max(0, Math.min(rows - 1, row - viewportTop));
      const screenCol = Math.max(0, col);
      terminal.write(`\x1b[${screenRow + 1};${screenCol + 1}H`);
      return result;
    };
  }

  const terminalWidth = Number(tui.terminal?.columns);
  const width = Number.isFinite(terminalWidth) && terminalWidth > 0 ? terminalWidth : Number(renderWidth);
  if (!Number.isFinite(width) || width <= 0) return;
  if (state.lastWidth !== undefined && state.lastWidth !== width) {
    state.restoreAfterResize = true;
  }
  state.lastWidth = width;
}

function installHardwareCursorEditor(ctx) {
  if (ctx?.mode !== "tui") return;
  if (typeof ctx.ui?.getEditorComponent !== "function" || typeof ctx.ui?.setEditorComponent !== "function") return;

  const wrapperKey = Symbol.for("com.github.izerui.imux.pi-cursor-editor");
  const previousFactory = ctx.ui.getEditorComponent();
  if (previousFactory?.[wrapperKey]) return;

  const CustomEditor = PiCodingAgent.CustomEditor;
  if (!previousFactory && typeof CustomEditor !== "function") return;

  const factory = (tui, theme, keybindings) => {
    configureHardwareCursor(tui);
    // settings.showHardwareCursor=false 会覆盖环境变量；只在 imux 的 TUI 实例上重新启用，
    // 不改写用户配置文件，也不影响用户从普通终端启动的 pi。
    tui.setShowHardwareCursor?.(true);
    const editor = previousFactory
      ? previousFactory(tui, theme, keybindings)
      : new CustomEditor(tui, theme, keybindings);
    try {
      observeEditorFocus(editor);
    } catch { /* 自定义编辑器可能不允许改写属性，仍按 Pi 交互事件上报。 */ }
    const render = editor.render.bind(editor);
    editor.render = (width) => {
      observeTerminalWidth(tui, width);
      const cursorAtLineEnd = isCursorAtLineEnd(editor);
      return render(width).map((line) => stripFakeCursor(line, cursorAtLineEnd));
    };
    return editor;
  };
  factory[wrapperKey] = true;
  ctx.ui.setEditorComponent(factory);
}

/**
 * imux 会话上报与 IDEA 光标适配扩展。
 *
 * pi 不对外暴露「此刻在跑哪个会话」：没有运行态文件、不持有会话文件句柄，
 * 又因为设了 process.title 而让 ps 读不到它的环境变量。于是改由 pi 自己说——
 * 每次会话开始或切换（/new、/resume、/fork、/clone）都报一次，
 * imux 据此把终端标签页迁到新会话上。
 *
 * 四条硬约束，改动时不要破坏：
 * 1. 不 await：阻塞 session_start 会让用户敲 /new 时卡顿
 * 2. 全程吞异常：本扩展的任何故障都不该影响用户的 pi 会话
 * 3. 短超时：IDE 已关闭或端口变了，不能把 pi 拖住
 * 4. IDEA 下保留硬件光标定位，但去掉 pi 与之重叠的反色假光标
 *
 * 上报部分不解析、不改动会话内容；光标适配只包装 pi 官方 editor 扩展点。
 */
export default function (pi) {
  // 整个函数体都要兜住，不能只兜回调内部。`pi.on(...)` 这次调用本身也会抛：
  // pi 若改了扩展 API（on 改名、签名变化、事件名不再受支持），TypeError 会直接
  // 抛给 pi 的扩展加载器，用户的会话可能因此起不来——而这个扩展只负责标签页跟随，
  // 它的任何故障都不该有这种代价。降级要求是「脚本缺失 / 内置服务未就绪 /
  // pi 版本变更导致 API 不兼容」三种都退回不上报但会话正常启动，这一层守的是第三种。
  try {
    const stateKey = Symbol.for("com.github.izerui.imux.pi-reporter");
    const fromEnvironment = {
      url: process.env.IMUX_REPORT_URL,
      token: process.env.IMUX_TOKEN,
      tabId: process.env.IMUX_TAB,
    };

    // pi 的 bash 工具继承当前进程环境。凭据只在首次加载时读取，随后立即删除，
    // 避免用户执行的子进程拿到本机 HTTP 接口令牌。/new、/resume 会重载扩展，
    // 所以把凭据留在不会传给子进程的 globalThis 上供新实例恢复。
    if (!globalThis[stateKey] && fromEnvironment.url && fromEnvironment.token && fromEnvironment.tabId) {
      globalThis[stateKey] = Object.freeze(fromEnvironment);
    }
    delete process.env.IMUX_REPORT_URL;
    delete process.env.IMUX_TOKEN;
    delete process.env.IMUX_TAB;

    const credentials = globalThis[stateKey];
    const progressState = globalThis[Symbol.for("com.github.izerui.imux.pi-progress-events")] ??= { sequence: 0 };

    const post = (body) => fetch(credentials.url, {
      method: "POST",
      headers: { "content-type": "application/json", "x-imux-token": credentials.token },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(1000),
    });

    // 只同步当前输入状态。网络失败时旧状态立即让位于新状态，计时器不阻止进程退出。
    const publishInput = async (body, delay = 200) => {
      if (progressState.input !== body) return;
      try {
        const response = await post(body);
        if (response?.ok !== false || (response.status >= 400 && response.status < 500)) return;
      } catch { /* IDE 暂时不可达 */ }
      if (progressState.input === body) {
        setTimeout(() => publishInput(body, Math.min(delay * 2, 5000)), delay).unref?.();
      }
    };

    const report = (type, ctx, stopReason, messageId) => {
      if (!credentials?.url || !credentials?.token || !credentials?.tabId) return;
      try {
        const sessionId = ctx?.sessionManager?.getSessionId?.();
        const cwd = ctx?.sessionManager?.getCwd?.();
        if (!sessionId || !cwd) return;
        const body = {
          type,
          tabId: credentials.tabId,
          sessionId,
          cwd,
          sequence: String(++progressState.sequence),
          timestampMillis: String(Date.now()),
        };
        if (type === "ui_prompt_start" || type === "ui_prompt_end") {
          progressState.input = body;
          void publishInput(body);
          return;
        }
        // 每次常规上报都带当前快照，换会话时不依赖两个 HTTP 请求的到达次序。
        const editor = globalThis[EDITOR_FOCUS]?.editor;
        if (editor) body.inputWaiting = String(!editor.focused);
        if (stopReason) body.stopReason = stopReason;
        if (messageId) body.messageId = messageId;
        try {
          // Pi can navigate without writing a new entry. Pair the selection with the file tail
          // so a late notification cannot hide a newer reply.
          const leaf = ctx.sessionManager.getLeafId?.();
          if (leaf !== undefined) {
            const tail = ctx.sessionManager.getEntries?.()?.at(-1)?.id;
            if (tail && (leaf !== tail || (type === "context_update" && !messageId))) {
              body.branchTailId = tail;
              body.branchLeafId = leaf ?? "";
            }
          }
        } catch { /* Branch metadata is optional on older Pi versions. */ }
        try {
          const tools = pi.getActiveTools?.();
          // 不截断或丢弃未知名字：否则面板会把残缺清单当作完整清单，误报数量甚至显示「无」。
          if (Array.isArray(tools) && tools.every(t => typeof t === "string" && /^[\w.-]+$/.test(t))) {
            body.activeTools = [...new Set(tools)].join(",");
            try {
              const active = new Set(tools);
              const descriptions = Object.create(null);
              let remaining = 32768;
              for (const tool of pi.getAllTools?.() ?? []) {
                if (!active.has(tool.name) || typeof tool.description !== "string") continue;
                const text = tool.description.trim();
                if (!text) continue;
                const cost = Buffer.byteLength(JSON.stringify([tool.name, text]));
                if (cost > remaining) continue;
                remaining -= cost;
                descriptions[tool.name] = text;
              }
              if (Object.keys(descriptions).length) body.toolDescriptions = descriptions;
            } catch { /* An older Pi may only report names. */ }
          }
          const usage = ctx.getContextUsage?.();
          if (Number.isFinite(usage?.percent) && usage.percent >= 0) body.contextPercent = String(Math.round(usage.percent));
          if (Number.isSafeInteger(usage?.tokens) && usage.tokens >= 0) body.contextTokens = String(usage.tokens);
          if (Number.isSafeInteger(usage?.contextWindow) && usage.contextWindow > 0) body.contextWindow = String(usage.contextWindow);
          if (usage && !messageId) {
            const branch = ctx.sessionManager.getBranch?.();
            const assistant = branch?.findLast?.(entry => entry.type === "message" && entry.message?.role === "assistant");
            if (assistant?.id) body.messageId = assistant.id;
          }
        } catch { /* Older extensions may supply neither field. */ }
        try {
          const commands = pi.getCommands?.();
          if (Array.isArray(commands)) {
            const skills = commands.filter(c => c.source === "skill" && typeof c.name === "string");
            body.skillNames = skills.map(c => c.name.replace(/^skill:/, "")).filter(n => n && !n.includes("\n")).join("\n");
            body.skillLocations = Object.fromEntries(skills.filter(c => typeof c.sourceInfo?.path === "string")
              .map(c => [c.name.replace(/^skill:/, ""), c.sourceInfo.path]));
            body.skillDescriptions = Object.fromEntries(skills.filter(c => typeof c.description === "string" && c.description.trim())
              .map(c => [c.name.replace(/^skill:/, ""), c.description.trim()]));
          }
        } catch { /* Skill discovery is optional. */ }
        if (type === "session_start") {
          const failures = globalThis[Symbol.for("com.github.izerui.imux.pi-mcp")]?.registrationFailures;
          if (Array.isArray(failures)) body.failedMcpServers = failures.join(",");
        }
        post(body).catch(() => {});
      } catch {
        // 故意留空：上报失败只影响标签页跟随，绝不能影响会话本身
      }
    };

    pi.on("session_start", async (_event, ctx) => {
      progressState.input = undefined;
      const focus = globalThis[EDITOR_FOCUS] ??= {};
      focus.publish = () => {
        if (!focus.editor) return;
        const type = focus.editor.focused ? "ui_prompt_end" : "ui_prompt_start";
        if (progressState.input?.type !== type) report(type, ctx);
      };
      try {
        // 光标适配不依赖 HTTP 上报服务；endpoint 暂不可用时也不能退回双光标。
        installHardwareCursorEditor(ctx);
      } catch {
        // editor API 或渲染实现变化时退回 pi 默认 editor，不影响会话与上报
      }
      report("session_start", ctx);
      focus.publish();
    });

    // 没有凭据时只保留光标适配，不注册无意义的终态上报。
    if (!credentials?.url || !credentials?.token || !credentials?.tabId) return;
    try {
      pi.on("session_tree", (_event, ctx) => report("context_update", ctx));
    } catch { /* File ancestry still works without the navigation event. */ }

    // message_end 已经过最终消息归一化；同步 handler 里只发起 fire-and-forget，
    // 不 await、不读 transcript，也不把用户正文带出进程。失败仍由文件增量索引兜底。
    pi.on("message_end", (event, ctx) => {
      if (event?.message?.role !== "user") return;
      report("user_message", ctx);
    });

    // 不提供标准 focused 属性的编辑器仍使用 Pi 的外层交互事件。
    try {
      pi.on("ui_prompt_start", (_event, ctx) => {
        if (!globalThis[EDITOR_FOCUS]?.editor) report("ui_prompt_start", ctx);
      });
      pi.on("ui_prompt_end", (_event, ctx) => {
        if (!globalThis[EDITOR_FOCUS]?.editor) report("ui_prompt_end", ctx);
      });
    } catch {
      // Older Pi versions may not expose prompt events; keep the existing lifecycle integration.
    }

    // error / length 可能先触发 pi 的自动重试或自动压缩，不能在会话文件刚写下时
    // 就当作整轮结束。agent_settled 是 pi 明确提供给状态集成的最终信号：
    // 到这里已没有 retry、compaction retry 或排队的 follow-up。
    pi.on("agent_settled", async (_event, ctx) => {
      try {
        const branch = ctx?.sessionManager?.getBranch?.();
        if (!Array.isArray(branch)) return;
        const lastAssistant = branch.findLast?.(
          (entry) => entry?.type === "message" && entry?.message?.role === "assistant",
        ) ?? branch.toReversed().find(
          (entry) => entry?.type === "message" && entry?.message?.role === "assistant",
        );
        const stopReason = lastAssistant?.message?.stopReason;
        if (!lastAssistant?.id) return;
        if (stopReason === "error" || stopReason === "length") {
          report("agent_settled", ctx, stopReason, lastAssistant.id);
        } else if (stopReason === "stop") {
          report("context_update", ctx, undefined, lastAssistant.id);
        }
      } catch {
        // 同上：终态补报失败不能影响 pi
      }
    });
  } catch {
    // 同上：注册失败就彻底不上报，但 pi 会话必须照常启动
  }
}
