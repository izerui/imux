package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.IMUX_TAB_ENV
import com.github.izerui.imux.session.PiReportEndpoint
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
 * [replyGuidance] 是「最终回复说人话」引导词，与 IDEA MCP 无关：claude、codex 与
 * [ideaMcpGuidance] 合并成同一段系统提示（两者各自只认一个值）；pi 走环境变量与独立扩展，
 * 见 [launchEnvironment]，命令行里一个字不加。
 */
internal fun launchCommand(
    shell: String,
    agentType: AgentType,
    resumeId: String?,
    piExtensions: List<java.nio.file.Path> = emptyList(),
    ideaMcp: IdeaMcpEndpoint? = null,
    ideaMcpGuidance: String? = null,
    initialPrompt: String? = null,
    pidFile: String? = null,
    additionalMcpServers: List<TerminalMcpServer> = emptyList(),
    claudeSettings: String? = null,
    newSession: Boolean = false,
    replyGuidance: String? = null,
): List<String> {
    val dialect = dialectOf(shell)
    // 这些参数内部都带双引号（JSON / TOML 的值），因此必须走
    // quoteEmbeddingDoubleQuotes 而不是 quote——理由见它的 KDoc，
    // 用 quote 会让 Windows 上每个 Claude/Codex 标签静默起不来。
    //
    // 两种 agent 都要带 IDEA_MCP_PROJECT_HEADER：不带它，多项目窗口下任何没写
    // projectPath 实参的工具调用都会被服务端拒绝，模型只能反过来问用户选哪个项目。
    val ideaMcpArgument = ideaMcpCliArgument(dialect, agentType, ideaMcp, null, additionalMcpServers)
    // MCP 引导只在真的注入了 MCP 时才有意义；回复风格与 MCP 无关，单独也要注入。
    val mcpGuidance = ideaMcpGuidance.takeIf { ideaMcp != null || additionalMcpServers.isNotEmpty() }
    val guidanceArgument = systemGuidanceArgument(dialect, agentType, joinGuidance(mcpGuidance, replyGuidance))
    val cli = when (agentType) {
        AgentType.CLAUDE -> agentType.cli
        AgentType.CODEX -> cliWithSupportedOptions(
            dialect, agentType.cli,
            listOfNotNull(
                listOf("--no-alt-screen"),
                // Codex 0.173 uses embedded mode for -c overrides. Select it explicitly to avoid
                // the fallback warning, but only when advertised by this installed CLI.
                listOf("--no-daemon").takeIf { ideaMcpArgument != null || guidanceArgument != null },
            ),
        )
        AgentType.PI -> cliWithSupportedOptions(dialect, agentType.cli, listOf(listOf("--tui-mode", "regular")))
    }
    // --settings 只给 Claude：Codex、Pi 不支持这个参数，一个字不加。
    // 值内部含双引号（JSON），走 quoteEmbeddingDoubleQuotes 保证 Windows 不丢引号。
    val settingsArgument = claudeSettings
        ?.takeIf { agentType == AgentType.CLAUDE }
        ?.let { "--settings ${quoteEmbeddingDoubleQuotes(dialect, it, agentType.cli)}" }
    val script =
        when {
            resumeId == null -> {
                listOfNotNull(cli, ideaMcpArgument, guidanceArgument, settingsArgument).joinToString(" ")
            }

            // pi 的 --session-id 对已存在的 id 是打开、不存在则以该 id 创建，
            // 所以新建与续聊是同一条命令——新建时 id 由 imux 预先生成传进来。
            agentType == AgentType.PI -> {
                buildString {
                    append("$cli --session-id ${quoteCliValue(dialect, resumeId, agentType.cli)}")
                    // 脚本缺失时调用方不把它放进列表：拼出一个加载不了的扩展会让 pi
                    // 启动失败，而少一个集成扩展只会让对应能力降级。
                    piExtensions.forEach { append(" -e ${quoteCliValue(dialect, it.toString(), agentType.cli)}") }
                }
            }

            // claude 的 --session-id 只能创建：id 已存在会直接报错退出，所以只用于新建，
            // 续聊仍走 --resume。
            agentType == AgentType.CLAUDE && newSession -> {
                listOfNotNull(cli, ideaMcpArgument, guidanceArgument, settingsArgument, "--session-id", quoteCliValue(dialect, resumeId, agentType.cli)).joinToString(" ")
            }

            agentType == AgentType.CODEX -> {
                listOfNotNull(cli, ideaMcpArgument, guidanceArgument, "resume", quoteCliValue(dialect, resumeId, agentType.cli)).joinToString(" ")
            }

            else -> {
                listOfNotNull(cli, ideaMcpArgument, guidanceArgument, settingsArgument, "--resume", quoteCliValue(dialect, resumeId, agentType.cli)).joinToString(" ")
            }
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
            ?.let {
                // PowerShell consumes bare -- for npm's .ps1 shims; a quoted token reaches the CLI.
                val separator = if (dialect == ShellDialect.POWERSHELL) "'--'" else "--"
                "$script $separator ${quoteCliValue(dialect, it, agentType.cli)}"
            }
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

private fun quoteCliValue(dialect: ShellDialect, value: String, cli: String): String =
    if (dialect == ShellDialect.POWERSHELL && ('"' in value || value.isEmpty())) {
        quoteEmbeddingDoubleQuotes(dialect, value, cli)
    } else {
        quote(dialect, value)
    }

private fun cliWithSupportedOptions(dialect: ShellDialect, cli: String, options: List<List<String>>): String {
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
    ideaMcp: IdeaMcpEndpoint?,
    ideaMcpGuidance: String?,
    additionalServers: List<TerminalMcpServer> = emptyList(),
): String? {
    if (ideaMcp == null && additionalServers.isEmpty()) return null
    return run {
        val endpoint = ideaMcp
        when (agentType) {
            AgentType.CLAUDE -> {
                val config = claudeIdeaMcpConfig(endpoint, additionalServers)
                buildString {
                    append("--mcp-config ${quoteEmbeddingDoubleQuotes(dialect, config, agentType.cli)}")
                    systemGuidanceArgument(dialect, agentType, ideaMcpGuidance)?.let { append(" $it") }
                }
            }

            AgentType.CODEX -> {
                buildString {
                    // `omit_tools_from = ["deferred"]`：Codex（实测 0.172）把外接 MCP 工具一律放在工具搜索后面，这一项让该服务的
                    // 工具不进「先搜索」那一层、一开始就交给模型（理由见 [claudeIdeaMcpConfig]）。实测加上后模型不经搜索直接调用；
                    // 不认这一项的旧版 Codex 读配置时忽略未知字段，不会报错。IDEA MCP 与 imux 自带的几组一样整组提前。
                    val deferred = tomlStringArray(listOf("deferred"))
                    val arguments = buildList {
                        if (endpoint != null) {
                            add("mcp_servers.idea.url=${tomlBasicString(endpoint.url)}")
                            add("mcp_servers.idea.http_headers.$IDEA_MCP_PROJECT_HEADER=${tomlBasicString(endpoint.projectPath)}")
                            add("mcp_servers.idea.omit_tools_from=$deferred")
                        }
                    }
                    arguments.forEach { argument ->
                        if (isNotEmpty()) append(' ')
                        append("-c ${quoteEmbeddingDoubleQuotes(dialect, argument, agentType.cli)}")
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
                            append("-c ${quoteEmbeddingDoubleQuotes(dialect, argument, agentType.cli)}")
                        }
                    }
                    systemGuidanceArgument(dialect, agentType, ideaMcpGuidance)?.let { append(" $it") }
                }
            }

            AgentType.PI -> null
        }
    }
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
    return when (agentType) {
        AgentType.CLAUDE -> "--append-system-prompt ${quoteEmbeddingDoubleQuotes(dialect, text, agentType.cli)}"
        AgentType.CODEX -> "-c ${quoteEmbeddingDoubleQuotes(dialect, "developer_instructions=${tomlBasicString(text)}", agentType.cli)}"
        AgentType.PI -> null
    }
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
 * 所有服务（IDEA MCP 的 `idea`，以及 imux 自带的 `imux_code`、`imux_session`、`imux_mobile`）都写
 * `alwaysLoad: true`（Codex 对应的是 `omit_tools_from`，见 [ideaMcpCliArgument]；Pi 是注册时的 `exposure: "direct"`）：
 * Claude Code 默认把外接工具藏在工具搜索后面，模型得先搜到才能用。会话记录里，进度上报每次都要先搜一次、常被
 * 跳过，用户就看不到进度；查代码、查错、编译工具藏起来时，模型直接用文字搜索、不做检查。
 * 用户定的：IDEA MCP 也整组提前（Claude 不能只提前其中一部分），代价是五十多个工具的说明每轮多带约一万五千 token。
 * 副作用是 Claude 启动时会等这些服务连上（有上限）；它们都在本机 IDE 里，几乎不耽误。
 */
internal fun claudeIdeaMcpConfig(endpoint: IdeaMcpEndpoint?, additionalServers: List<TerminalMcpServer> = emptyList()): String {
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
                    if (server != null) add("idea", server)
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
    piReport: PiReportEndpoint? = null,
    ideaMcp: IdeaMcpEndpoint? = null,
    ideaMcpGuidance: String? = null,
    replyGuidance: String? = null,
): Map<String, String> =
    buildMap {
        put(IMUX_TAB_ENV, tabId)
        when (agentType) {
            AgentType.CLAUDE -> {
                put("CLAUDE_CODE_NATIVE_CURSOR", "1")
                put("CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN", "1")
            }

            AgentType.PI -> {
                put("PI_HARDWARE_CURSOR", "1")
                // 令牌只发给 pi：它是上报接口唯一的门禁，多发一个进程就多一份泄漏面
                piReport?.let {
                    put("IMUX_REPORT_URL", it.url)
                    put("IMUX_TOKEN", it.token)
                }
                putAll(ideaMcpEnvironment(agentType, ideaMcp, ideaMcpGuidance))
                // 回复风格由 pi-imux-reply-style.js 读取并立即删除，不留给 bash 子进程
                replyGuidance?.takeIf(String::isNotBlank)?.let { put(PI_REPLY_STYLE_ENV, it) }
            }

            AgentType.CODEX -> {
                // codex 不上报：它在所有平台上都由 imux 自己观测——macOS 与 Linux 读它
                // 持有的会话文件句柄，Windows 读它自己写的运行态 sqlite
                // （见 [com.github.izerui.imux.session.CodexRuntimeIndex]）。
                // 令牌因此不发给它：那是上报接口唯一的门禁，多发一个进程就多一份泄漏面。
                Unit
            }
        }
    }

internal const val PI_REPLY_STYLE_ENV = "IMUX_REPLY_STYLE"

/**
 * 引导词同时交给 pi 的两个扩展：`pi-imux-idea-mcp.js`（开着 IDEA MCP 时加载）读 `IMUX_IDEA_MCP_GUIDANCE`，
 * `pi-imux-mcp.js`（挂插件内置 MCP 时加载）读这个变量。两者写进系统提示的同一段（`imux_idea_mcp`），
 * 后写的覆盖先写的、不会重复；任何一个扩展缺失或提前退出，另一个都能补上。
 */
internal const val PI_PLUGIN_GUIDANCE_ENV = "IMUX_MCP_GUIDANCE"

internal fun ideaMcpEnvironment(
    agentType: AgentType,
    ideaMcp: IdeaMcpEndpoint?,
    ideaMcpGuidance: String?,
): Map<String, String> {
    if (agentType != AgentType.PI) return emptyMap()
    val guidance = ideaMcpGuidance?.takeIf(String::isNotBlank)
    return buildMap {
        guidance?.let { put(PI_PLUGIN_GUIDANCE_ENV, it) }
        if (ideaMcp != null) {
            put("IMUX_IDEA_MCP_URL", ideaMcp.url)
            put("IMUX_IDEA_MCP_PROJECT", ideaMcp.projectPath)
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
 * codex 没有对应能力，id 只能由 CLI 自己生成、插件事后认领。
 */
internal fun preassignedSessionId(
    agentType: AgentType,
    newId: () -> String = {
        java.util.UUID
            .randomUUID()
            .toString()
    },
): String? = if (agentType == AgentType.PI || agentType == AgentType.CLAUDE) newId() else null

/**
 * 交给终端或 `ProcessBuilder` 的 shell 可执行文件。
 *
 * **非 Windows 分支与改动前逐字节相同**，且刻意**不看** [configuredShell]：
 * macOS 上取 `SHELL` 是正在工作的行为，换数据源就是改用户机器上正在跑的东西。
 *
 * Windows 上 `SHELL` 通常没有值，从前退回 `/bin/zsh`，四个调用点一律
 * `Cannot run program /bin/zsh`。改取 [configuredShell]——用户在 Terminal 设置里
 * 配的那个 shell，也就是他自己终端里跑的东西。
 *
 * [configuredShell] 可能是一条完整命令行（`"C:\...\bash.exe" --login -i`），
 * 因为 JetBrains Terminal 设置允许用户在同一个字段里填路径加参数。
 * [shellExecutableOf] 负责取出第一个 token（可执行文件路径），
 * 用户填的参数（`--login -i` 之类）被丢弃——我们不是开交互 shell，
 * 是跑一条命令，参数由 [shellArgs] 提供。
 *
 * **白名单之外一律换成 `powershell.exe`。** 只放行两类认得出的 shell：
 * PowerShell（`pwsh`、`powershell`），以及名字在 [POSIX_SHELL_NAMES] 里的
 * POSIX shell（`bash`、`zsh`、`fish` 等）。不在白名单里的——包括 `cmd.exe`、
 * `wsl.exe`、`nu.exe`、`elvish.exe`、Cmder——都会被换成 PowerShell。
 *
 * cmd 被换掉是因为它的引号与转义规则（`^` 转义、`%` 二次展开）写错会把用户的
 * 初始 prompt 拼成一条别的命令。WSL 也在被换之列：它的命令行形状是
 * `wsl.exe -d Ubuntu`，参数语义与 `-l -i -c` 完全不同，草率放行会更糟。
 * PowerShell 在每台受支持的 Windows 上都在。
 *
 * 三个参数都不给默认值：调用点必须显式表态，避免将来新增调用点时静默漏掉平台判断。
 */
internal fun resolveShell(
    shellEnv: String?,
    isWindows: Boolean,
    configuredShell: String?,
): String {
    if (!isWindows) return shellEnv?.takeIf { it.isNotBlank() } ?: "/bin/zsh"
    val executable = shellExecutableOf(configuredShell) ?: return WINDOWS_FALLBACK_SHELL
    // dialectOf 认不出的名字会落到 POSIX；Windows 上那意味着 cmd 或某个我们没见过的
    // shell，两者都不该拿 PowerShell 的引号规则去拼，但也不该拿 POSIX 的 -l -i 去跑。
    // 只放行明确认得出的两类：PowerShell，以及名字在 POSIX_SHELL_NAMES 里的 POSIX shell。
    return if (looksLikePosixShell(executable) || dialectOf(executable) == ShellDialect.POWERSHELL) {
        executable
    } else {
        WINDOWS_FALLBACK_SHELL
    }
}

/**
 * 从 IDE Terminal 设置字段里取出可执行文件路径。
 *
 * JetBrains 允许用户在 Shell Path 字段里填完整命令行（路径 + 参数），
 * 内部用 `ParametersListUtil.parse` 解析。我们不调平台的解析器——它内部做
 * 文件存在性检查（IO），会让纯函数在别人的机器上测不出确定结果。
 *
 * 规则：
 * - null / 全空白 → null
 * - 以双引号开头 → 取到下一个双引号为止的内容（处理带空格的路径）
 * - 否则 → 取第一个空白之前的部分
 */
internal fun shellExecutableOf(configuredShell: String?): String? {
    val trimmed = configuredShell?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith('"')) {
        val closing = trimmed.indexOf('"', 1)
        // 没有配对的闭合引号 → 去掉开头引号、整串当路径
        return if (closing <= 1) trimmed.removePrefix("\"").ifBlank { null }
        else trimmed.substring(1, closing).ifBlank { null }
    }
    val spaceIdx = trimmed.indexOfFirst { it.isWhitespace() }
    return if (spaceIdx < 0) trimmed else trimmed.substring(0, spaceIdx).ifBlank { null }
}

/** 白名单里的 POSIX shell（Git Bash、MSYS2 等）。 */
private fun looksLikePosixShell(shellPath: String): Boolean {
    val name =
        shellPath
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase()
            .removeSuffix(".exe")
    return name in POSIX_SHELL_NAMES
}

private val POSIX_SHELL_NAMES = setOf("sh", "bash", "zsh", "fish", "dash", "ksh")
private const val WINDOWS_FALLBACK_SHELL = "powershell.exe"

/**
 * 包成 POSIX 单引号字符串。
 *
 * 两个调用点，性质不同：
 *
 * - `lsp/CodexLspProbe.kt` 用它拼的是**给用户看的命令文本**
 *   （`npm --prefix '<目录>' i …` 与 `codex mcp add pi-lens -- '<路径>'`），
 *   与终端方言无关。
 * - `lsp/BinaryProbe.kt` 的 [buildProbeScript] 用它拼的是**真正交给
 *   `ProcessBuilder` 执行**的探测脚本。`ShellBinaryProbe` 经 [probeScript] 分派后，
 *   POSIX 方言仍然调用 [buildProbeScript] &#8594; 本函数；Windows 上 Git Bash
 *   也走此路径。
 *
 * 已知取舍：Windows 上 `CodexLspProbe` 那条建议会由 PowerShell 执行，
 * 而两种方言只在值里含单引号时才产生不同结果——含单引号的可执行文件路径极其罕见，
 * 且失败形态是命令报错而非执行了别的东西。
 * 不为此把方言穿透进探针层（那一层刻意不碰任何平台概念）。
 */
internal fun singleQuote(value: String): String = quote(ShellDialect.POSIX, value)
