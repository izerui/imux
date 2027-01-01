package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.session.IMUX_TAB_ENV
import com.github.izerui.imux.session.PiReportEndpoint
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.pidFileRecordCommand
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes
import com.github.izerui.imux.shell.quoteNativeArgument
import com.github.izerui.imux.shell.terminalShellCommand
import com.google.gson.JsonObject

/**
 * 启动 CLI 的命令行。
 *
 * **必须经用户的 shell 启动，不能直接 exec `claude`。** 从 Dock/Finder 启动的 IDE
 * 只有系统默认 PATH（`/usr/bin:/bin:/usr/sbin:/sbin`），而 CLI 通常装在
 * `/opt/homebrew/bin`、`~/.local/bin` 这类地方，直接 exec 一律找不到——
 * 表现就是点开会话后标签页一片空白。
 * （从终端 `runIde` 起的沙箱继承了终端的 PATH，所以在沙箱里一切正常，
 * 只有装到正式 IDE 上才暴露。这个差异坑过一次。）
 *
 * POSIX shell 的两个参数缺一不可：
 * - `-l` 读 profile，拿到用户配好的 PATH
 * - `-i` 读 rc，`claude` 这类 **alias** 才存在（实测本机的 claude 就是个 alias，
 *   还带着 `--dangerously-skip-permissions` 参数，丢了它行为就变了）
 *
 * PowerShell 反而要 `-NoProfile`，详见 [shellArgs] 的 KDoc。
 *
 * 不用 `exec` 替换进程：多一层 shell 无妨，而 `-c` 执行完即退出，
 * CLI 一结束 shell 也跟着结束，「进程终止即关标签页」的行为不受影响。
 *
 * [pidFile] 只在 Windows 上有值（由调用点按平台决定），用来让 shell 自报 pid；
 * POSIX 方言下 [pidFileRecordCommand] 恒为 null，macOS 与 Linux 的命令行一个字不加。
 *
 * [newSession] 为 true 时 [resumeId] 是新建前预分配的 id（见 [preassignedSessionId]），
 * 而不是要续聊的旧会话：claude 据此改用 `--session-id` 创建，pi 两种情形同一条命令。
 *
 * [sessionGuidance] 是会话工作方式引导（「修问题先找根因」与「最终回复说人话」，见 configuredSessionGuidance），与 IDEA MCP 无关：claude、codex 与
 * [ideaMcpGuidance] 合并成同一段系统提示（两者各自只认一个值）；pi 走环境变量与独立扩展，
 * 见 [launchEnvironment]，命令行里一个字不加。
 */
internal fun launchCommand(
    shell: String,
    agentType: AgentType,
    /** 这次怎样把 IDEA 工具交给模型（[IdeaToolPlan.listing]），调用方每次启动只定一次、与引导词用同一个值；故意不给默认值。 */
    toolListing: com.github.izerui.imux.model.McpToolListing,
    resumeId: String?,
    piExtensions: List<java.nio.file.Path> = emptyList(),
    ideaMcp: IdeaMcpEndpoint? = null,
    ideaMcpGuidance: String? = null,
    initialPrompt: String? = null,
    pidFile: String? = null,
    additionalMcpServers: List<TerminalMcpServer> = emptyList(),
    claudeSettings: String? = null,
    newSession: Boolean = false,
    sessionGuidance: String? = null,
    claudePluginDirs: List<java.nio.file.Path> = emptyList(),
    codexTab: CodexTabClient? = null,
): List<String> {
    val dialect = dialectOf(shell)
    // 这些参数内部都带双引号（JSON / TOML 的值），因此必须走
    // quoteEmbeddingDoubleQuotes 而不是 quote——理由见它的 KDoc，
    // 用 quote 会让 Windows 上每个 Claude/Codex 标签静默起不来。
    //
    // 两种 agent 都要带 IDEA_MCP_PROJECT_HEADER：不带它，多项目窗口下任何没写
    // projectPath 实参的工具调用都会被服务端拒绝，模型只能反过来问用户选哪个项目。
    // MCP 引导只在真的注入了 MCP 时才有意义；会话引导与 MCP 无关，单独也要注入。
    val mcpGuidance = ideaMcpGuidance.takeIf { ideaMcp != null || additionalMcpServers.isNotEmpty() }
    // 会话引导放最前：MCP 引导以「## 」小节结尾（最后一节是进度），接在后面的一行会被读成那一节的内容。
    val guidance = joinGuidance(sessionGuidance, mcpGuidance)
    val guidanceArgument = systemGuidanceArgument(dialect, agentType, guidance)
    val format = AgentLaunchFormat.forAgent(agentType)
    val script = if (codexTab != null) {
        require(agentType.usesTabAppServer)
        codexTab.configure(ideaMcp, toolListing, additionalMcpServers, guidance)
        val remote = "codex --remote ws://127.0.0.1:${codexTab.port} --remote-auth-token-env ${CodexTabClient.TOKEN_ENV}" +
            if (codexTab.tools.useFullscreen) "" else " --no-alt-screen"
        format.interactiveScript(InteractiveLaunch(dialect, remote, null, null, resumeId, newSession, emptyList(), null, emptyList()))
    } else withIdeaMcpArguments(dialect, agentType, toolListing, ideaMcp, null, additionalMcpServers) { argument ->
        val cli = format.interactiveCli(dialect, injecting = argument != null || guidanceArgument != null)
        format.interactiveScript(
            InteractiveLaunch(
                dialect, cli, argument, guidanceArgument, resumeId, newSession, piExtensions, claudeSettings, claudePluginDirs,
            ),
        )
    }
    // 初始 prompt 是**位置参数**，前面必须有 `--` 把选项解析截断。
    //
    // 不加就踩 claude 的 `--mcp-config`：它是 variadic（可接多个配置），会把紧随其后的
    // prompt 当成第二个配置**文件路径**吞掉，启动直接失败：
    //   Error: Invalid MCP configuration: MCP config file not found: /path/说 hi
    // 而 MCP 注入默认开启、新建时 claude 又没有别的 flag 垫在中间，于是「交接到…」
    // 开出来的每个 Claude 标签都起不来。实测复现并确认 `--` 修好了它。
    //
    // 三种 CLI 统一加：claude 与 codex 都实测接受 `--`，而「位置参数前截断选项解析」
    // 本来就是对的写法——只给 claude 加，等于赌另外两个永远不引入 variadic 选项。
    val command =
        initialPrompt
            ?.takeIf { it.isNotBlank() }
            // 各家怎么接第一句话见 [AgentLaunchFormat.firstMessage]（三家加 `--`，PowerShell 加引号）
            ?.let { "$script ${format.firstMessage(dialect, it, agentType.cli)}" }
            ?: script
    // pid 自报只在 Windows 分支生成：POSIX 方言下 pidFileRecordCommand 恒为 null，
    // macOS 与 Linux 的启动命令因此一个字都不加。
    //
    // **分隔符必须是 `;` 而不是 `&&`。** 写 pid 文件失败（目录没建起来、磁盘满、
    // 杀毒软件挡住）只该让这个标签认不出漂移，绝不能连带让整个会话起不来——
    // `&&` 会在第一条失败时短路掉 CLI，把一个软失败升级成硬失败。
    val prefixed =
        pidFile
            ?.let { pidFileRecordCommand(dialect, it) }
            ?.let { "$it; $command" }
            ?: command
    // 经 terminalShellCommand 拼：PowerShell 下 IDE 终端会在脚本后追加 -NoExit 等参数，
    // 不屏蔽就被接到 CLI 命令末尾（Claude 报 unknown option '-NoExit'），见其 KDoc。
    return terminalShellCommand(shell, prefixed)
}


internal fun cliWithSupportedOptions(dialect: ShellDialect, cli: String, options: List<List<String>>): String {
    val help = cliHelpCommand(dialect, cli)
    return when (dialect) {
        ShellDialect.POSIX -> {
            val checks = options.joinToString(" ") { arguments ->
                val pattern = "^[[:space:]]*${arguments.first()}([[:space:]]|$)"
                "if printf '%s\\n' \"\$imuxCliHelp\" | grep -E ${quote(dialect, pattern)} >/dev/null; then " +
                    "printf '%s\\n' ${arguments.joinToString(" ") { quote(dialect, it) }}; fi;"
            }
            "$cli \$( imuxCliHelp=\$( $help ); $checks )"
        }
        ShellDialect.POWERSHELL -> {
            val checks = options.joinToString(" ") { arguments ->
                "if (\$imuxCliHelp -match '^\\s*${arguments.first()}(\\s|$)') { " +
                    "\$imuxDisplayArgs += @(${arguments.joinToString(", ") { quote(dialect, it) }}) };"
            }
            "\$imuxCliHelp = @($help); \$imuxDisplayArgs = @(); $checks $cli @imuxDisplayArgs"
        }
    }
}

internal fun cliHelpCommand(dialect: ShellDialect, cli: String, script: java.nio.file.Path? = capabilityScript(dialect)): String {
    val path = script?.let { quote(dialect, it.toString()) }
    return when (dialect) {
        ShellDialect.POSIX -> if (path == null) "$cli --help 2>/dev/null" else
            "( /bin/sh $path \"\$(command -v $cli)\" || $cli --help ) 2>/dev/null"
        ShellDialect.POWERSHELL -> if (path == null) "$cli --help 2>\$null" else "& $path '$cli' 2>\$null"
    }
}

internal fun ideaMcpCliArgument(
    dialect: ShellDialect,
    agentType: AgentType,
    toolListing: com.github.izerui.imux.model.McpToolListing,
    ideaMcp: IdeaMcpEndpoint?,
    ideaMcpGuidance: String?,
    additionalServers: List<TerminalMcpServer> = emptyList(),
): String? {
    if (ideaMcp == null && additionalServers.isEmpty()) return null
    return AgentLaunchFormat.forAgent(agentType)
        .mcpArgument(dialect, ideaMcp, ideaMcpGuidance, additionalServers, toolListing)
}

/**
 * 把 IDEA 工具的启动参数放进命令。要分组（常用的直接给、其余搜索）时，分组用不用得上由实际启动的 shell 当场核对，
 * 两份参数（分组的、整组直接给的）都写进脚本，当场选一份（[chooseIdeaArguments]）：
 * - Claude：`claude` 解析到的还是后台验证过分组的那个程序（[ClaudeExecutable.groupingTest]），防止验证完成前把旧安装的排除名单交给新程序；
 * 其余照 [listing] 原样给：Codex 新旧都分组、不查版本（理由见 [CodexLaunchFormat.mcpArgument]）；
 * Pi 由扩展在 CLI 里读自己的版本、Freehand 由注入脚本判断，命令行里没有 IDEA 工具参数。
 */
internal fun withIdeaMcpArguments(
    dialect: ShellDialect,
    agentType: AgentType,
    listing: McpToolListing,
    endpoint: IdeaMcpEndpoint?,
    guidance: String?,
    additional: List<TerminalMcpServer>,
    command: (String?) -> String,
): String {
    val test = endpoint?.verifiedExecutable?.groupingTest(dialect)
        ?.takeIf { listing == McpToolListing.COMMON_THEN_SEARCH }
        ?: return command(ideaMcpCliArgument(dialect, agentType, listing, endpoint, guidance, additional))
    val grouped = ideaMcpCliArgument(dialect, agentType, listing, endpoint, null, additional)
        ?: return command(null)
    val full = ideaMcpCliArgument(dialect, agentType, McpToolListing.EVERY_TOOL, endpoint, null, additional)
        ?: return command(null)
    val prompt = systemGuidanceArgument(dialect, agentType, guidance)
    return chooseIdeaArguments(dialect, test, grouped, full) { arguments ->
        command(listOfNotNull(arguments, prompt).joinToString(" "))
    }
}

/**
 * shell 里的一个判断：[posix] 是能放进 `if …; then` 的命令，[powershell] 是能放进 `if (…)` 的表达式。
 * [posixOtherwise] / [powershellOtherwise] 是判断不成立时先做的事（空串或以分号结尾的语句）。
 */
internal data class ShellTest(
    val posix: String,
    val powershell: String,
    val posixOtherwise: String = "",
    val powershellOtherwise: String = "",
)

/**
 * 在实际启动的 shell 里二选一：[test] 成立用 [grouped]，否则用 [full]。选中的参数收好再交给 [invoke]：
 * POSIX 用 `set --` 放进位置参数、给 `"$@"`；PowerShell 收进 `$imuxMcpArgs`、给 `@imuxMcpArgs`。
 */
internal fun chooseIdeaArguments(
    dialect: ShellDialect,
    test: ShellTest,
    grouped: String,
    full: String,
    invoke: (String) -> String,
): String = when (dialect) {
    ShellDialect.POSIX ->
        "if ${test.posix}; then set -- $grouped; else ${test.posixOtherwise}set -- $full; fi; ${invoke("\"\$@\"")}"
    ShellDialect.POWERSHELL ->
        "\$imuxMcpArgs = if (${test.powershell}) { & { \$args } $grouped } " +
            "else { ${test.powershellOtherwise}& { \$args } $full }; ${invoke("@imuxMcpArgs")}"
}

/**
 * 把一段引导词加进系统提示的命令行参数；空白或 pi 返回 null。
 *
 * claude 用 `--append-system-prompt`（追加，不替换默认系统提示）；codex 用
 * `-c developer_instructions=...`（会话级，AGENTS.md 不受影响）。pi 没有对应参数，
 * 改由扩展在 `before_agent_start` 里加一段，见 [launchEnvironment]。
 * 值内含双引号（TOML）或任意文本，一律走 [quoteEmbeddingDoubleQuotes]。
 */
internal fun systemGuidanceArgument(
    dialect: ShellDialect,
    agentType: AgentType,
    guidance: String?,
): String? {
    val text = guidance?.takeIf(String::isNotBlank) ?: return null
    return AgentLaunchFormat.forAgent(agentType).guidanceArgument(dialect, text)
}

/** 多段引导词按空行拼成一段；全空返回 null。claude、codex 都只接收一个值，分开传后一个会盖掉前一个。 */
internal fun joinGuidance(vararg parts: String?): String? =
    parts.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        .takeIf { it.isNotEmpty() }
        ?.joinToString("\n\n")

/**
 * 生成 `--settings` 需要的 hook 配置 JSON。
 *
 * 四种事件（`PermissionRequest`、`PostToolUse`、`PostToolUseFailure`、`SubagentStop`）都指向同一个
 * [url]，通过 `Authorization: Bearer $<tokenEnvironment>` 鉴权。`$<tokenEnvironment>`
 * 是 Claude Code 自行展开的占位符，必须**原样**出现在 JSON 里——POSIX 单引号和
 * PowerShell 的 `[char]34` 拼接都不会展开它。
 *
 * 用 Gson 生成 JSON，避免手拼时 Windows 反斜杠或控制字符破坏格式。
 */
internal fun claudeHookSettings(url: String, tokenEnvironment: String): String {
    fun hookEntry(timeout: Int): JsonObject = JsonObject().apply {
        addProperty("type", "http")
        addProperty("url", url)
        add("headers", JsonObject().apply { addProperty("Authorization", "Bearer \$$tokenEnvironment") })
        add("allowedEnvVars", com.google.gson.JsonArray().apply { add(tokenEnvironment) })
        addProperty("timeout", timeout)
    }
    fun eventRule(timeout: Int) = com.google.gson.JsonArray().apply {
        add(JsonObject().apply {
            addProperty("matcher", "*")
            add("hooks", com.google.gson.JsonArray().apply { add(hookEntry(timeout)) })
        })
    }
    return JsonObject().apply {
        add("hooks", JsonObject().apply {
            add("PermissionRequest", eventRule(86400))
            add("PostToolUse", eventRule(5))
            add("PostToolUseFailure", eventRule(5))
            add("SubagentStop", eventRule(5))
        })
    }.toString()
}

/**
 * 用 Gson 生成配置，避免 Windows 反斜杠、引号和控制字符破坏 JSON。
 *
 * `idea` 和 imux 自带服务直接加载。分组时 `idea_more` 复用同一地址和工程头，
 * 由 Claude 的 --disallowedTools 分别去掉另一组工具，调用仍由 CLI 直连。
 */
internal fun claudeIdeaMcpConfig(
    endpoint: IdeaMcpEndpoint?,
    additionalServers: List<TerminalMcpServer> = emptyList(),
    split: Boolean = false,
): String {
    val server = endpoint?.let {
        JsonObject().apply {
            addProperty("type", "http")
            addProperty("url", endpoint.url)
            add(
                "headers",
                JsonObject().apply {
                    addProperty(IDEA_MCP_PROJECT_HEADER, endpoint.projectPath)
                },
            )
            addProperty("alwaysLoad", true)
        } }
    return JsonObject()
        .apply {
            add(
                "mcpServers",
                JsonObject().apply {
                    if (server != null) {
                        add("idea", server)
                        if (split) add(IDEA_MORE_SERVER, server.deepCopy().apply { addProperty("alwaysLoad", false) })
                    }
                    additionalServers.forEach { additional ->
                        add(additional.name, JsonObject().apply {
                            addProperty("type", "http")
                            addProperty("url", additional.url)
                            addProperty("timeout", additional.timeoutSeconds * 1000)
                            addProperty("alwaysLoad", true)
                            add("headers", JsonObject().apply { addProperty("Authorization", "Bearer \${${additional.tokenEnvironment}}") })
                        })
                    }
                },
            )
        }.toString()
}

/** TOML basic string；Codex 的 `-c key=value` 会按 TOML 解析 value。 */
internal fun tomlBasicString(value: String): String =
    buildString(value.length + 2) {
        append('"')
        value.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\u000C' -> append("\\f")
                '\r' -> append("\\r")
                else ->
                    if (char.code < 0x20 || char.code == 0x7F) {
                        append("\\u")
                        append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        append(char)
                    }
            }
        }
        append('"')
    }

/**
 * 传给 CLI 进程的终端环境。
 *
 * [IMUX_TAB_ENV] 每种 agent 都要带：它是把一个 CLI 进程认回对应终端的唯一依据。
 * 会话 id 不是终端的固有属性——用户敲 `/clear` 或 `/new`，CLI 换一个会话 id 而进程
 * 不变，插件得靠这个标记发现这件事。用我们自己发的 tabId 而不用 pid，是因为命令是
 * `shell -l -i -c "cli"`，CLI 是 shell 的子进程，而 shell 是否 exec 掉自己
 * 因 shell 与平台而异。详见 [com.github.izerui.imux.session.LiveSessionProbe]。
 *
 * `CLAUDE_CODE_NATIVE_CURSOR` 只给 claude：它默认隐藏真实终端光标并自行绘制一个反色
 * 光标，而 IDEA 262 reworked terminal 的 cursor tracker 在光标隐藏期间不会发布位置
 * 变化，导致 output model 的 cursorOffset 停在 Claude 启动时的 grid home，
 * IME 候选窗也跟着定位到旧输出处。native cursor 模式保留完整 TUI，但会持续维护
 * 可被终端追踪的真实光标。Codex 本来就显式维护真实光标，不需要这个变量。
 *
 * pi 注入 `PI_HARDWARE_CURSOR=1`，让 IDEA 262 能用可见 terminal cursor 定位 macOS
 * 输入法候选窗。pi 同时画出的反色假光标由 imux 自带扩展通过官方 editor factory
 * 去掉（见 `pi-imux-reporter.js`）：保留 CURSOR_MARKER 与硬件光标，只去掉紧随 marker
 * 的反色渲染。这样候选窗能跟随，中文双宽字符间移动时也只有一套可见光标。
 */
internal fun launchEnvironment(
    agentType: AgentType,
    tabId: String,
    /** 同 [launchCommand] 的 toolListing，两处必须是同一个值。 */
    toolListing: com.github.izerui.imux.model.McpToolListing,
    piReport: PiReportEndpoint? = null,
    ideaMcp: IdeaMcpEndpoint? = null,
    ideaMcpGuidance: String? = null,
    sessionGuidance: String? = null,
): Map<String, String> =
    buildMap {
        put(IMUX_TAB_ENV, tabId)
        putAll(
            AgentLaunchFormat.forAgent(agentType)
                .environment(piReport, ideaMcp, ideaMcpGuidance, sessionGuidance, toolListing),
        )
    }

internal const val PI_SESSION_GUIDANCE_ENV = "IMUX_SESSION_GUIDANCE"

/**
 * 引导词同时交给 pi 的两个扩展：`pi-imux-idea-mcp.js`（开着 IDEA MCP 时加载）读 `IMUX_IDEA_MCP_GUIDANCE`，
 * `pi-imux-mcp.js`（挂插件内置 MCP 时加载）读这个变量。两者写进系统提示的同一段（`imux_idea_mcp`），
 * 后写的覆盖先写的、不会重复；任何一个扩展缺失或提前退出，另一个都能补上。
 */
internal const val PI_PLUGIN_GUIDANCE_ENV = "IMUX_MCP_GUIDANCE"

internal fun ideaMcpEnvironment(
    agentType: AgentType,
    toolListing: com.github.izerui.imux.model.McpToolListing,
    ideaMcp: IdeaMcpEndpoint?,
    ideaMcpGuidance: String?,
): Map<String, String> {
    if (!agentType.mcpViaExtension) return emptyMap()
    return piMcpEnvironment(ideaMcp, ideaMcpGuidance, toolListing)
}

/**
 * 交给 pi 扩展的 IDEA MCP 地址与引导词（扩展读这些变量登记服务、写系统提示）。
 * 要分组时给直接给的名单和认分组设置的最低版本（[PiLaunchFormat.commonToolsSince]）：扩展在 pi 里读它自己的版本，
 * 够新才分组，旧的或读不到照原来整组直接给（pi-imux-idea-mcp.js）。imux 启动前不查 pi 的版本。
 */
internal fun piMcpEnvironment(
    ideaMcp: IdeaMcpEndpoint?,
    ideaMcpGuidance: String?,
    toolListing: com.github.izerui.imux.model.McpToolListing,
): Map<String, String> {
    val guidance = ideaMcpGuidance?.takeIf(String::isNotBlank)
    return buildMap {
        guidance?.let { put(PI_PLUGIN_GUIDANCE_ENV, it) }
        if (ideaMcp != null) {
            put("IMUX_IDEA_MCP_URL", ideaMcp.url)
            put("IMUX_IDEA_MCP_PROJECT", ideaMcp.projectPath)
            // 一开始就直接给模型的几个，其余放在 pi 的工具搜索后面（见 pi-imux-idea-mcp.js、[IDEA_DIRECT_TOOLS]）
            toolListing.directIdeaTools?.let { direct ->
                put("IMUX_IDEA_MCP_DIRECT_TOOLS", com.google.gson.JsonArray().apply { direct.forEach(::add) }.toString())
                put("IMUX_IDEA_MCP_DIRECT_SINCE", PiLaunchFormat.commonToolsSince)
            }
            guidance?.let { put("IMUX_IDEA_MCP_GUIDANCE", it) }
        }
    }
}

/**
 * 新建会话时预先定下的会话 id，没有则返回 null。
 *
 * pi 的 `--session-id` 接受任意 id，claude 的 `--session-id` 接受任意 UUID（会话文件即以它命名），
 * 于是标签页与会话从启动那一刻起就是确定的，不必等 CLI 落盘后再靠时间窗去猜是哪一个
 * （见 [com.github.izerui.imux.session.SessionListModel.registerPending]）。
 * 时间窗猜测在同时新建两个会话、却先在后开的那个里发言时会把两边绑反，且绑反后无从纠正。
 *
 * codex 没有对应能力，id 只能由 CLI 自己生成、插件事后认领。能力有无看 [AgentType.acceptsSessionIdAtLaunch]。
 */
internal fun preassignedSessionId(
    agentType: AgentType,
    newId: () -> String = {
        java.util.UUID
            .randomUUID()
            .toString()
    },
): String? = if (agentType.acceptsSessionIdAtLaunch) newId() else null
