package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.resolveShell
import com.github.izerui.imux.shell.shellArgs
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import org.jetbrains.plugins.terminal.settings.TerminalLocalOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 这次实际怎样把 IDEA 工具交给模型。[AgentType.mcpToolListing] 是「这家 CLI 支持时」的方式；要靠 CLI 较新版本才认的设置
 * （[AgentLaunchFormat.commonToolsSince] 不为 null：Codex、Pi），只有查到本机装的版本够新才用，版本还没查、查不出、太旧
 * 一律照原来整组直接给（[McpToolListing.EVERY_TOOL]）——旧版不认这些设置时，常用的也可能被藏到搜索后面、甚至整组挂不上。
 * [prepareIdeaTools] 再按可用清单定下启动参数与引导词共用的结果。
 */
internal fun effectiveToolListing(agentType: AgentType): McpToolListing {
    val since = AgentLaunchFormat.forAgent(agentType).commonToolsSince ?: return agentType.mcpToolListing
    val installed = CliVersions.known(agentType) ?: return McpToolListing.EVERY_TOOL
    return if (installed.atLeast(since)) agentType.mcpToolListing else McpToolListing.EVERY_TOOL
}

/** 只认 `主.次.修订` 三段数字；带后缀（`-beta`）的照数字比。 */
internal data class CliVersion(val parts: List<Int>) {
    fun atLeast(other: String): Boolean {
        val target = parse(other) ?: return false
        for (i in 0 until 3) {
            if (parts[i] != target.parts[i]) return parts[i] > target.parts[i]
        }
        return true
    }

    override fun toString(): String = parts.joinToString(".")

    companion object {
        private val NUMBER = Regex("""(\d+)\.(\d+)\.(\d+)""")

        /** 从 `--version` 的输出里取第一个版本号（`codex-cli 0.178.0`、`1.10.0`）。 */
        fun parse(text: String): CliVersion? =
            NUMBER.find(text)?.groupValues?.drop(1)?.map { it.toIntOrNull() ?: return null }?.let(::CliVersion)
    }
}

/**
 * 各家 CLI 版本号的缓存（整个 IDE 共用）。[known] 只读缓存、不起进程，启动时在界面线程上调也无妨；
 * 查版本（起一个登录 shell 跑 `<cli> --version`）只在后台线程的 [refreshForLaunch] 里做，10 分钟内不重查，
 * 用户中途升级 CLI 最多 10 分钟后生效。查不出（没装、超时、输出认不出）记为没有版本，照原来的方式启动。
 */
internal object CliVersions {
    private const val TTL_MILLIS = 10 * 60 * 1000L
    private val LOG = logger<CliVersions>()

    private data class Entry(val version: CliVersion?, val checkedAt: Long)

    private val entries = ConcurrentHashMap<AgentType, Entry>()

    fun known(agentType: AgentType): CliVersion? = entries[agentType]?.version

    /**
     * 启动（交互标签、结对审查、先聊再做）前调用：需要看版本的家、缓存过期时查一次。界面线程上不查（只用缓存），
     * 不在 IDE 里（单元测试）也不查。
     */
    fun refreshForLaunch(agentType: AgentType) {
        val application = ApplicationManager.getApplication() ?: return
        if (application.isDispatchThread) return
        refresh(agentType, System.currentTimeMillis()) { probeInShell(agentType.cli) }
    }

    internal fun refresh(agentType: AgentType, now: Long, probe: () -> String?) {
        if (AgentLaunchFormat.forAgent(agentType).commonToolsSince == null) return
        val current = entries[agentType]
        if (current != null && now - current.checkedAt < TTL_MILLIS) return
        val version = runCatching { probe()?.let(CliVersion::parse) }
            .onFailure { LOG.warn("查 ${agentType.cli} 版本失败，按旧版处理（IDEA 工具整组直接给）", it) }
            .getOrNull()
        entries[agentType] = Entry(version, now)
    }

    /** 测试用：定下某家的版本（null 表示查不出），或清空。 */
    internal fun setForTest(agentType: AgentType, version: String?) {
        entries[agentType] = Entry(version?.let(CliVersion::parse), Long.MAX_VALUE / 2)
    }

    internal fun clearForTest() = entries.clear()

    /**
     * 与终端标签同一个 shell、同样的参数（登录 shell，PATH 与标签里一致），跑 `<cli> --version`。
     * 输出前先打一个标记：交互式 rc 可能往标准输出打别的东西（含版本号的提示），只认标记后面的。
     * stderr 丢弃，理由同 [com.github.izerui.imux.lsp.ShellBinaryProbe]（不读的管道写满会卡死）。
     */
    private fun probeInShell(cli: String): String? {
        val shell = cliProbeShell()
        val dialect = dialectOf(shell)
        val process = ProcessBuilder(listOf(shell) + shellArgs(dialect) + versionScript(dialect, cli))
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            LOG.warn("查 $cli 版本超时（${TIMEOUT_SECONDS}s），按旧版处理")
            return null
        }
        return versionAfterMarker(output)
    }

    private const val TIMEOUT_SECONDS = 10L
}

internal fun cliProbeShell(): String = resolveShell(
    System.getenv("SHELL"),
    isWindows = SystemInfo.isWindows,
    configuredShell = TerminalLocalOptions.getInstance().shellPath,
)

internal const val CLI_VERSION_MARKER = "IMUX_CLI_VERSION:"

/** 先打标记再跑 `<cli> --version`；[cli] 是各家固定的命令名，不含用户输入。 */
internal fun versionScript(dialect: ShellDialect, cli: String): String =
    when (dialect) {
        ShellDialect.POSIX -> "printf '%s\\n' '$CLI_VERSION_MARKER'; $cli --version 2>/dev/null"
        ShellDialect.POWERSHELL -> "Write-Output '$CLI_VERSION_MARKER'; $cli --version 2>\$null"
    }

internal fun versionAfterMarker(output: String): String? =
    output.substringAfterLast(CLI_VERSION_MARKER, missingDelimiterValue = "").takeIf(String::isNotBlank)
