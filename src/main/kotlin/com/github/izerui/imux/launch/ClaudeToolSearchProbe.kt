package com.github.izerui.imux.launch

import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.parseProbeOutput
import com.github.izerui.imux.shell.probeScript
import com.github.izerui.imux.shell.shellArgs
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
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

internal data class ClaudeProbeReply(val command: String?, val response: String?)

@Service(Service.Level.APP)
internal class ClaudeToolSearchService(scope: CoroutineScope) {
    val probe = ClaudeToolSearchProbe(scope)
}

/**
 * --help 只能说明认识 --disallowedTools。让 CLI 用实际启动参数报告工具加载状态，
 * 同时检查两个服务是否被合并、过滤是否生效、按需工具是否真的延迟加载。
 */
internal class ClaudeToolSearchProbe(
    private val scope: CoroutineScope,
    private val shell: () -> String = ::cliProbeShell,
    private val cache: () -> Path? = { Path.of(PathManager.getSystemPath(), "imux", "claude-tool-search-v1") },
    private val query: (String, IdeaMcpEndpoint?) -> ClaudeProbeReply = ::queryClaudeTools,
    private val catalog: (IdeaMcpEndpoint) -> Set<String>? = { readIdeaToolCatalog(it)?.keys },
    private val clock: () -> Long = System::nanoTime,
) {
    private data class ProjectKey(val shell: String, val endpoint: IdeaMcpEndpoint)
    private data class Verified(val split: IdeaMcpEndpoint, val command: String, val installation: String)
    private class State {
        @Volatile var verified: Verified? = null
        @Volatile var failedAt: Long? = null
        var pending: Job? = null
    }
    private val projects = LinkedHashMap<ProjectKey, State>(16, 0.75f, true)
    // 工程各自读取清单，同一安装和清单只验证一次。磁盘上也只存成功指纹。
    private val verification = Mutex()
    private val successes = linkedSetOf<String>()
    private var restored = false

    @Synchronized
    fun prepared(endpoint: IdeaMcpEndpoint): IdeaMcpEndpoint? {
        val currentShell = runCatching { shell() }.getOrNull() ?: return null
        val state = projects.getOrPut(ProjectKey(currentShell, endpoint)) { State() }
        if (projects.size > 64) projects.remove(projects.keys.first())
        state.failedAt?.let { if (clock() - it < TimeUnit.MINUTES.toNanos(1)) return null }
        val previous = state.verified
        if (state.pending?.isCompleted != false) {
            state.pending = scope.launch(Dispatchers.IO) {
                val result = try {
                    val names = runInterruptible { catalog(endpoint)?.toSet() }.orEmpty()
                    endpoint.splitFor(names)?.let { split ->
                        verification.withLock {
                            runInterruptible { refresh(currentShell, split, names) }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                state.verified = result
                state.failedAt = if (result == null) clock() else null
            }
        }
        return previous?.takeIf { installationKey(currentShell, it.command) == it.installation }
            ?.let { it.split.copy(verifiedExecutable = executablePath(it.command)) }
    }

    private fun refresh(shell: String, endpoint: IdeaMcpEndpoint, names: Set<String>): Verified? {
        val file = runCatching { cache() }.getOrNull()
        if (!restored) {
            if (file != null) runCatching {
                successes.addAll(Files.readAllLines(file).filter { it.matches(Regex("[0-9a-f]{64}")) }.takeLast(64))
            }
            restored = true
        }
        fun key(installation: String) = fingerprint(installation, endpoint.port, names.sorted(), endpoint.deferredTools)
        // 登录 shell 可能已改用另一个仍与旧程序共存的安装。只查命令位置，无需启动 Claude。
        if (successes.isNotEmpty()) {
            val command = query(shell, null).command ?: return null
            val installation = installationKey(shell, command) ?: return null
            if (key(installation) in successes) return Verified(endpoint, command, installation)
        }
        val result = query(shell, endpoint)
        val command = result.command ?: return null
        if (!valid(result.response ?: return null, names)) return null
        val installation = installationKey(shell, command) ?: return null
        successes.add(key(installation))
        if (successes.size > 64) successes.remove(successes.first())
        if (file != null) runCatching {
            Files.createDirectories(file.parent)
            Files.write(file, successes)
        }
        return Verified(endpoint, command, installation)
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

// 清单仍按当前工程读取。只复用分组能力，不保存工程路径、别名中的参数或启动命令。
private fun executablePath(command: String): String =
    if (command.startsWith("alias claude='")) {
        command.removePrefix("alias claude='").removeSuffix("'").substringBefore(' ')
    } else command

private fun installationKey(shell: String, command: String): String? =
    runCatching {
        val path = Path.of(executablePath(command)).takeIf { it.isAbsolute }?.toRealPath() ?: return null
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (!attributes.isRegularFile) return null
        fingerprint(shell, command, path, attributes.fileKey(), attributes.size(), attributes.lastModifiedTime())
    }.getOrNull()

private fun fingerprint(vararg fields: Any?): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
    return HexFormat.of().formatHex(digest)
}

private const val REQUEST_ID = "imux-tool-search"

/** 只发控制消息，不发 user 消息。隔离用户配置、历史和模型服务，保留真实的本机 IDEA 地址和工程头。 */
private fun queryClaudeTools(shell: String, endpoint: IdeaMcpEndpoint?): ClaudeProbeReply {
    val dialect = dialectOf(shell)
    val locate = probeScript(dialect, listOf("claude"))
    val command = if (endpoint == null) locate else {
        val mcp =
            ClaudeLaunchFormat.mcpArgument(dialect, endpoint, null, emptyList(), McpToolListing.COMMON_THEN_SEARCH)
        "$locate; claude -p --verbose --no-session-persistence --strict-mcp-config " +
                "--input-format stream-json --output-format stream-json $mcp"
    }
    val temp = Files.createTempDirectory("imux-claude-probe-").toFile()
    try {
        val builder = ProcessBuilder(listOf(shell) + shellArgs(dialect) + command).directory(temp)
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
