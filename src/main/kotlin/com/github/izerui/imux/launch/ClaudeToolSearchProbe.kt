package com.github.izerui.imux.launch

import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.shellArgs
import com.google.gson.JsonParser
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * --help 只能说明认识 --disallowedTools。让 CLI 用实际启动参数报告工具加载状态，
 * 同时检查两个服务是否被合并、过滤是否生效、按需工具是否真的延迟加载。
 */
internal class ClaudeToolSearchProbe(
    private val query: (IdeaMcpEndpoint) -> String? = { queryClaudeTools(cliProbeShell(), it) },
    private val clock: () -> Long = System::nanoTime,
) {
    private data class Result(val endpoint: IdeaMcpEndpoint, val names: Set<String>, val time: Long)
    private var lastSuccess: Result? = null

    @Synchronized
    fun supports(endpoint: IdeaMcpEndpoint, names: Set<String>): Boolean {
        lastSuccess?.let {
            if (it.endpoint == endpoint && it.names == names && clock() - it.time < TimeUnit.MINUTES.toNanos(10)) return true
        }
        val supported = try {
            val line = query(endpoint) ?: return false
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
            tools.size() == expected.size && actual == expected
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
        if (supported) lastSuccess = Result(endpoint, names.toSet(), clock())
        return supported
    }
}

private const val REQUEST_ID = "imux-tool-search"

/** 只发控制消息，不发 user 消息。隔离用户配置、历史和模型服务，保留真实的本机 IDEA 地址和工程头。 */
internal fun queryClaudeTools(shell: String, endpoint: IdeaMcpEndpoint): String? {
    val dialect = dialectOf(shell)
    val mcp = ClaudeLaunchFormat.mcpArgument(dialect, endpoint, null, emptyList(), McpToolListing.COMMON_THEN_SEARCH)
    val command = "claude -p --verbose --no-session-persistence --strict-mcp-config " +
        "--input-format stream-json --output-format stream-json $mcp"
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
        val outcome = runCliProcess(
            start = builder::start,
            input = """{"type":"control_request","request_id":"$REQUEST_ID","request":{"subtype":"get_context_usage"}}""" + '\n',
            timeoutSeconds = 10,
            outputMarker = null,
            onLine = { if (it.startsWith("{") && it.contains(REQUEST_ID)) response = it },
            onTimeout = { java.util.concurrent.TimeoutException() },
        )
        return response?.takeIf { outcome.exitCode == 0 && outcome.inputDelivered && outcome.outputDrained && outcome.readError == null }
    } finally {
        temp.deleteRecursively()
    }
}
