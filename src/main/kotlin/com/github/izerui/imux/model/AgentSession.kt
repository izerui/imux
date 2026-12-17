package com.github.izerui.imux.model

import java.nio.file.Path
import java.time.Instant

/**
 * [displayName] 是产品全称，用在有横向空间的地方——会话树分组、新建会话弹窗。
 * [shortName] 用在通知副标题：那一行还要挤下耗时或等待原因，
 * 「Code」二字不带任何信息量，让位给真正要读的部分。
 */
enum class AgentType(
    val displayName: String,
    val shortName: String,
    val cli: String,
    val vendor: String,
    /**
     * CLI 是否自己维护运行态文件（claude 的 `~/.claude/sessions/<pid>.json`）。
     *
     * 有的话状态是一手的，打开会话就知道在不在跑；没有的话只能从会话文件的轮次信号推断，
     * 归 [com.github.izerui.imux.turn.TurnWatcher] 监控。两条路同时走会让同一轮完成被报两次。
     *
     * 读运行态文件的只有 Claude 一种读法（`ClaudeRuntimeIndex`，总调度里按 Claude 的格式整体读），还没按家拆开：
     * 新接的智能体即便也有运行态文件，也不能直接把这里设成真，得先把那份读取改成按家分派。`AgentCapabilitiesTest` 钉住了这一点。
     */
    val hasRuntimeStatusFile: Boolean = false,
    /**
     * 会话 id 能否在启动前由 imux 定下（pi 的 `--session-id`）。
     *
     * 能的话终端与会话从启动那一刻就绑好了，不必等 CLI 落盘再靠时间窗认领，
     * 也不必事后翻进程表探测漂移，见 [com.github.izerui.imux.session.LiveSessionProbe]。
     */
    val preassignsSessionId: Boolean = false,
    /**
     * 输入法组合文本是否需要画在覆盖层上，而不是交给平台默认的 inline inlay。
     *
     * 需要它的是**流式重绘、每帧都移动终端光标**的 TUI：光标一动平台就重建 inlay，
     * 而 inline inlay 参与 soft-wrap 计算，于是输入区在打字期间反复抽行。
     * claude 不需要——它走 `CLAUDE_CODE_NATIVE_CURSOR` 维护真实光标，
     * 平台原生路径就能正确定位，见 [com.github.izerui.imux.launch.launchEnvironment]。
     */
    val needsImeCompositionOverlay: Boolean = false,
    // 以下能力开关故意不给默认值：新增智能体时编译器逼着它对每一项表态，
    // 不会悄悄落进某一家的分支。上层代码看开关，不写「是不是某一家」。
    /** imux 的会话保温（按钮、mod、倒计时续期）。现在只有 Claude。 */
    val supportsCacheKeepalive: Boolean,
    /** 有能从手机作答的审查菜单（Codex 的 `/review`）。现在只有 Codex。 */
    val hasReviewMenu: Boolean,
    /** 手机能答复权限确认。现在只有 Claude。 */
    val answersPermissionsFromPhone: Boolean,
    /** 经 `--settings` 注入 http 钩子（生命周期、权限请求）。现在只有 Claude。 */
    val hooksViaSettings: Boolean,
    /** imux 的 MCP 服务要靠扩展脚本登记，不能用启动参数直接带。现在只有 Pi。 */
    val mcpViaExtension: Boolean,
    /** 有扩展主动上报会话状态（能力清单、轮次收口）。现在只有 Pi。 */
    val hasSessionReportChannel: Boolean,
    /** 需要从屏幕检测「等待用户输入」。现在只有 Codex。 */
    val detectsInputWaiting: Boolean,
    /**
     * 启动参数能指定会话编号（claude、pi 的 `--session-id`），imux 新建时预先生成。
     * 与 [preassignsSessionId] 不同：那个说的是「一启动就绑定、不必事后探测进程」，
     * Claude 虽能指定编号，绑定仍靠它的运行态文件，所以那个只对 Pi 为真。现在 Claude、Pi 为真。
     */
    val acceptsSessionIdAtLaunch: Boolean,
    /**
     * 开着标签时要单独盯会话文件：续聊几天前的会话时，文件留在旧日期目录里，按目录监听看不到它的新内容。
     * 现在只有 Codex。
     */
    val watchesSessionFileDirectly: Boolean,
    /**
     * 有 `/compact` 命令：会话信息里的「压缩上下文」往终端发这条命令。没有的家按钮置灰并写明原因，
     * 否则发过去只是一句普通的话。现在三家都有。
     */
    val hasCompactCommand: Boolean,
    /** 能在 Windows 上用；不能的家在 Windows 上不出现在可选的智能体里（新建、交接、结对、先聊再做都从已启用里取），设置页置灰写明。现在三家都能。 */
    val runsOnWindows: Boolean,
    /**
     * 只有在一轮进行中才认得出它的进程在跑哪个会话（例如靠一轮里才占着的锁文件认领）。为真时，无主会话第一次没认上，
     * 之后它每有新动静就再探测一次，见 [com.github.izerui.imux.session.WorkingOnlyClaims]。现在三家都随时认得出。
     */
    val claimableOnlyWhileWorking: Boolean,
) {
    CLAUDE(
        "Claude Code",
        "Claude",
        "claude",
        "Anthropic",
        hasRuntimeStatusFile = true,
        supportsCacheKeepalive = true,
        hasReviewMenu = false,
        answersPermissionsFromPhone = true,
        hooksViaSettings = true,
        mcpViaExtension = false,
        hasSessionReportChannel = false,
        detectsInputWaiting = false,
        acceptsSessionIdAtLaunch = true,
        watchesSessionFileDirectly = false,
        hasCompactCommand = true,
        runsOnWindows = true,
        claimableOnlyWhileWorking = false,
    ),
    CODEX(
        "Codex",
        "Codex",
        "codex",
        "OpenAI",
        needsImeCompositionOverlay = true,
        supportsCacheKeepalive = false,
        hasReviewMenu = true,
        answersPermissionsFromPhone = false,
        hooksViaSettings = false,
        mcpViaExtension = false,
        hasSessionReportChannel = false,
        detectsInputWaiting = true,
        acceptsSessionIdAtLaunch = false,
        watchesSessionFileDirectly = true,
        hasCompactCommand = true,
        runsOnWindows = true,
        claimableOnlyWhileWorking = false,
    ),
    PI(
        "Pi",
        "Pi",
        "pi",
        "Earendil Works",
        preassignsSessionId = true,
        needsImeCompositionOverlay = true,
        supportsCacheKeepalive = false,
        hasReviewMenu = false,
        answersPermissionsFromPhone = false,
        hooksViaSettings = false,
        mcpViaExtension = true,
        hasSessionReportChannel = true,
        detectsInputWaiting = false,
        acceptsSessionIdAtLaunch = true,
        watchesSessionFileDirectly = false,
        hasCompactCommand = true,
        runsOnWindows = true,
        claimableOnlyWhileWorking = false,
    ),
    /**
     * Microsoft 的 freehand（Python 写的 CLI）。只支持 macOS、Linux；imux 不写它的全局配置，提示语、工具服务、显示模式都在启动时
     * 经注入脚本带入，见 docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md 第七节。
     */
    FREEHAND(
        "Freehand",
        "Freehand",
        "freehand",
        "Microsoft",
        // 输入行在普通显示模式下也随输出重绘，与 Codex、Pi 一样画在覆盖层上（用户在 imux 标签里实测中文输入正常）
        needsImeCompositionOverlay = true,
        supportsCacheKeepalive = false,
        hasReviewMenu = false,
        answersPermissionsFromPhone = false,
        hooksViaSettings = false,
        mcpViaExtension = false,
        hasSessionReportChannel = false,
        detectsInputWaiting = false,
        acceptsSessionIdAtLaunch = false,
        // 续聊几天前的会话时，它的记录在旧日期开头的会话目录里，按「今天、昨天」盯的目录里看不到
        watchesSessionFileDirectly = true,
        hasCompactCommand = false,
        runsOnWindows = false,
        // 只在一轮进行中占着会话锁文件，空闲时认不出它在跑哪个会话
        claimableOnlyWhileWorking = true,
    ),
}

data class AgentSession(
    val id: String,
    val title: String,
    val agentType: AgentType,
    val lastActiveAt: Instant,
    /** 会话创建时刻，供需要稳定识别会话年龄的场景使用。 */
    val createdAt: Instant,
    /** 该会话在 CLI 会话库中的落盘位置，供轮次监控增量读取。 */
    val filePath: Path,
)
