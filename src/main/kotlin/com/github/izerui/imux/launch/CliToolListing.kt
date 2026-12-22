package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.parseProbeOutput
import com.github.izerui.imux.shell.probeScript
import com.github.izerui.imux.shell.resolveShell
import com.github.izerui.imux.shell.shellArgs
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.plugins.terminal.settings.TerminalLocalOptions
import java.util.concurrent.ConcurrentHashMap
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeoutException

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
 * 各家 CLI 版本号的缓存（整个 IDE 共用，存盘，IDE 重启后接着用）。启动从不等它：
 * - [known] 只读记下的版本、不起进程；
 * - [refreshForLaunch] 在启动前调：只要 CLI 程序没变，就一直用记下的版本，不起进程。
 *
 * 怎么知道程序没变：查版本时顺带找出这个命令实际指向的程序文件（[CliBinary]），记下它的位置和指纹（真实路径、大小、修改时间）；
 * 之后每次启动只看一眼这个文件（不起进程），指纹没变就用记下的。变了（升级、重装）、没记过、或者认不出程序位置（复杂的别名、包装脚本）时，
 * 在后台查一次（起一个登录 shell，找程序位置并跑 `<cli> --version`；同一家同时只查一次，同一个程序状态这次 IDE 运行里只查一次），
 * 查到后记下、存盘，下一次启动用；这一次照记着的（没记过就当没有版本）启动。
 * 查不出（没装、超时、命令失败、输出认不出）不覆盖已记下的版本。
 */
internal object CliVersions {
    private val LOG = logger<CliVersions>()

    private data class Entry(val version: CliVersion, val binary: CliBinary?)

    private val entries = ConcurrentHashMap<AgentType, Entry>()
    /** 这次 IDE 运行里为哪个程序状态（指纹，认不出程序时为空串）查过：查失败时不每次启动都起进程。 */
    private val attempted = ConcurrentHashMap<AgentType, String>()
    private val running = ConcurrentHashMap.newKeySet<AgentType>()
    @Volatile private var loaded = false

    /** 存盘的位置；不在 IDE 里（单元测试）不存。 */
    @Volatile internal var file: Path? = defaultFile()

    /** 后台查版本在哪跑；测试里换成手动跑。 */
    @Volatile internal var background: (Runnable) -> Unit = { AppExecutorUtil.getAppExecutorService().execute(it) }

    fun known(agentType: AgentType): CliVersion? {
        load()
        return entries[agentType]?.version
    }

    /**
     * 启动（交互标签、结对审查、先聊再做）前调用，不等：要看版本的家（[AgentLaunchFormat.commonToolsSince] 不为 null 的）
     * 程序变了或没记过时，在后台查一次。
     */
    fun refreshForLaunch(agentType: AgentType) {
        if (AgentLaunchFormat.forAgent(agentType).commonToolsSince == null) return
        load()
        val binary = entries[agentType]?.binary
        val current = binary?.let { fingerprintOf(Path.of(it.path)) }
        if (binary != null && current == binary.fingerprint) return
        val state = current.orEmpty()
        if (attempted.put(agentType, state) == state) return
        if (!running.add(agentType)) return
        background(
            Runnable {
                try {
                    refresh(agentType) { probe(agentType.cli) }
                } finally {
                    running.remove(agentType)
                }
            },
        )
    }

    /** 查一次并记下；[probe] 给出查版本脚本标记后面的输出（见 [versionScript]）。查不出时不动记下的。 */
    internal fun refresh(agentType: AgentType, probe: () -> String?) {
        if (AgentLaunchFormat.forAgent(agentType).commonToolsSince == null) return
        load()
        val output = runCatching { probe() }
            .onFailure { LOG.warn("查 ${agentType.cli} 版本失败，先照记下的走", it) }
            .getOrNull() ?: return
        val version = versionIn(output) ?: return
        entries[agentType] = Entry(version, cliBinaryOf(parseProbeOutput(output)[agentType.cli]))
        save()
    }

    /** 存盘格式：每家一行，`名字<TAB>版本<TAB>程序位置<TAB>指纹`，认不出程序时后两项为 `-`。读不了、格式不对的行都跳过。 */
    private fun load() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            file?.let { path ->
                runCatching {
                    if (Files.exists(path)) Files.readAllLines(path).forEach { line ->
                        val fields = line.split('\t').takeIf { it.size == 4 } ?: return@forEach
                        val agent = AgentType.entries.firstOrNull { it.name == fields[0] } ?: return@forEach
                        val version = CliVersion.parse(fields[1]) ?: return@forEach
                        val binary = if (fields[2] == "-") null else CliBinary(fields[2], fields[3])
                        entries.putIfAbsent(agent, Entry(version, binary))
                    }
                }
            }
            loaded = true
        }
    }

    @Synchronized
    private fun save() {
        val path = file ?: return
        runCatching {
            Files.createDirectories(path.parent)
            Files.write(path, entries.map { (agent, entry) ->
                "${agent.name}\t${entry.version}\t${entry.binary?.path ?: "-"}\t${entry.binary?.fingerprint ?: "-"}"
            })
        }.onFailure { LOG.warn("记不下 CLI 版本，下次启动重查", it) }
    }

    private fun defaultFile(): Path? =
        if (ApplicationManager.getApplication() == null) null
        else runCatching { Path.of(PathManager.getSystemPath(), "imux", "cli-versions") }.getOrNull()

    /** 测试用：定下某家的版本（null 表示查不出），或清空。 */
    internal fun setForTest(agentType: AgentType, version: String?) {
        loaded = true
        val parsed = version?.let(CliVersion::parse)
        if (parsed == null) entries.remove(agentType) else entries[agentType] = Entry(parsed, null)
        attempted[agentType] = ""
    }

    /** 测试用：清掉内存里记的，像 IDE 重新启动（存盘的还在）。 */
    internal fun clearForTest() {
        entries.clear()
        attempted.clear()
        running.clear()
        loaded = false
    }

    /** 后台查版本时怎么查（给 CLI 命令名，返回查版本脚本标记后面的输出）；测试里换成假的。 */
    @Volatile internal var probe: (String) -> String? = { cli -> cliVersionInShell(cliProbeShell(), cli, TIMEOUT_SECONDS) }

    private const val TIMEOUT_SECONDS = 10L
}

/**
 * 与终端标签同一个 shell、同样的参数（登录 shell，PATH 与标签里一致），跑 `<cli> --version`。
 * 输出前先打一个标记：交互式 rc 可能往标准输出打别的东西（含版本号的提示），只认标记后面的。
 * 超时、没装、命令失败（退出码不是 0）、输出认不出都返回 null。
 */
internal fun cliVersionInShell(shell: String, cli: String, timeoutSeconds: Long): String? {
    val dialect = dialectOf(shell)
    return runVersionCommand(listOf(shell) + shellArgs(dialect) + versionScript(dialect, cli), timeoutSeconds)
}

/**
 * 跑查版本的命令，读它的全部输出。用 [runCliProcess]：边跑边读，超时从进程启动算起、覆盖整个执行过程，到点结束整棵进程树。
 * 先读完输出再计时的话，shell 初始化或 CLI 卡住时读就一直不返回，超时永远轮不到。
 */
internal fun runVersionCommand(command: List<String>, timeoutSeconds: Long): String? {
    val output = StringBuilder()
    val outcome = try {
        runCliProcess(
            start = ProcessBuilder(command)::start,
            input = null,
            timeoutSeconds = timeoutSeconds,
            outputMarker = null,
            onLine = { synchronized(output) { output.append(it).append('\n') } },
            onTimeout = { TimeoutException("查版本超时（${it}s）") },
            threadName = "imux-cli-version",
        )
    } catch (e: TimeoutException) {
        VERSION_LOG.warn("${command.last()}：${e.message}，按查不出处理")
        return null
    } catch (e: Exception) {
        VERSION_LOG.warn("${command.last()}：查版本失败，按查不出处理", e)
        return null
    }
    // 退出码不是 0、输出没读完或读的时候出错，都不算查到：这时输出里即使有像版本号的字，也可能只是残缺或报错信息。
    if (outcome.exitCode != 0 || !outcome.outputDrained || outcome.readError != null) return null
    return versionAfterMarker(synchronized(output) { output.toString() })
}

private val VERSION_LOG = logger<CliVersions>()

/** 查版本时顺带记下的 CLI 程序：命令指向的位置，和它实际文件的指纹。 */
internal data class CliBinary(val path: String, val fingerprint: String)

/** 查版本脚本输出里的版本号：只看不带制表符的行（带制表符的是程序位置那一行，路径里可能有像版本号的数字）。 */
internal fun versionIn(output: String): CliVersion? =
    output.lineSequence().filter { '\t' !in it }.firstNotNullOfOrNull { CliVersion.parse(it) }

/**
 * shell 报的程序位置（`command -v` / `Get-Command`）对应的程序：绝对路径，或者只是给绝对路径加了参数的别名
 * （`alias claude='/opt/homebrew/bin/claude --flag'`）。别的写法（包装函数、变量、相对路径）认不出，返回 null。
 */
internal fun cliBinaryOf(located: String?): CliBinary? {
    val text = located?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val raw = ALIAS.matchEntire(text)?.groupValues?.get(1) ?: text
    val path = runCatching { Path.of(raw) }.getOrNull()?.takeIf { it.isAbsolute } ?: return null
    return fingerprintOf(path)?.let { CliBinary(path.toString(), it) }
}

private val ALIAS = Regex("""alias [^=\s]+='([^\s'"`$;|&()<>]+)(?: [^']*)?'""")

/** 程序文件的指纹：顺着软链接找到的实际文件、大小、修改时间；升级、重装都会变。读不到时为 null。 */
internal fun fingerprintOf(path: Path): String? = runCatching {
    val real = path.toRealPath()
    val attrs = Files.readAttributes(real, BasicFileAttributes::class.java)
    if (attrs.isRegularFile) "$real|${attrs.size()}|${attrs.lastModifiedTime().toMillis()}" else null
}.getOrNull()

internal fun cliProbeShell(): String = resolveShell(
    System.getenv("SHELL"),
    isWindows = SystemInfo.isWindows,
    configuredShell = TerminalLocalOptions.getInstance().shellPath,
)

internal const val CLI_VERSION_MARKER = "IMUX_CLI_VERSION:"

/** 先打标记，再报出命令指向的程序（一行 `<cli><TAB><位置>`，见 [probeScript]），最后跑 `<cli> --version`；[cli] 是各家固定的命令名，不含用户输入。 */
internal fun versionScript(dialect: ShellDialect, cli: String): String =
    when (dialect) {
        ShellDialect.POSIX -> "printf '%s\\n' '$CLI_VERSION_MARKER'; ${probeScript(dialect, listOf(cli))}; $cli --version 2>/dev/null"
        ShellDialect.POWERSHELL -> "Write-Output '$CLI_VERSION_MARKER'; ${probeScript(dialect, listOf(cli))}; $cli --version 2>\$null"
    }

internal fun versionAfterMarker(output: String): String? =
    output.substringAfterLast(CLI_VERSION_MARKER, missingDelimiterValue = "").takeIf(String::isNotBlank)
