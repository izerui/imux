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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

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
) {
    private data class Verified(val shell: String, val command: String, val key: String)

    @Volatile private var lastSuccess: Verified? = null
    private var pending: Job? = null

    @Synchronized
    fun supports(endpoint: IdeaMcpEndpoint, names: Set<String>): Boolean {
        val currentShell = runCatching { shell() }.getOrNull() ?: return false
        val previous = lastSuccess
        if (previous?.shell == currentShell &&
            previous.key == installationKey(currentShell, previous.command, endpoint, names)
        ) return true

        // 此次启动直接使用完整清单。后台任务不持有启动锁，也不改已经打开的会话。
        if (pending?.isCompleted != false) {
            val snapshot = names.toSet()
            pending = scope.launch(Dispatchers.IO) {
                runInterruptible { refresh(currentShell, endpoint, snapshot, previous?.shell != currentShell) }
            }
        }
        return false
    }

    private fun refresh(shell: String, endpoint: IdeaMcpEndpoint, names: Set<String>, restore: Boolean) {
        val file = runCatching { cache() }.getOrNull()
        try {
            if (restore && file != null) {
                val saved = runCatching { Files.readString(file) }.getOrNull()
                if (saved != null) {
                    val command = query(shell, null).command
                    if (command != null && installationKey(shell, command, endpoint, names) == saved) {
                        lastSuccess = Verified(shell, command, saved)
                        return
                    }
                }
            }
            val result = query(shell, endpoint)
            val command = result.command ?: return
            if (!valid(result.response ?: return, names)) return
            val key = installationKey(shell, command, endpoint, names) ?: return
            lastSuccess = Verified(shell, command, key)
            if (file != null) runCatching {
                Files.createDirectories(file.parent)
                Files.writeString(file, key)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
            // 查询超时或响应无法解析时保留整组加载，下次启动可再试。
        }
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
private fun installationKey(shell: String, command: String, endpoint: IdeaMcpEndpoint, names: Set<String>): String? =
    runCatching {
        val executable = if (command.startsWith("alias claude='")) {
            command.removePrefix("alias claude='").removeSuffix("'").substringBefore(' ')
        } else command
        val path = Path.of(executable).takeIf { it.isAbsolute }?.toRealPath() ?: return null
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (!attributes.isRegularFile) return null
        val fields = listOf(
            shell, command, path, attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(),
            endpoint.port, names.sorted(), endpoint.deferredTools
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(fields.joinToString("\u0000").toByteArray())
        HexFormat.of().formatHex(digest)
    }.getOrNull()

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
