package com.github.izerui.imux.launch

import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.parseProbeOutput
import com.github.izerui.imux.shell.probeScript
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.resolveShell
import com.github.izerui.imux.shell.shellCommandLine
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.jetbrains.plugins.terminal.settings.TerminalLocalOptions

private const val CACHE_LIMIT = 64
private val RETRY_DELAY = TimeUnit.MINUTES.toNanos(1)

internal data class ClaudeProbeReply(val command: String?, val response: String?)
internal data class ClaudeProbeEnvironment(val shell: String, val projectPath: String)

@Service(Service.Level.APP)
internal class ClaudeToolSearchService(scope: CoroutineScope) {
    val probe = ClaudeToolSearchProbe(scope)
}

/** 与终端标签同一个 shell（登录 shell，PATH 与标签里一致），后台验证 Claude 分组时用它起进程。 */
internal fun cliProbeShell(): String = resolveShell(
    System.getenv("SHELL"),
    isWindows = SystemInfo.isWindows,
    configuredShell = TerminalLocalOptions.getInstance().shellPath,
)

/**
 * --help 只能说明认识 --disallowedTools。让 CLI 用实际启动参数报告工具加载状态，
 * 同时检查两个服务是否被合并、过滤是否生效、按需工具是否真的延迟加载。
 */
internal class ClaudeToolSearchProbe(
    private val scope: CoroutineScope,
    private val shell: () -> String = ::cliProbeShell,
    cache: () -> Path? = { Path.of(PathManager.getSystemPath(), "imux", "claude-tool-search-v2") },
    private val query: (ClaudeProbeEnvironment, IdeaMcpEndpoint?) -> ClaudeProbeReply = ::queryClaudeTools,
    private val catalog: (IdeaMcpEndpoint) -> Set<String>? = { readIdeaToolCatalog(it)?.keys },
    private val clock: () -> Long = System::nanoTime,
) {
    private data class ProjectKey(val shell: String, val endpoint: IdeaMcpEndpoint)
    private data class Verified(val split: IdeaMcpEndpoint, val executable: ClaudeExecutable, val stamp: String)
    private class State {
        @Volatile var verified: Verified? = null
        @Volatile var catalogFailedAt: Long? = null
        var pending: Job? = null
    }
    private val projects = LinkedHashMap<ProjectKey, State>(16, 0.75f, true)
    private val file by lazy { runCatching { cache() }.getOrNull() }
    private val commands = SharedChecks<ClaudeProbeEnvironment, ClaudeExecutable>(clock)
    private val groups = SharedChecks<String, Boolean>(clock)
    private val successes by lazy { SuccessfulChecks(file) }

    fun prepared(endpoint: IdeaMcpEndpoint): IdeaMcpEndpoint? {
        val currentShell = runCatching { shell() }.getOrNull() ?: return null
        val previous = schedule(ProjectKey(currentShell, endpoint)) ?: return null
        if (previous.executable.snapshot() != previous.stamp) return null
        return previous.split.copy(verifiedExecutable = previous.executable)
    }

    // 工程只持有自己的清单。启动线程只调度刷新，不等待其他工程、登录 shell 或 MCP 请求。
    @Synchronized
    private fun schedule(key: ProjectKey): Verified? {
        val state = projects.getOrPut(key) { State() }
        if (projects.size > CACHE_LIMIT) projects.remove(projects.keys.first())
        state.catalogFailedAt?.let { if (clock() - it < RETRY_DELAY) return null }
        val previous = state.verified
        if (state.pending?.isCompleted != false) {
            state.pending = scope.launch(Dispatchers.IO) {
                val names = attempt { catalog(key.endpoint)?.toSet() }.orEmpty()
                val split = key.endpoint.splitFor(names)
                state.catalogFailedAt = if (split == null) clock() else null
                state.verified = split?.let { refresh(key.shell, it, names) }
            }
        }
        return previous
    }

    private suspend fun refresh(shell: String, endpoint: IdeaMcpEndpoint, names: Set<String>): Verified? {
        // 登录脚本可能按工作目录设置 PATH。定位和失效通知按工程隔离，能力验证仍按实际安装共享。
        val environment = ClaudeProbeEnvironment(shell, endpoint.projectPath)
        val executable = commands.get(environment, { it.snapshot() != null }) {
            val signal = file?.let { it.resolveSibling("${it.fileName}-${fingerprint(shell, endpoint.projectPath)}.changed") }
            if (signal != null) Files.deleteIfExists(signal)
            val command = query(environment, null).command ?: return@get null
            ClaudeExecutable.resolve(command, signal)?.takeIf { it.snapshot() != null }
        } ?: return null
        val before = executable.snapshot() ?: return null
        val key = fingerprint(shell, before, endpoint.port, names.sorted(), endpoint.deferredTools)
        val confirmed = groups.get(key) {
            if (key in successes) return@get true
            val result = query(environment, endpoint.copy(verifiedExecutable = executable))
            if (result.command != executable.command) {
                commands.invalidate(environment, executable)
                return@get null
            }
            if (!valid(result.response ?: return@get null, names)) return@get null
            // 自动升级可能在探测期间替换软链接或覆盖程序，旧进程的答复不能证明新安装的能力。
            if (executable.snapshot() != before) return@get null
            successes.record(key)
            true
        }
        return if (confirmed == true) Verified(endpoint, executable, before) else null
    }

    private fun valid(line: String, names: Set<String>): Boolean {
        val message = JsonParser.parseString(line).asJsonObject
        if (message["type"].asString != "control_response") return false
        val response = message.getAsJsonObject("response")
        if (response["request_id"].asString != REQUEST_ID || response["subtype"].asString != "success") return false
        val usage = response["response"].asJsonObject
        // 早期 CLI 没有 toolSearch 字段，但已逐项报告 isLoaded。
        if (usage.getAsJsonObject("toolSearch")?.get("enabled")?.asBoolean == false) return false
        val tools = usage.getAsJsonArray("mcpTools")
        val expected = names.associate { name ->
            val direct = name in IDEA_DIRECT_TOOLS
            val server = if (direct) "idea" else IDEA_MORE_SERVER
            "mcp__${server}__$name" to direct
        }
        val actual = tools.associate {
            val tool = it.asJsonObject
            val loaded = tool.getAsJsonPrimitive("isLoaded")
            if (!loaded.isBoolean) return false
            tool["name"].asString to loaded.asBoolean
        }
        return tools.size() == expected.size && actual == expected
    }
}

/** 每个键只有一个检测任务。只有等这个键的后台协程会排队，失败从检测结束时开始冷却。 */
private class SharedChecks<K, V : Any>(private val clock: () -> Long) {
    private class Entry<V> {
        val mutex = Mutex()
        @Volatile var value: V? = null
        var failedAt: Long? = null
        var users = 0
    }
    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    fun invalidate(key: K, expected: V) = synchronized(entries) {
        entries[key]?.let { if (it.value === expected) it.value = null }
    }

    suspend fun get(key: K, reusable: (V) -> Boolean = { true }, check: () -> V?): V? {
        val entry = synchronized(entries) {
            entries.getOrPut(key) { Entry() }.also { it.users++ }
        }
        try {
            return entry.mutex.withLock {
                entry.value?.takeIf(reusable)?.let { return@withLock it }
                entry.failedAt?.let { if (clock() - it < RETRY_DELAY) return@withLock null }
                val result = attempt(check)
                entry.value = result
                entry.failedAt = if (result == null) clock() else null
                result
            }
        } finally {
            synchronized(entries) {
                entry.users--
                if (entries.size > CACHE_LIMIT) {
                    entries.entries.firstOrNull { it.value.users == 0 }?.let { entries.remove(it.key) }
                }
            }
        }
    }
}

private suspend fun <T> attempt(block: () -> T?): T? = try {
    runInterruptible { block() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** 仅持久化成功指纹，写入失败时本次 IDE 运行仍可复用。 */
private class SuccessfulChecks(private val file: Path?) {
    private val keys = linkedSetOf<String>()
    init {
        if (file != null) runCatching {
            val format = Regex("[0-9a-f]{64}")
            keys.addAll(Files.readAllLines(file).filter(format::matches).takeLast(CACHE_LIMIT))
        }
    }

    @Synchronized operator fun contains(key: String) = key in keys

    @Synchronized fun record(key: String) {
        keys.add(key)
        if (keys.size > CACHE_LIMIT) keys.remove(keys.first())
        val destination = file ?: return
        runCatching {
            Files.createDirectories(destination.parent)
            Files.write(destination, keys)
        }
    }
}

internal class ClaudeExecutable private constructor(
    val command: String,
    val path: Path,
    private val flags: String,
    private val signal: Path?,
) {
    fun invocation(dialect: ShellDialect): String {
        val prefix = if (dialect == ShellDialect.POWERSHELL) "& " else ""
        return prefix + quote(dialect, path.toString()) + flags
    }

    /**
     * 分组用不用得上，由实际启动的 shell 当场核对：`claude` 解析到的还是验证过的那个程序才分组（见 [chooseIdeaArguments]）。
     * 变了时只发出失效信号，不在磁盘上记录别名或路径。
     */
    fun groupingTest(dialect: ShellDialect): ShellTest {
        val expected = quote(dialect, command)
        val changed = signal?.let { quote(dialect, it.toString()) }
        return ShellTest(
            posix = "[ \"\$(command -v 'claude' 2>/dev/null)\" = $expected ]",
            powershell = "(Get-Command claude -ErrorAction SilentlyContinue | Select-Object -First 1).Source -eq $expected",
            posixOtherwise = changed?.let { "(: >> $it) 2>/dev/null || :; " }.orEmpty(),
            powershellOtherwise = changed?.let { "try { [IO.File]::AppendAllText($it, '') } catch {}; " }.orEmpty(),
        )
    }

    fun snapshot(): String? = runCatching {
        if (signal != null && Files.exists(signal)) return null
        val real = path.toRealPath()
        val attrs = Files.readAttributes(real, BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) return null
        fingerprint(command, real, attrs.fileKey(), attrs.size(), attrs.lastModifiedTime())
    }.getOrNull()

    companion object {
        // 只认直接调用 Claude 且仅附加无值开关的别名。包装器、管道、变量和带值参数均不猜测。
        private val alias = Regex("""alias claude='(/[^\s'"\x24`;|&()<>]+/claude)((?: --[A-Za-z0-9-]+)*)'""")

        fun resolve(command: String, signal: Path? = null): ClaudeExecutable? {
            val parts = alias.matchEntire(command)?.groupValues
            val executable = parts?.get(1) ?: command
            val path = runCatching { Path.of(executable) }.getOrNull()?.takeIf { it.isAbsolute } ?: return null
            return ClaudeExecutable(command, path, parts?.get(2).orEmpty(), signal)
        }
    }
}

private fun fingerprint(vararg fields: Any?): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
    return HexFormat.of().formatHex(digest)
}

private const val REQUEST_ID = "imux-tool-search"

/** 只发控制消息，不发 user 消息。隔离用户配置、历史和模型服务，保留真实的本机 IDEA 地址和工程头。 */
private fun queryClaudeTools(environment: ClaudeProbeEnvironment, endpoint: IdeaMcpEndpoint?): ClaudeProbeReply {
    val (shell, projectPath) = environment
    val dialect = dialectOf(shell)
    val locate = probeScript(dialect, listOf("claude"))
    val temp = Files.createTempDirectory("imux-claude-probe-").toFile()
    try {
        // shell 在工程目录解析命令，Claude 在临时目录用刚确认的绝对路径运行，避免加载工程配置。
        val command = if (endpoint == null) locate else {
            val cli = requireNotNull(endpoint.verifiedExecutable).invocation(dialect)
            val isolated = quote(dialect, temp.absolutePath)
            val changeDirectory = when (dialect) {
                ShellDialect.POSIX -> "cd $isolated &&"
                ShellDialect.POWERSHELL -> "Set-Location -LiteralPath $isolated -ErrorAction Stop;"
            }
            val mcp = ClaudeLaunchFormat.mcpArgument(dialect, endpoint, null, emptyList(), McpToolListing.COMMON_THEN_SEARCH)
            "$locate; $changeDirectory $cli -p --verbose --no-session-persistence --strict-mcp-config " +
                "--input-format stream-json --output-format stream-json $mcp"
        }
        val builder = ProcessBuilder(shellCommandLine(shell, command)).directory(Path.of(projectPath).toFile())
        builder.environment().apply {
            put("CLAUDE_CONFIG_DIR", temp.absolutePath)
            put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1")
            put("ANTHROPIC_BASE_URL", "http://127.0.0.1:1")
            put("ANTHROPIC_API_KEY", "imux-probe")
            remove("ANTHROPIC_AUTH_TOKEN")
        }
        var response: String? = null
        var executable: String? = null
        val outcome = runCliProcess(
            start = builder::start,
            input = endpoint?.let { """{"type":"control_request","request_id":"$REQUEST_ID","request":{"subtype":"get_context_usage"}}""" + '\n' },
            timeoutSeconds = 10,
            outputMarker = null,
            onLine = {
                if (it.startsWith("claude\t")) executable = parseProbeOutput(it)["claude"]
                if (it.startsWith("{") && it.contains(REQUEST_ID)) response = it
            },
            onTimeout = { java.util.concurrent.TimeoutException() },
        )
        if (outcome.exitCode != 0 || !outcome.inputDelivered || !outcome.outputDrained || outcome.readError != null) {
            return ClaudeProbeReply(null, null)
        }
        return ClaudeProbeReply(executable, response)
    } finally {
        temp.deleteRecursively()
    }
}
