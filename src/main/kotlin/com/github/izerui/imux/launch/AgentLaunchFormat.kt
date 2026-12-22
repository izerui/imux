package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.session.PiReportEndpoint
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes
import com.github.izerui.imux.shell.quoteNativeArgument
import com.intellij.openapi.components.service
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

    /**
     * MCP 服务与随之的工具引导；调用方已保证至少有一个服务。本家不走启动参数时返回 null。
     * [toolListing] 是这次怎样把 IDEA 工具交给模型（启动准备时定下的 [IdeaToolPlan.listing]），引导词按同一个值写。
     * 要看版本的家，分组与整组两份参数由 [withIdeaMcpArguments] 分别取（各调一次），启动时当场选一份。
     */
    fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
        toolListing: McpToolListing,
    ): String?

    /** 需要完整清单才能分组时，只返回后台已验证的配置。 */
    val verifyToolGroups: ((IdeaMcpEndpoint) -> IdeaMcpEndpoint?)? get() = null

    /** 追加到系统提示的参数；[guidance] 已保证非空白。本家没有对应参数时返回 null。 */
    fun guidanceArgument(dialect: ShellDialect, guidance: String): String?

    /** 交互启动脚本（不含初始提示与 pid 前缀）。 */
    fun interactiveScript(launch: InteractiveLaunch): String

    /**
     * 启动时带的第一句话接在启动脚本后面的那一段。三家是位置参数前加 `--` 截断选项解析（理由见 [launchCommand]）；
     * PowerShell 的 npm 包装脚本会吃掉裸的 `--`，要加引号。
     */
    fun firstMessage(dialect: ShellDialect, prompt: String, cli: String): String {
        val separator = if (dialect == ShellDialect.POWERSHELL) "'--'" else "--"
        return "$separator ${quoteNativeArgument(dialect, prompt, cli)}"
    }

    /** 启动注入各项是否生效（会话信息里显示）；没有启动注入这回事的家返回 null。Claude、Codex、Pi 都没有。 */
    fun injectionStatus(tabId: String): InjectionStatus? = null

    /** 本家在 `IMUX_TAB` 之外要加的环境变量；[toolListing] 同 [mcpArgument]。 */
    fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
        toolListing: McpToolListing,
    ): Map<String, String>

    companion object {
        fun forAgent(agent: AgentType): AgentLaunchFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeLaunchFormat
                AgentType.CODEX -> CodexLaunchFormat
                AgentType.PI -> PiLaunchFormat
                AgentType.FREEHAND -> FreehandLaunchFormat
            }
    }
}

/**
 * 启动注入的结果。[loaded] 为假：没读到注入脚本写下的结果（找不到注入脚本、它还没起来，或这个会话是在 imux 更新前启动的）；
 * [failed] 是加载了、但没生效的那几项的名字（与注入脚本里的一致：prompt、plain、mcp、env）。
 */
internal data class InjectionStatus(val loaded: Boolean, val failed: List<String> = emptyList()) {
    val ok: Boolean get() = loaded && failed.isEmpty()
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

    override val verifyToolGroups: (IdeaMcpEndpoint) -> IdeaMcpEndpoint? = { endpoint ->
        service<ClaudeToolSearchService>().probe.prepared(endpoint)
    }

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String = CLI

    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
        toolListing: McpToolListing,
    ): String {
        val deferred = ideaMcp?.deferredTools.orEmpty()
        val direct = toolListing.directIdeaTools?.takeIf { deferred.isNotEmpty() }
        val config = claudeIdeaMcpConfig(ideaMcp, additionalServers, split = direct != null)
        return buildString {
            append("--mcp-config ${quoteEmbeddingDoubleQuotes(dialect, config, CLI)}")
            if (direct != null) {
                append(" --disallowedTools")
                for (name in deferred) append(" mcp__idea__$name")
                for (name in direct) append(" mcp__${IDEA_MORE_SERVER}__$name")
            }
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
        toolListing: McpToolListing,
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
        toolListing: McpToolListing,
    ): String =
        buildString {
            // `omit_tools_from = ["deferred"]`：Codex（实测 0.172）把外接 MCP 工具一律放在工具搜索后面，这一项让该服务的
            // 工具不进「先搜索」那一层、一开始就交给模型（理由见 [claudeIdeaMcpConfig]）。实测加上后模型不经搜索直接调用；
            // 不认这一项的旧版 Codex 读配置时忽略未知字段，不会报错。imux 自带的几组整组提前。
            // IDEA MCP 全部 58 个约 2 万 token，只提前常用的 [IDEA_DIRECT_TOOLS]（[AgentType.mcpToolListing]）：Codex 只能按服务
            // 设提前与否，所以同一个服务登记两份——`idea` 只开放这几个并提前，`idea_more` 开放其余的、留在工具搜索后面。
            // 不看 Codex 版本、新旧都这样分：`omit_tools_from` 0.172 起才认，更旧的忽略它（不报错），把外接工具一律放进工具搜索——
            // 这时整组只登记一份也一样全在搜索后面，分不分组没有差别；`enabled_tools` / `disabled_tools` 旧版也认（实测 0.150、0.171）。
            // 所以不必在启动时跑 `codex --version` 来挑，启动路径上少一个会卡住的外部命令。
            // [toolListing] 为整组直接给时（关了分组、测试）照原来只登记一份、整组提前。
            val deferred = tomlStringArray(listOf("deferred"))
            val direct = toolListing.directIdeaTools?.let(::tomlStringArray)
            val arguments = buildList {
                if (ideaMcp != null) {
                    add("mcp_servers.idea.url=${tomlBasicString(ideaMcp.url)}")
                    add("mcp_servers.idea.http_headers.$IDEA_MCP_PROJECT_HEADER=${tomlBasicString(ideaMcp.projectPath)}")
                    if (direct != null) add("mcp_servers.idea.enabled_tools=$direct")
                    add("mcp_servers.idea.omit_tools_from=$deferred")
                    if (direct != null) {
                        add("mcp_servers.$IDEA_MORE_SERVER.url=${tomlBasicString(ideaMcp.url)}")
                        add("mcp_servers.$IDEA_MORE_SERVER.http_headers.$IDEA_MCP_PROJECT_HEADER=${tomlBasicString(ideaMcp.projectPath)}")
                        add("mcp_servers.$IDEA_MORE_SERVER.disabled_tools=$direct")
                    }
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
        toolListing: McpToolListing,
    ): Map<String, String> = emptyMap()
}

internal object PiLaunchFormat : AgentLaunchFormat {
    private const val CLI = "pi"

    /**
     * 「IDEA 常用工具直接给、其余藏到搜索后面」从哪个版本起才分：注册服务时逐个工具设置（`toolExposure`）在它的更新记录里
     * 最早见于 1.0.1，更旧的可能不认、把整组都藏到搜索后面（常用的也找不到），所以更旧或读不到版本时照原来整组直接给。
     * imux 不查 pi 的版本：把它交给扩展（[piMcpEnvironment]），扩展在 pi 里读自己的版本再定。
     * 只有 pi 要看版本：Codex 新旧都分组（见 [CodexLaunchFormat.mcpArgument]），Claude 靠后台验证，Freehand 由注入脚本自己判断。
     */
    const val commonToolsSince: String = "1.0.1"

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String =
        cliWithSupportedOptions(dialect, CLI, listOf(listOf("--tui-mode", "regular")))

    /** pi 没有接 MCP 的启动参数，由插件扩展登记（见 [piMcpEnvironment]）。 */
    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
        toolListing: McpToolListing,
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
        toolListing: McpToolListing,
    ): Map<String, String> =
        buildMap {
            put("PI_HARDWARE_CURSOR", "1")
            // 令牌只发给 pi：它是上报接口唯一的门禁，多发一个进程就多一份泄漏面
            piReport?.let {
                put("IMUX_REPORT_URL", it.url)
                put("IMUX_TOKEN", it.token)
            }
            putAll(piMcpEnvironment(ideaMcp, ideaMcpGuidance, toolListing))
            // 会话引导由 pi-imux-session-guidance.js 读取并立即删除，不留给 bash 子进程
            sessionGuidance?.takeIf(String::isNotBlank)?.let { put(PI_SESSION_GUIDANCE_ENV, it) }
        }
}

/**
 * freehand（只支持 macOS、Linux，命令行都是 POSIX 方言）：没有接 MCP、追加提示语的启动参数，也不写它的全局配置，
 * 全部经注入脚本（随插件发布的 `freehand/sitecustomize.py`）在启动时带进去——启动脚本前面以 `变量=值` 的形式给这一条命令：
 * `PYTHONPATH` 指向注入目录（原值另存在 `IMUX_FREEHAND_ORIGINAL_PYTHONPATH`，由注入脚本补回，不让空值把当前目录塞进 sys.path），
 * `IMUX_FREEHAND_MCP` 是服务列表（JSON，通行证只写 `${变量名}`，值在终端环境里），`IMUX_FREEHAND_PROMPT` 是提示语。
 * 服务上的 `imux_direct` 是注入脚本要直接补进模型工具列表的工具：imux 自己的服务 `"*"`（全部），IDEA MCP 只列
 * [IDEA_DIRECT_TOOLS]，其余仍在 bash 里用它的 `mcp call` 命令调用（[AgentType.mcpToolListing]）。
 * 找不到注入脚本时只是不带这些，freehand 照常启动，会话信息里注入状态显示为没有生效。
 */
internal object FreehandLaunchFormat : AgentLaunchFormat {
    private const val CLI = "freehand"

    /** 子命令名：第一句话正好是它们时会被当成子命令，前面补一个空格（freehand 的 `cli.first_message` 规则）。 */
    private val SUBCOMMANDS = setOf(
        "login", "logout", "status", "models", "sessions", "trace", "skills", "mcp", "acp", "web", "stats", "doctor", "gc", "update", "check",
    )

    override fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String = CLI

    override fun mcpArgument(
        dialect: ShellDialect,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        additionalServers: List<TerminalMcpServer>,
        toolListing: McpToolListing,
    ): String {
        val servers = com.google.gson.JsonObject()
        ideaMcp?.let { idea ->
            servers.add("idea", com.google.gson.JsonObject().apply {
                addProperty("url", idea.url)
                add("headers", com.google.gson.JsonObject().apply { addProperty(IDEA_MCP_PROJECT_HEADER, idea.projectPath) })
                val direct = toolListing.directIdeaTools
                if (direct == null) addProperty(DIRECT_KEY, "*")
                else add(DIRECT_KEY, com.google.gson.JsonArray().apply { direct.forEach(::add) })
            })
        }
        additionalServers.forEach { server ->
            servers.add(server.name, com.google.gson.JsonObject().apply {
                addProperty("url", server.url)
                add("headers", com.google.gson.JsonObject().apply { addProperty("Authorization", "Bearer \${${server.tokenEnvironment}}") })
                addProperty(DIRECT_KEY, "*")
            })
        }
        // imux 给它装了 pi-lens 时一并带上（常驻），见 [freehandPiLensServer]
        freehandPiLensServer()?.let { (name, spec) -> servers.add(name, spec) }
        // 后台调用（结对审查、需求澄清）把工具引导交给这里，和 Claude 一样随服务一起带上；交互启动传 null，引导词走 [guidanceArgument]
        val guidance = ideaMcpGuidance?.takeIf(String::isNotBlank)?.let { " ${guidanceArgument(dialect, it)}" }.orEmpty()
        return "$MCP_ENV=${quoteNativeArgument(dialect, servers.toString(), CLI)}$guidance"
    }

    override fun guidanceArgument(dialect: ShellDialect, guidance: String): String =
        "$PROMPT_ENV=${quoteNativeArgument(dialect, guidance, CLI)}"

    override fun interactiveScript(launch: InteractiveLaunch): String {
        val injection = freehandInjectionPrefix(launch.dialect)
        // 其余工具服务都关着时 mcpArgument 为空，装了 pi-lens 也要单独带上
        val mcp = launch.mcpArgument ?: freehandPiLensServer()?.let { (name, spec) ->
            "$MCP_ENV=${quoteNativeArgument(launch.dialect, com.google.gson.JsonObject().apply { add(name, spec) }.toString(), CLI)}"
        }
        // 注入目录不在时服务列表与提示语也就没人读了，不带
        val head = if (injection == null) emptyList() else listOfNotNull(injection, mcp, launch.guidanceArgument)
        val resume = launch.resumeId?.let { "--resume ${quoteNativeArgument(launch.dialect, it, CLI)}" }
        return (head + listOfNotNull(launch.cli, resume)).joinToString(" ")
    }

    /** 位置参数、不加 `--`（它一见 `--` 就不认第一句话）；以 `-` 开头或正好是子命令名时前面补空格，免得被当成选项或子命令。 */
    override fun firstMessage(dialect: ShellDialect, prompt: String, cli: String): String {
        val text = if (prompt.startsWith("-") || prompt in SUBCOMMANDS) " $prompt" else prompt
        return quoteNativeArgument(dialect, text, cli)
    }

    override fun environment(
        piReport: PiReportEndpoint?,
        ideaMcp: IdeaMcpEndpoint?,
        ideaMcpGuidance: String?,
        sessionGuidance: String?,
        toolListing: McpToolListing,
    ): Map<String, String> = mapOf(FREEHAND_STATUS_DIR_ENV to freehandStatusDir().toString())

    /** 注入脚本启动时把每项是否生效写进 `<状态目录>/<标签>.json`（见 `sitecustomize.py`）。 */
    override fun injectionStatus(tabId: String): InjectionStatus = freehandInjectionStatus(freehandStatusDir().resolve("$tabId.json"))

    private const val MCP_ENV = "IMUX_FREEHAND_MCP"
    private const val PROMPT_ENV = "IMUX_FREEHAND_PROMPT"
    private const val DIRECT_KEY = "imux_direct"
}


/**
 * freehand 命令前面带上注入目录的那一段（交互启动与后台调用共用）：`PYTHONPATH` 指向注入目录，原值另存在
 * `IMUX_FREEHAND_ORIGINAL_PYTHONPATH`、由注入脚本补回（直接拼成「目录:原值」时原值为空会多出一个空条目，Python 把它当成当前目录）。
 * 找不到注入目录返回 null。
 */
internal fun freehandInjectionPrefix(dialect: ShellDialect, injectionDir: Path? = freehandInjectionDir()): String? =
    injectionDir?.let { dir ->
        "IMUX_FREEHAND_ORIGINAL_PYTHONPATH=\"\$PYTHONPATH\" PYTHONPATH=${quoteNativeArgument(dialect, dir.toString(), "freehand")}"
    }

internal const val FREEHAND_STATUS_DIR_ENV = "IMUX_FREEHAND_STATUS_DIR"

/** 读注入脚本写下的结果；文件不在或读不了就是没读到。 */
internal fun freehandInjectionStatus(file: Path): InjectionStatus {
    val written = runCatching { com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(file)).asJsonObject }.getOrNull()
        ?: return InjectionStatus(loaded = false)
    val failed = written.entrySet().filter { (_, value) -> !(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean && value.asBoolean) }.map { it.key }
    return InjectionStatus(loaded = true, failed = failed)
}

/** 注入脚本写「每项是否生效」的目录（每个标签一个 `<IMUX_TAB>.json`），在 IDE 的临时目录里，不在 freehand 的目录里。 */
internal fun freehandStatusDir(): Path =
    Path.of(com.intellij.openapi.application.PathManager.getTempPath(), "imux-freehand-status")

/** 随插件发布的注入目录（里面是 `sitecustomize.py`）；找不到返回 null。 */
internal fun freehandInjectionDir(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    return (pluginScriptIn(pluginPath, FREEHAND_INJECTION_SCRIPT) ?: pluginScriptNear(classPathEntry, FREEHAND_INJECTION_SCRIPT))?.parent
}

private const val FREEHAND_INJECTION_SCRIPT = "freehand/sitecustomize.py"
