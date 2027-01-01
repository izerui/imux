package com.github.izerui.imux.launch

import com.github.izerui.imux.settings.ToolCallDisplay
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

/** 每个终端一份。只投影发给 TUI 的消息，后台、审批请求和持久化记录保持原样。 */
internal class CodexToolDisplay(private val requested: ToolCallDisplay = ToolCallDisplay.ORIGINAL) {
    val useFullscreen = requested == ToolCallDisplay.FOLD
    val useActivityLine = requested == ToolCallDisplay.HIDE
    val line = MutableStateFlow<String?>(null)
    @Volatile var hiding = false
        private set
    private val requests = ConcurrentHashMap<String, String>()
    private var compatible = false
    private var activeThread: String? = null
    private var turn: String? = null
    private var latest: String? = null
    private var started = 0L

    fun request(message: JsonObject) {
        if (requested == ToolCallDisplay.ORIGINAL) return
        val method = message.text("method") ?: return
        val id = message["id"] ?: return
        when (method) {
            "initialize" -> {
                val client = message.obj("params")?.obj("clientInfo")
                if (client?.text("name") != "codex-tui" || !supported(client.text("version"))) return
            }
            "config/read", "thread/turns/list", "thread/items/list", "thread/items/read" -> Unit
            else -> return
        }
        requests[id.toString()] = method
    }

    fun render(msg: JsonObject, raw: String, thread: String?): String? {
        if (requested == ToolCallDisplay.ORIGINAL) return raw
        val method = msg.text("method")
        val response = if (method == null) msg["id"]?.let { requests.remove(it.toString()) } else null
        val result = msg.obj("result")
        if (response == "initialize") {
            compatible = supported(result?.text("userAgent")?.substringBefore(' ')?.substringAfter('/', ""))
            hiding = compatible && requested == ToolCallDisplay.HIDE
        }
        if (!compatible) return raw
        if (useFullscreen) {
            if (response != "config/read") return raw
            val tui = result?.obj("config")?.obj("tui") ?: return raw
            if (!tui.has("fullscreen_transcript") || !tui.has("collapse_turn_details")) return raw
            tui.addProperty("alternate_screen", "always")
            tui.addProperty("fullscreen_transcript", true)
            tui.addProperty("collapse_turn_details", true)
            return msg.toString()
        }
        if (thread != activeThread) {
            clear()
            activeThread = thread
        }
        // 有 id 的服务端请求可能在等用户批准，不参与显示过滤。
        if (method != null && msg.has("id")) return raw
        if (result != null) {
            val history = result.obj("thread")
            history?.array("turns")?.forEach { it.asObject()?.let(::filterTurn) }
            result.obj("turn")?.let(::filterTurn)
            when (response) {
                "thread/turns/list" -> result.array("data")?.forEach { it.asObject()?.let(::filterTurn) }
                "thread/items/list", "thread/items/read" ->
                    result.array("data")?.asList()?.removeIf { it.asObject()?.obj("item")?.hidden() == true }
            }
            return if (history != null || result.has("turn") || response != null) msg.toString() else raw
        }
        val p = msg.obj("params") ?: return raw
        if (thread == null || p.text("threadId") != thread) return raw
        when (method) {
            "turn/started", "turn/completed" -> {
                val body = p.obj("turn") ?: return raw
                if (method == "turn/started") {
                    clear()
                    turn = body.text("id")
                } else if (body.text("id") == turn) clear()
                filterTurn(body)
                return msg.toString()
            }
            "thread/closed" -> clear()
            "item/started", "item/completed" -> {
                val item = p.obj("item") ?: return raw
                if (!item.hidden()) return raw
                if (turn != null && turn == p.text("turnId") && item.text("type") in tools) {
                    val id = item.text("id") ?: return raw
                    if (method == "item/started") {
                        latest = id
                        started = System.nanoTime()
                        line.value = "… ${label(item)}"
                    } else if (id == latest) {
                        line.value = completed(item, (System.nanoTime() - started) / 1_000_000)
                    }
                }
                return null
            }
            "item/commandExecution/outputDelta", "item/commandExecution/terminalInteraction",
            "item/fileChange/outputDelta", "item/fileChange/patchUpdated", "item/mcpToolCall/progress",
            "item/reasoning/summaryTextDelta", "item/reasoning/summaryPartAdded", "item/reasoning/textDelta" -> return null
        }
        return raw
    }

    fun clear() {
        turn = null
        latest = null
        line.value = null
    }

    private fun filterTurn(body: JsonObject) {
        body.array("items")?.asList()?.removeIf { it.asObject()?.hidden() == true }
    }

    private fun JsonObject.hidden() = text("type") in tools || text("type") in setOf("reasoning", "functionCallOutput", "subAgentActivity")

    private fun label(item: JsonObject): String = with(item) {
        val name = when (val type = text("type")) {
            "commandExecution" -> text("command")
            "fileChange" -> array("changes")?.firstOrNull()?.asObject()?.text("path")
            "mcpToolCall", "dynamicToolCall" -> listOfNotNull(text("server") ?: text("namespace"), text("tool")).joinToString(".")
            "webSearch" -> text("query")
            "imageView" -> text("path")
            else -> text("tool") ?: type
        }
        (name?.takeIf { it.isNotBlank() } ?: text("type").orEmpty()).take(1024).replace(whitespace, " ").trim()
    }

    private fun completed(item: JsonObject, elapsed: Long?): String = with(item) {
        val exit = text("exitCode")?.toIntOrNull()
        val failed = text("status") in setOf("failed", "declined", "cancelled", "canceled", "interrupted", "error") ||
            text("success") == "false" || (exit != null && exit != 0) || obj("error") != null
        val ms = text("durationMs")?.toLongOrNull() ?: elapsed
        listOfNotNull(if (failed) "✗" else "✓", exit?.takeIf { it != 0 }?.let { "($it)" },
            ms?.let { if (it < 1000) "${it}ms" else "${it / 100 / 10.0}s" }, label(item)).joinToString(" ")
    }

    fun details(result: JsonObject): String? {
        val turns = result.obj("thread")?.array("turns") ?: return null
        return buildString {
            for (body in turns) for (entry in body.asObject()?.array("items") ?: continue) {
                val item = entry.asObject() ?: continue
                if (item.text("type") !in tools) continue
                appendLine(completed(item, null))
                appendLine(item.text("aggregatedOutput") ?: item.toString())
                appendLine()
            }
        }
    }

    private companion object {
        val tools = setOf("commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall",
            "webSearch", "imageView", "sleep", "imageGeneration")
        val whitespace = Regex("[\\p{Cntrl}\\s]+")
        val version = Regex("""0\.(\d+)\.\d+""")
        fun supported(value: String?) = (version.matchEntire(value.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= 180
        fun com.google.gson.JsonElement.asObject() = takeIf { isJsonObject }?.asJsonObject
        fun JsonObject.obj(key: String) = get(key)?.asObject()
        fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        fun JsonObject.array(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
    }
}
