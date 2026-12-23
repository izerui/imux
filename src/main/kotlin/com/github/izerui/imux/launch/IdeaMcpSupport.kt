package com.github.izerui.imux.launch

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.settings.DEFAULT_IDEA_MCP_PORT
import com.github.izerui.imux.settings.GuidanceCapability
import com.github.izerui.imux.settings.GuidanceRole
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.toolDescriptionLanguageGuidance
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import java.net.InetSocketAddress
import java.net.Socket

private const val IDEA_MCP_SETTINGS_ID = "com.intellij.mcpserver.settings"
private const val NOTIFICATION_GROUP = "imux.ideaMcp"

private val LOG = logger<IdeaMcpReadiness>()

/**
 * JetBrains MCP Server 认的项目定向请求头。
 *
 * **多项目窗口下这不是锦上添花，是必需品。** 不带它时，任何没有显式 `projectPath` 实参的
 * 工具调用都会被服务端拒绝，返回「Unable to determine the target project」并要求模型
 * 反过来问用户选哪个项目——本机开着 3 个项目时实测如此。带上之后，同一个调用不传任何
 * 参数就能正确落到本标签所属的项目。
 *
 * 名字取自 `com.intellij.mcpserver.stdio.McpStdioRunnerKt.IJ_MCP_SERVER_PROJECT_PATH`；
 * 服务端在 `/stream` 与 `/sse` 的路由入口直接 `request.headers[...]` 读它。
 */
internal const val IDEA_MCP_PROJECT_HEADER = "IJ_MCP_SERVER_PROJECT_PATH"

/** TOML 字符串数组，给 Codex 的 `-c` 参数用。 */
internal fun tomlStringArray(values: List<String>): String = values.joinToString(",", "[", "]") { tomlBasicString(it) }

internal data class IdeaMcpEndpoint(
    val port: Int,
    val projectPath: String,
    val deferredTools: List<String> = emptyList(),
    val verifiedExecutable: ClaudeExecutable? = null,
) {
    val url: String = "http://127.0.0.1:$port/stream"
}

/** 命令、环境和引导共用一次启动的结果。读取工具清单只在后台进行。 */
internal data class IdeaToolPlan(val endpoint: IdeaMcpEndpoint?, val listing: McpToolListing)

/** 在启动准备阶段调用一次，命令、引导和环境变量共用它的结果。不查 CLI 版本：要看版本的家在启动时当场判断（见 [withIdeaMcpArguments]）。 */
internal fun configuredIdeaTools(project: Project, projectPath: String, agentType: AgentType): IdeaToolPlan =
    prepareIdeaTools(agentType, configuredIdeaMcpEndpoint(project, projectPath))

private val TOOL_NAME = Regex("[A-Za-z0-9_-]+")

internal fun prepareIdeaTools(
    agentType: AgentType,
    endpoint: IdeaMcpEndpoint?,
    verify: ((IdeaMcpEndpoint) -> IdeaMcpEndpoint?)? = AgentLaunchFormat.forAgent(agentType).verifyToolGroups,
): IdeaToolPlan {
    val listing = agentType.mcpToolListing
    if (endpoint == null || listing == McpToolListing.EVERY_TOOL || verify == null) {
        return IdeaToolPlan(endpoint, listing)
    }
    val split = verify(endpoint) ?: return IdeaToolPlan(endpoint, McpToolListing.EVERY_TOOL)
    return IdeaToolPlan(split, listing)
}

/** 只支持逐名排除时，必须知道完整的补集。名字不能带权限通配符或 shell 元字符。 */
internal fun IdeaMcpEndpoint.splitFor(names: Set<String>): IdeaMcpEndpoint? {
    val deferred = names.filterNot { it in IDEA_DIRECT_TOOLS }
    if (deferred.isEmpty() || deferred.size == names.size || deferred.any { !TOOL_NAME.matches(it) }) {
        return null
    }
    return copy(deferredTools = deferred.sorted())
}

/** 两份注册使用互补的名单。整组加载时不设过滤条件。 */
internal val McpToolListing.directIdeaTools: List<String>?
    get() = when (this) {
        McpToolListing.EVERY_TOOL -> null
        McpToolListing.COMMON_THEN_SEARCH, McpToolListing.COMMON_THEN_COMMAND -> IDEA_DIRECT_TOOLS
    }

internal fun configuredIdeaMcpEndpoint(
    project: Project,
    projectPath: String,
): IdeaMcpEndpoint? {
    val settings = ImuxSettings.getInstance().state
    return IdeaMcpReadiness.getInstance(project).endpointFor(
        injectEnabled = settings.injectIdeaMcp,
        configuredPort = settings.ideaMcpPort.takeIf { it in 1..65535 } ?: DEFAULT_IDEA_MCP_PORT,
        projectPath = projectPath,
    )
}

/**
 * 引导词没有单独开关：挂了哪组工具就带哪部分，都没挂时为 null。[capabilities] 由提供工具的功能声明，
 * [role] 说明拿到引导词的智能体是来干活的还是只查不改的（副驾驶审查、需求澄清）。
 */
internal fun configuredAgentGuidance(
    ideaMcp: Boolean,
    capabilities: Set<GuidanceCapability>,
    role: GuidanceRole = GuidanceRole.WORKER,
    /** 这家怎样把挂上的工具交给模型（[com.github.izerui.imux.model.AgentType.mcpToolListing]）；故意不给默认值，新入口必须表态。 */
    listing: com.github.izerui.imux.model.McpToolListing,
): String? = ImuxSettings.getInstance().agentGuidance(ideaMcp, capabilities, role, listing)

/**
 * 这次启动 IDEA 工具是否真的挂得上：关了注入（[endpoint] 为 null）就没有；Pi 还要插件里的扩展脚本在，
 * 脚本缺失时工具挂不上，引导词也不能再讲 IDEA 工具。Claude、Codex 由启动参数直接挂上，只看端点。
 */
internal fun ideaMcpAttached(
    agentType: com.github.izerui.imux.model.AgentType,
    endpoint: IdeaMcpEndpoint?,
    piScript: () -> java.nio.file.Path? = ::piIdeaMcpScript,
): Boolean = endpoint != null && (!agentType.mcpViaExtension || piScript() != null)

/**
 * 「最终回复说人话」引导词；关闭或内容为空时返回 null。
 *
 * 与 IDEA MCP 无关：关掉 MCP 注入照样生效。只给 imux 打开的会话终端用——
 * 副驾驶审查、需求澄清等一次性调用的输出由程序解析，不能被改写法。
 */
internal fun plainReplyGuidanceOf(settings: ImuxSettings): String? =
    settings.plainReplyGuidance.takeIf { settings.state.plainReplyEnabled && it.isNotBlank() }

/** 「修问题先找根因」引导词；关闭或内容为空时返回 null。注入范围同 [plainReplyGuidanceOf]。 */
internal fun rootCauseGuidanceOf(settings: ImuxSettings): String? =
    settings.rootCauseGuidance.takeIf { settings.state.rootCauseFixEnabled && it.isNotBlank() }

/**
 * 会话终端启动时交给 CLI 的工作方式引导：修问题的做法在前，回复写法在后（回复引导讲的是「最终回复」，放最后读起来顺）。
 * 附加功能声明了 [GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE]（工具折叠）时，中间再加一段「命令说明按界面语言写」。
 * 全都没有时为 null。下游仍按「回复引导」那一条通道注入：claude、codex 合进系统提示，pi 走环境变量与独立扩展。
 */
internal fun configuredSessionGuidance(capabilities: Set<GuidanceCapability> = emptySet()): String? =
    sessionGuidanceOf(ImuxSettings.getInstance(), capabilities)

internal fun sessionGuidanceOf(settings: ImuxSettings, capabilities: Set<GuidanceCapability> = emptySet()): String? =
    joinGuidance(
        rootCauseGuidanceOf(settings),
        if (GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE in capabilities) toolDescriptionLanguageGuidance(settings.language) else null,
        plainReplyGuidanceOf(settings),
    )

internal fun canConnectToIdeaMcp(
    port: Int,
    timeoutMillis: Int = 250,
): Boolean =
    runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMillis)
        }
        true
    }.getOrDefault(false)

/** 本次会话要不要注入，以及注入时是否提示端口不可达。 */
internal sealed interface IdeaMcpDecision {
    data class Inject(
        val endpoint: IdeaMcpEndpoint,
        val notifyUnavailable: Boolean,
    ) : IdeaMcpDecision

    /** 用户在 imux 里关掉了注入：这是显式选择，不提示。 */
    data object Disabled : IdeaMcpDecision
}

/**
 * 决定本次会话用哪个端点。Imux 设置是唯一配置来源；探测只决定是否提示。
 *
 * 端口暂时不可达仍然注入：IDE 启动早期 MCP Server 与标签恢复存在竞态，若探测结果
 * 决定注不注入，恢复出来的会话会永久缺少 IDEA 工具。CLI 自己负责连接与重连，imux
 * 只用探测结果给用户一个设置入口。
 */
internal fun decideIdeaMcp(
    injectEnabled: Boolean,
    configuredPort: Int,
    projectPath: String,
    probe: (Int) -> Boolean,
    shouldNotify: (Int) -> Boolean,
): IdeaMcpDecision {
    if (!injectEnabled) return IdeaMcpDecision.Disabled

    val reachable = probe(configuredPort)
    return IdeaMcpDecision.Inject(
        endpoint = IdeaMcpEndpoint(configuredPort, projectPath),
        notifyUnavailable = !reachable && shouldNotify(configuredPort),
    )
}

/**
 * 端口可达性的**短时缓存**，外加「不可达」的边沿检测。
 *
 * 为什么需要缓存：一次会话启动会分别在 `createView` 与 `newCommand` / `resumeCommand`
 * 里各问一次。缓存避免同一次启动重复建立回环连接，也保证提示去重状态一致。
 *
 * 为什么可以同步探测：目标是 127.0.0.1。端口在监听时连接在亚毫秒级返回，没监听时内核直接
 * 回 RST（ECONNREFUSED），同样立即返回——[canConnectToIdeaMcp] 的 250ms 只在数据包被丢弃时
 * 才会走满，而这在回环上基本不存在。
 *
 * 不可达的提示通过 `notifiedPort` 去重：同一端口连着不可达只提示一次；恢复过一次之后
 * 再次不可达会重新提示。由于只记录一个端口，切换到其他端口再切回时即使从未恢复也会
 * 重新提示——这是有意为之，避免用户改错端口后再也收不到反馈。
 */
internal class IdeaMcpProbe(
    private val ttlMillis: Long = 3_000L,
    private val now: () -> Long = System::currentTimeMillis,
    private val connect: (Int) -> Boolean = { canConnectToIdeaMcp(it) },
) {
    private var cachedPort: Int? = null
    private var cachedAt = 0L
    private var cachedResult = false
    private var notifiedPort: Int? = null

    @Synchronized
    fun reachable(port: Int): Boolean {
        val timestamp = now()
        if (cachedPort != port || timestamp - cachedAt >= ttlMillis) {
            cachedPort = port
            cachedAt = timestamp
            cachedResult = connect(port)
        }
        if (cachedResult) notifiedPort = null
        return cachedResult
    }

    @Synchronized
    fun shouldNotify(port: Int): Boolean {
        if (notifiedPort == port) return false
        notifiedPort = port
        return true
    }

}

/**
 * IDEA MCP 是可选增强。开启时始终按 Imux 设置注入；不可达只提示，不篡改本次启动配置。
 */
@Service(Service.Level.PROJECT)
internal class IdeaMcpReadiness(
    private val project: Project,
) {
    private val probe = IdeaMcpProbe()

    fun endpointFor(
        injectEnabled: Boolean,
        configuredPort: Int,
        projectPath: String,
    ): IdeaMcpEndpoint? {
        val decision =
            decideIdeaMcp(
                injectEnabled = injectEnabled,
                configuredPort = configuredPort,
                projectPath = projectPath,
                probe = probe::reachable,
                shouldNotify = probe::shouldNotify,
            )
        LOG.info("IDEA MCP 判定: $decision (injectEnabled=$injectEnabled, configuredPort=$configuredPort)")
        return when (decision) {
            is IdeaMcpDecision.Inject -> {
                if (decision.notifyUnavailable && !project.isDisposed) notifyUnavailable()
                decision.endpoint
            }

            IdeaMcpDecision.Disabled -> null
        }
    }

    private fun notifyUnavailable() {
        val notification =
            NotificationGroupManager
                .getInstance()
                .getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    ImuxBundle.message("notification.idea.mcp.title"),
                    ImuxBundle.message("notification.idea.mcp.content"),
                    NotificationType.INFORMATION,
                )
        notification.addAction(
            NotificationAction.createSimpleExpiring(ImuxBundle.message("notification.idea.mcp.open.settings")) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, IDEA_MCP_SETTINGS_ID)
            },
        )
        notification.notify(project)
    }

    companion object {
        fun getInstance(project: Project): IdeaMcpReadiness = project.service()
    }
}

/**
 * IDEA MCP 里一开始就直接交给模型的那几个（[com.github.izerui.imux.model.McpToolListing] 不是全部直接给的家用）：bash 做不到、
 * 引导词又让它常用的（找定义、看符号、改名、检查、编译、运行配置、读依赖源码、模块与依赖）。全部 58 个约 2 万 token、每轮都带，
 * 一半是调试；与 bash 重复的（读写搜文件、终端、git）、与 `imux_code` 重复的（`analyze_calls`、`get_file_problems`）和偶尔才用的
 * （调试、数据库、Python、自定义检查）不在其中，用到时 Claude、Codex、Pi 用工具搜索找、Freehand 在 bash 里用命令调。
 */
internal val IDEA_DIRECT_TOOLS = listOf(
    "search_symbol", "get_symbol_info", "rename_refactoring", "lint_files", "build_project",
    "get_run_configurations", "execute_run_configuration", "read_file", "get_project_modules", "get_project_dependencies",
)
