package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiReportEndpoint
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes
import com.github.izerui.imux.shell.quoteNativeArgument
import java.nio.file.Path

/**
 * 一家 CLI 交互启动时怎么拼命令、带哪些参数与环境变量。
 *
 * 入口函数（[launchCommand]、[ideaMcpCliArgument]、[systemGuidanceArgument]、[launchEnvironment]）签名不变，
 * 只把按家的那段转到这里；新增智能体时在 [forAgent] 的穷举 `when` 里补一家。各家规则从原来的入口函数原样搬来。
 */
internal interface AgentLaunchFormat {
    /** 交互启动的 CLI 本体（含本家固定选项）；[injecting] 为真表示后面还带 MCP 或引导参数。 */
    fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String

    /** MCP 服务与随之的工具引导；调用方已保证至少有一个服务。本家不走启动参数时返回 null。 */
    fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
    ): String?

    /** 追加到系统提示的参数；[guidance] 已保证非空白。本家没有对应参数时返回 null。 */
    fun guidanceArgument(dialect: ShellDialect, guidance: String): String?

    /** 交互启动脚本（不含初始提示与 pid 前缀）。 */
    fun interactiveScript(launch: InteractiveLaunch): String

    /** 本家在 `IMUX_TAB` 之外要加的环境变量。 */
    fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
    ): Map<String, String>

    companion object {
        fun forAgent(agent: AgentType): AgentLaunchFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeLaunchFormat
                AgentType.CODEX -> CodexLaunchFormat
                AgentType.PI -> PiLaunchFormat
            }
    }
}

/** 拼交互启动脚本要用到的全部输入；MCP 与引导参数已按本家拼好。 */
internal data class InteractiveLaunch(
    val dialect: ShellDialect,
    val cli: String,
    val mcpArgument: String?,
    val guidanceArgument: String?,
    val resumeId: String?,
    val newSession: Boolean,
    val piExtensions: List<Path>,
    val claudeSettings: String?,
    val claudePluginDirs: List<Path>,
)

internal object ClaudeLaunchFormat : AgentLaunchFormat {
    private const val CLI = "claude"

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String = CLI

    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
    ): String {
        val config = claudeIdeaMcpConfig(ideaMcp, additionalServers)
        return buildString {
            append("--mcp-config ${quoteEmbeddingDoubleQuotes(dialect, config, CLI)}")
            ideaMcpGuidance?.takeIf(String::isNotBlank)?.let { append(" ${guidanceArgument(dialect, it)}") }
        }
    }

    override fun guidanceArgument(dialect: ShellDialect, guidance: String): String =
        "--append-system-prompt ${quoteEmbeddingDoubleQuotes(dialect, guidance, CLI)}"

    override fun interactiveScript(launch: InteractiveLaunch): String {
        val dialect = launch.dialect
        // --settings 只给 Claude：Codex、Pi 不支持这个参数，一个字不加。
        // 值内部含双引号（JSON），走 quoteEmbeddingDoubleQuotes 保证 Windows 不丢引号。
        val settingsArgument = launch.claudeSettings?.let { "--settings ${quoteEmbeddingDoubleQuotes(dialect, it, CLI)}" }
        // --plugin-dir 只给 Claude（会话保温 mod 等）；Codex、Pi 没有这个参数。
        val pluginDirArgument = launch.claudePluginDirs
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ") { "--plugin-dir ${quoteNativeArgument(dialect, it.toString(), CLI)}" }
        val head = listOfNotNull(launch.cli, launch.mcpArgument, launch.guidanceArgument, settingsArgument, pluginDirArgument)
        val resumeId = launch.resumeId ?: return head.joinToString(" ")
        // claude 的 --session-id 只能创建：id 已存在会直接报错退出，所以只用于新建，
        // 续聊仍走 --resume。
        val option = if (launch.newSession) "--session-id" else "--resume"
        return (head + option + quoteNativeArgument(dialect, resumeId, CLI)).joinToString(" ")
    }

    override fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
    ): Map<String, String> =
        mapOf(
            "CLAUDE_CODE_NATIVE_CURSOR" to "1",
            "CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN" to "1",
        )
}

internal object CodexLaunchFormat : AgentLaunchFormat {
    private const val CLI = "codex"

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String =
        cliWithSupportedOptions(
            dialect, CLI,
            listOfNotNull(
                listOf("--no-alt-screen"),
                // Codex 0.173 uses embedded mode for -c overrides. Select it explicitly to avoid
                // the fallback warning, but only when advertised by this installed CLI.
                listOf("--no-daemon").takeIf { injecting },
            ),
        )

    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
    ): String =
        buildString {
            // `omit_tools_from = ["deferred"]`：Codex（实测 0.172）把外接 MCP 工具一律放在工具搜索后面，这一项让该服务的
            // 工具不进「先搜索」那一层、一开始就交给模型（理由见 [claudeIdeaMcpConfig]）。实测加上后模型不经搜索直接调用；
            // 不认这一项的旧版 Codex 读配置时忽略未知字段，不会报错。IDEA MCP 与 imux 自带的几组一样整组提前。
            val deferred = tomlStringArray(listOf("deferred"))
            val arguments = buildList {
                if (ideaMcp != null) {
                    add("mcp_servers.idea.url=${tomlBasicString(ideaMcp.url)}")
                    add("mcp_servers.idea.http_headers.$IDEA_MCP_PROJECT_HEADER=${tomlBasicString(ideaMcp.projectPath)}")
                    add("mcp_servers.idea.omit_tools_from=$deferred")
                }
            }
            arguments.forEach { argument ->
                if (isNotEmpty()) append(' ')
                append("-c ${quoteEmbeddingDoubleQuotes(dialect, argument, CLI)}")
            }
            additionalServers.forEach { server ->
                val prefix = "mcp_servers.${server.name}"
                listOf(
                    "$prefix.url=${tomlBasicString(server.url)}",
                    "$prefix.bearer_token_env_var=${tomlBasicString(server.tokenEnvironment)}",
                    "$prefix.tool_timeout_sec=${server.timeoutSeconds}",
                    "$prefix.omit_tools_from=$deferred",
                ).forEach { argument ->
                    if (isNotEmpty()) append(' ')
                    append("-c ${quoteEmbeddingDoubleQuotes(dialect, argument, CLI)}")
                }
            }
            ideaMcpGuidance?.takeIf(String::isNotBlank)?.let { append(" ${guidanceArgument(dialect, it)}") }
        }

    override fun guidanceArgument(dialect: ShellDialect, guidance: String): String =
        "-c ${quoteEmbeddingDoubleQuotes(dialect, "developer_instructions=${tomlBasicString(guidance)}", CLI)}"

    override fun interactiveScript(launch: InteractiveLaunch): String {
        val head = listOfNotNull(launch.cli, launch.mcpArgument, launch.guidanceArgument)
        val resumeId = launch.resumeId ?: return head.joinToString(" ")
        return (head + "resume" + quoteNativeArgument(launch.dialect, resumeId, CLI)).joinToString(" ")
    }

    // codex 不上报：它在所有平台上都由 imux 自己观测——macOS 与 Linux 读它
    // 持有的会话文件句柄，Windows 读它自己写的运行态 sqlite
    // （见 [com.github.izerui.imux.session.CodexRuntimeIndex]）。
    // 令牌因此不发给它：那是上报接口唯一的门禁，多发一个进程就多一份泄漏面。
    override fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
    ): Map<String, String> = emptyMap()
}

internal object PiLaunchFormat : AgentLaunchFormat {
    private const val CLI = "pi"

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String =
        cliWithSupportedOptions(dialect, CLI, listOf(listOf("--tui-mode", "regular")))

    /** pi 没有接 MCP 的启动参数，由插件扩展登记（见 [piMcpEnvironment]）。 */
    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
    ): String? = null

    /** pi 没有对应参数，改由扩展在 `before_agent_start` 里加一段，见 [environment]。 */
    override fun guidanceArgument(dialect: ShellDialect, guidance: String): String? = null

    override fun interactiveScript(launch: InteractiveLaunch): String {
        val resumeId = launch.resumeId
            ?: return listOfNotNull(launch.cli, launch.mcpArgument, launch.guidanceArgument).joinToString(" ")
        // pi 的 --session-id 对已存在的 id 是打开、不存在则以该 id 创建，
        // 所以新建与续聊是同一条命令——新建时 id 由 imux 预先生成传进来。
        return buildString {
            append("${launch.cli} --session-id ${quoteNativeArgument(launch.dialect, resumeId, CLI)}")
            // 脚本缺失时调用方不把它放进列表：拼出一个加载不了的扩展会让 pi
            // 启动失败，而少一个集成扩展只会让对应能力降级。
            launch.piExtensions.forEach { append(" -e ${quoteNativeArgument(launch.dialect, it.toString(), CLI)}") }
        }
    }

    override fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
    ): Map<String, String> =
        buildMap {
            put("PI_HARDWARE_CURSOR", "1")
            // 令牌只发给 pi：它是上报接口唯一的门禁，多发一个进程就多一份泄漏面
            piReport?.let {
                put("IMUX_REPORT_URL", it.url)
                put("IMUX_TOKEN", it.token)
            }
            putAll(piMcpEnvironment(ideaMcp, ideaMcpGuidance))
            // 会话引导由 pi-imux-session-guidance.js 读取并立即删除，不留给 bash 子进程
            sessionGuidance?.takeIf(String::isNotBlank)?.let { put(PI_SESSION_GUIDANCE_ENV, it) }
        }
}
