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
    /** imux 的会话保温（按钮、续问器、倒计时续期）。现在 Claude、Freehand（只在 anthropic 接口上续得了，别的接口按钮置灰写明）。 */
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
    /**
     * imux 挂上的 MCP 工具怎样交给模型（见 [McpToolListing]）：引导词据此说列表里没有的工具去哪里找。
     * Claude、Codex、Pi 的 IDEA MCP 只直接给常用的几个、其余用自带的工具搜索；Freehand 只有 bash，
     * 常用的由注入脚本补进列表、其余在 bash 里用它的 `mcp call` 命令。
     */
    val mcpToolListing: McpToolListing,
    /** 工具调用（终端命令、MCP 工具）在终端里怎样折叠成一行，见 [ToolFolding]。 */
    val toolFolding: ToolFolding,
    /** imux 往会话里送一条消息（结对意见、会话传话、手机发来的话……）时，怎样不经过输入框直接交给 CLI，见 [MessageDelivery]。 */
    val messageDelivery: MessageDelivery,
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
        mcpToolListing = McpToolListing.COMMON_THEN_SEARCH,
        // imux 打包的 mod（imux-tool-fold）改画工具调用的那一行，设置里可关
        toolFolding = ToolFolding.CLAUDE_MOD,
        // imux 打包的 mod（imux-inbox）用插件接口提交消息
        messageDelivery = MessageDelivery.CLAUDE_MOD,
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
        // IDEA MCP 登记两次：常用的那份直接给，其余那份放在工具搜索后面（见 CodexLaunchFormat）
        mcpToolListing = McpToolListing.COMMON_THEN_SEARCH,
        // 没有改界面的扩展机制
        toolFolding = ToolFolding.NONE,
        messageDelivery = MessageDelivery.CODEX_QUEUE,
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
        // 整组放在工具搜索后面，常用的几个单独设成直接给（pi 的 toolExposure，见 pi-imux-idea-mcp.js）
        mcpToolListing = McpToolListing.COMMON_THEN_SEARCH,
        // 扩展能重画内置工具（官方示例 minimal-mode.ts），imux 尚未接
        toolFolding = ToolFolding.NONE,
        messageDelivery = MessageDelivery.PI_EXTENSION,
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
        // 只有 anthropic 接口续得了（它给请求打缓存标记）；别的接口续问器报 warmable=false，按钮置灰写明
        supportsCacheKeepalive = true,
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
        // 只给模型 bash 一个工具；imux 的服务与 IDEA 的常用工具由注入脚本补进列表，见 src/main/freehand/sitecustomize.py
        mcpToolListing = McpToolListing.COMMON_THEN_COMMAND,
        // 自己的界面本来就把连续的命令收成一行摘要、失败的露出末尾，ctrl+o 展开
        toolFolding = ToolFolding.BUILT_IN,
        messageDelivery = MessageDelivery.FREEHAND_INJECTION,
    ),
}

/**
 * imux 挂上的 MCP 工具怎样交给模型。IDEA MCP 全部 58 个约 2 万 token、每轮都要带，一半是调试；能逐个工具控制的家只直接给常用的
 * 那几个（[com.github.izerui.imux.launch.IDEA_DIRECT_TOOLS]），其余放到用到再找。imux 自己的几组服务一律全部直接给。
 */
enum class McpToolListing {
    /** 全部直接在模型的工具列表里。 */
    EVERY_TOOL,

    /** IDEA MCP 只直接给常用的几个，其余用 CLI 自带的工具搜索按名字找出来再调用。 */
    COMMON_THEN_SEARCH,

    /** IDEA MCP 只直接给常用的几个，其余在 bash 里用 CLI 的 MCP 命令调用（CLI 没有工具搜索，只有 bash）。 */
    COMMON_THEN_COMMAND,
}

/**
 * Claude 和 Codex 里 IDEA MCP 不提前的那一份：工具名是 `mcp__idea_more__…`。
 * 统计调用时归回 `idea`（SessionUsage 的 canonicalServer）。放在这一层，启动与会话统计都能引用。
 */
/**
 * 工具调用在终端里怎样折叠（参照 Freehand：每次调用一行，连着的用连线串起来，输出按 ctrl+o 看）。
 * 新增智能体时 [AgentType.toolFolding] 逼着表态。
 */
enum class ToolFolding {
    /** imux 启动时用 `--plugin-dir` 带上打包的 Claude Code mod（`src/main/claude-mods/imux-tool-fold`），设置里可关。 */
    CLAUDE_MOD,
    /** CLI 自己的界面就会折叠，imux 不用做什么。 */
    BUILT_IN,
    /** 不折叠：没有能改画工具调用的扩展机制，或 imux 还没接。 */
    NONE,
}

/**
 * imux 往会话里送一条消息时，怎样直接交给 CLI、不经过用户的输入框（经输入框粘贴再回车，会把用户没发出去的草稿一起提交）。
 * 新增智能体时 [AgentType.messageDelivery] 逼着表态。不管哪种，这次会话的 CLI 接不上（版本旧、注入失效、会话还没有编号）
 * 时都照旧粘贴到输入框再回车，见 `com.github.izerui.imux.terminal.deliverMessage`。
 */
enum class MessageDelivery {
    /** 打包的 Claude Code mod（`src/main/claude-mods/imux-inbox`）向 imux 取信，用 `$.prompt.submit` 提交。 */
    CLAUDE_MOD,
    /** Pi 的会话工具扩展（`src/main/js/pi-imux-mcp.js`）向 imux 取信，用 `pi.sendUserMessage` 提交。 */
    PI_EXTENSION,
    /** Freehand 的注入脚本（`src/main/freehand/imux_inbox.py`）向 imux 取信，照它处理一次回车的流程交给它。 */
    FREEHAND_INJECTION,
    /** Codex 自带的 `codex queue --thread <会话> --message <正文>`，imux 起一个进程送进去。 */
    CODEX_QUEUE,
}

const val IDEA_MORE_SERVER = "idea_more"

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
