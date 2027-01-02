package com.github.izerui.imux.launch

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.settings.ToolCallDisplay
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** 每个终端一份。只投影发给 TUI 的消息，后台、审批请求和持久化记录保持原样。 */
internal class CodexToolDisplay(private val preference: () -> ToolCallDisplay = { ToolCallDisplay.ORIGINAL }) {
    private val activity = Activity()
    val line = activity.line.asStateFlow()
    // TUI 只接收 Markdown。按本标签实际发出的单行摘要识别折叠记录，避免给普通回复着色。
    val foldedStatuses = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 4096
    })
    @Volatile var columns = 80
    @Volatile private var mode = ToolCallDisplay.ORIGINAL
    val compact get() = mode != ToolCallDisplay.ORIGINAL
    private val requests = ConcurrentHashMap<String, String>()
    private var compatible = false

    fun request(message: JsonObject) {
        val method = message.text("method") ?: return
        val id = message["id"] ?: return
        when (method) {
            "initialize" -> {
                val client = message.obj("params")?.obj("clientInfo")
                if (client?.text("name") != "codex-tui" || !supported(client.text("version"))) return
            }
            "thread/turns/list", "thread/items/list", "thread/items/read" -> Unit
            else -> return
        }
        requests[id.toString()] = method
    }

    fun forward(msg: JsonObject, raw: String, thread: String?, send: (String) -> Unit) {
        render(msg, raw, thread, send)?.let(send)
    }

    private fun render(msg: JsonObject, raw: String, thread: String?, send: (String) -> Unit): String? {
        val method = msg.text("method")
        val response = if (method == null) msg["id"]?.let { requests.remove(it.toString()) } else null
        val result = msg.obj("result")
        if (response == "initialize") {
            compatible = supported(result?.text("userAgent")?.substringBefore(' ')?.substringAfter('/', ""))
        }
        if (!compatible) return raw
        val params = msg.obj("params")
        // 恢复时按当前设置画历史。轮内固定一种排版，避免同一次调用的开始和结束落到不同视图。
        if (activity.select(thread) || (method == "turn/started" && params?.text("threadId") == thread)) {
            mode = preference()
        }
        if (!compact) return raw
        // 有 id 的服务端请求可能在等用户批准，不参与显示过滤。
        if (method != null && msg.has("id")) return raw
        if (result != null) {
            val history = result.obj("thread")
            history?.array("turns")?.forEach { it.asObject()?.let(::filterTurn) }
            result.obj("turn")?.let(::filterTurn)
            when (response) {
                "thread/turns/list" -> result.array("data")?.forEach { it.asObject()?.let(::filterTurn) }
                "thread/items/list", "thread/items/read" ->
                    result.array("data")?.asList()?.removeIf { entry ->
                        val wrapper = entry.asObject() ?: return@removeIf false
                        val item = wrapper.obj("item") ?: return@removeIf false
                        val visible = project(item) ?: return@removeIf true
                        wrapper.add("item", visible)
                        false
                    }
            }
            return if (history != null || result.has("turn") || response != null) msg.toString() else raw
        }
        val p = params ?: return raw
        val source = p.text("threadId") ?: return raw
        if (thread == null) return raw
        if (source != thread) {
            // 只有主会话明确启动的子代理才参与活动行。标题、预测等辅助线程不参与。
            if (method == "turn/completed" || method == "thread/closed") {
                // 子线程通知仍要原样送达，主会话另收一条执行结果。
                activity.agentFinished(source, p.obj("turn")?.text("status") ?: "interrupted")?.let(send)
            }
            return raw
        }
        when (method) {
            "turn/started", "turn/completed" -> {
                val body = p.obj("turn") ?: return raw
                val id = body.text("id")
                if (method == "turn/started") activity.reset(id) else activity.finish(id)
                filterTurn(body)
                return msg.toString()
            }
            "thread/closed" -> clear()
            "item/started", "item/completed" -> {
                val item = p.obj("item") ?: return raw
                when (item.text("type")) {
                    "agentMessage" -> {
                        if (mode == ToolCallDisplay.HIDE) activity.message(p.text("turnId"), item.text("phase"))
                        return raw
                    }
                    "subAgentActivity" -> return activity.agentEvent(p, item)
                }
                if (!item.hidden()) return raw
                if (item.text("type") !in tools) return null
                val starting = method == "item/started"
                val summary = activity.update(p, item, starting)
                if (starting || mode == ToolCallDisplay.HIDE) return null
                p.add("item", folded(item, summary ?: completed(item, null)))
                return msg.toString()
            }
            "item/commandExecution/terminalInteraction" -> {
                activity.interact(p)
                return null
            }
            "item/commandExecution/outputDelta",
            "item/fileChange/outputDelta", "item/fileChange/patchUpdated", "item/mcpToolCall/progress",
            "item/reasoning/summaryTextDelta", "item/reasoning/summaryPartAdded", "item/reasoning/textDelta" -> return null
        }
        return raw
    }

    fun clear() = activity.reset(null)

    fun snapshot(thread: String) = activity.snapshot(thread)

    data class Snapshot(val turn: String? = null, val running: Map<String, JsonObject> = emptyMap())

    /** 同一轮只显示一个位置。进行中的命令与子代理按开始顺序记下，完成时释放输入。 */
    private inner class Activity {
        val line = MutableStateFlow<CodexToolRow?>(null)
        private val running = linkedMapOf<String, Running>()
        private var thread: String? = null
        private var turn: String? = null
        private var latest: String? = null
        @Synchronized fun select(id: String?): Boolean {
            if (thread == id) return false
            reset(null)
            thread = id
            return true
        }

        @Synchronized fun reset(id: String?) {
            turn = id
            running.clear()
            latest = null
            line.value = null
        }

        @Synchronized fun finish(id: String?) {
            if (id == turn) reset(null)
        }

        @Synchronized fun message(id: String?, phase: String?) {
            if (turn != id) return
            // 每段回复前都收起上一条。只有最终回答才停止接收本轮后续工具事件。
            if (phase == "final_answer") {
                reset(null)
                return
            }
            latest = null
            line.value = null
        }

        private fun begin(id: String, item: JsonObject) {
            // wait 本身没有任务说明。开始等待时取一次，子线程先结束也不丢失说明。
            val target = if (item.text("type") == "collabAgentToolCall" && item.text("tool") == "wait")
                item.array("receiverThreadIds")?.singleOrNull()?.takeIf { it.isJsonPrimitive }?.asString else null
            val task = target?.let { running["agent:$it"]?.item?.text("prompt") }
            val visible = if (task == null) item else item.deepCopy().apply { addProperty("prompt", task) }
            running[id] = Running(visible, System.nanoTime())
            latest = id
            line.value = pending(visible)
        }

        private fun end(id: String, item: JsonObject): CodexToolRow? {
            val call = running.remove(id) ?: return null
            val summary = completed(item, (System.nanoTime() - call.started) / 1_000_000, call.item)
            if (mode == ToolCallDisplay.FOLD) line.value = running.values.lastOrNull()?.let { pending(it.item) }
            else if (latest == id) line.value = summary
            return summary
        }

        @Synchronized fun update(params: JsonObject, item: JsonObject, starting: Boolean): CodexToolRow? {
            if (turn == null || turn != params.text("turnId")) return null
            val id = item.text("id") ?: return null
            if (starting) {
                begin(id, item)
                return null
            }
            val ownsLine = latest == id
            val summary = end(id, item)
            if (item.text("type") == "collabAgentToolCall" && item.text("tool") == "spawnAgent") {
                item.obj("agentsStates")?.entrySet()?.forEach { (child, state) ->
                    if (state.asObject()?.text("status") in setOf("pendingInit", "running")) {
                        agentStarted(child, child.takeLast(8), ownsLine, item.text("prompt"))
                    }
                }
            }
            return summary
        }

        @Synchronized fun interact(params: JsonObject) {
            if (turn == null || turn != params.text("turnId")) return
            val process = params.text("processId") ?: return
            val call = running.entries.lastOrNull { it.value.item.text("processId") == process } ?: return
            latest = call.key
            line.value = pending(call.value.item)
        }

        // spawnAgent 完成只表示已发出任务。实际生命周期由子线程或主会话的活动通知结束。
        private fun agentStarted(child: String, path: String, show: Boolean, prompt: String? = null) {
            val key = "agent:$child"
            // 子线程的启动通知可能先到，随后只补任务说明，不重新计时或抢占活动行。
            val existing = running[key]
            if (existing != null) {
                if (prompt != null) {
                    val updated = existing.item.deepCopy().apply { addProperty("prompt", prompt) }
                    running[key] = existing.copy(item = updated)
                    if (latest == key) line.value = pending(updated)
                }
                return
            }
            val agent = JsonObject().apply {
                addProperty("type", "subAgentActivity")
                addProperty("agentPath", path)
                addProperty("agentThreadId", child)
                if (prompt != null) addProperty("prompt", prompt)
            }
            if (show) begin(key, agent) else running[key] = Running(agent, System.nanoTime())
        }

        @Synchronized fun agentEvent(params: JsonObject, item: JsonObject): String? {
            if (turn == null || turn != params.text("turnId")) return null
            val child = item.text("agentThreadId") ?: return null
            when (val kind = item.text("kind")) {
                "started", "interacted" -> agentStarted(child, item.text("agentPath") ?: child.takeLast(8), true)
                "completed", "interrupted" -> return agentFinished(child, kind)
            }
            return null
        }

        @Synchronized fun agentFinished(child: String, status: String): String? {
            val key = "agent:$child"
            val agent = running[key]?.item?.deepCopy() ?: return null
            agent.addProperty("status", status)
            val summary = end(key, agent) ?: return null
            if (mode != ToolCallDisplay.FOLD) return null
            // end 已移除该任务。主会话和子线程先后报告同一结果时只写一次。
            agent.addProperty("id", "imux-agent-${java.util.UUID.randomUUID()}")
            val params = JsonObject().apply {
                addProperty("threadId", thread)
                addProperty("turnId", turn)
                addProperty("completedAtMs", System.currentTimeMillis())
                add("item", folded(agent, summary))
            }
            return JsonObject().apply {
                addProperty("method", "item/completed")
                add("params", params)
            }.toString()
        }

        @Synchronized fun snapshot(target: String) =
            if (target == thread) Snapshot(turn, running.mapValues { it.value.item }) else Snapshot()
    }

    private data class Running(val item: JsonObject, val started: Long)

    private fun filterTurn(body: JsonObject) {
        val items = body.array("items") ?: return
        val rows = JsonArray()
        for (value in items) {
            val item = value.asObject()
            if (item == null) rows.add(value) else project(item)?.let(rows::add)
        }
        body.add("items", rows)
    }

    private fun project(item: JsonObject): JsonObject? = when {
        !item.hidden() -> item
        mode == ToolCallDisplay.FOLD && item.text("type") == "subAgentActivity" &&
            item.text("kind") in setOf("completed", "interrupted") ->
            folded(item, completed(item, null))
        mode == ToolCallDisplay.FOLD && item.text("type") in tools -> folded(item, completed(item, null))
        else -> null
    }

    // 普通滚动视图的原生工具块总会另画输出。只给终端一条行内代码摘要，保留原 id，
    // 不把命令作为 Markdown 执行，也不写回模型、会话文件或 Ctrl+O 读到的原始工具记录。
    private fun folded(item: JsonObject, row: CodexToolRow) = JsonObject().apply {
        val summary = row.fit(columns)
        foldedStatuses[summary] = row.status
        val fence = "`".repeat(1 + (backticks.findAll(summary).maxOfOrNull { it.value.length } ?: 0))
        add("id", item["id"])
        addProperty("type", "agentMessage")
        addProperty("phase", "commentary")
        addProperty("text", "$fence $summary $fence")
    }

    private fun JsonObject.hidden() = text("type") in tools || text("type") in setOf("reasoning", "functionCallOutput", "subAgentActivity")

    // 只取能说明操作目标的字段，避免将凭据或整段文件内容拼进摘要。
    private fun toolTarget(tool: String, args: JsonObject): String = with(args) {
        if (tool == "imux_session.report_progress") {
            return listOfNotNull(text("percent")?.let { "$it%" }, text("message")).joinToString(" ")
        }
        entrySet().mapNotNull { (key, value) ->
            when {
                key in targetKeys && value.isJsonPrimitive -> "$key=$value"
                key in fileListKeys && value.isJsonArray && value.asJsonArray.all { it.isJsonPrimitive } -> "$key=$value"
                else -> null
            }
        }.joinToString(" ")
    }

    // 文件变更事件没有 shell 命令，直接显示协议里的操作和目标，不回显补丁正文。
    private fun fileChangeLabel(changes: JsonArray?): String? = changes?.mapNotNull { entry ->
        val change = entry.asObject() ?: return@mapNotNull null
        val path = change.text("path") ?: return@mapNotNull null
        val kind = change.obj("kind")
        when (kind?.text("type")) {
            "add" -> "Write $path"
            "delete" -> "Delete $path"
            "update" -> kind.text("move_path")?.let { "Move $path → $it" } ?: "Edit $path"
            else -> "apply_patch $path"
        }
    }?.joinToString(" · ")

    private fun label(item: JsonObject, started: JsonObject? = null): String = with(item) {
        val name = when (val type = text("type")) {
            "commandExecution" -> text("command") ?: started?.text("command")
            "fileChange" -> fileChangeLabel(array("changes") ?: started?.array("changes"))
            "mcpToolCall", "dynamicToolCall" -> {
                val tool = listOfNotNull(text("server") ?: text("namespace"), text("tool")).joinToString(".")
                val args = obj("arguments") ?: started?.obj("arguments")
                listOfNotNull(tool, args?.let { toolTarget(tool, it) }).joinToString(" ")
            }
            "collabAgentToolCall" -> {
                val targets = array("receiverThreadIds")?.asList()?.mapNotNull {
                    if (it.isJsonPrimitive) it.asString.takeLast(8) else null
                }?.joinToString(", ")?.ifBlank { null }
                listOfNotNull(text("tool"), targets, text("prompt") ?: started?.text("prompt")).joinToString(" ")
            }
            "webSearch" -> listOfNotNull("WebSearch", text("query")).joinToString(" ")
            "subAgentActivity" -> listOfNotNull("spawnAgent", text("agentPath"), text("prompt")).joinToString(" ")
            "imageView" -> listOfNotNull("ViewImage", text("path")).joinToString(" ")
            else -> text("tool") ?: type
        }
        (name?.takeIf { it.isNotBlank() } ?: text("type").orEmpty()).take(1024).replace(whitespace, " ").trim()
    }

    private fun completed(item: JsonObject, elapsed: Long?, started: JsonObject? = null): CodexToolRow = with(item) {
        val state = text("status") ?: text("kind")
        if (state == "inProgress") return pending(item)
        if (state in setOf("interrupted", "cancelled", "canceled")) {
            return CodexToolRow(label(item, started), ImuxBundle.message("toolFold.interrupted"))
        }
        val exit = text("exitCode")?.toIntOrNull()
        val failed = state in setOf("failed", "declined", "error") ||
            text("success") == "false" || (exit != null && exit != 0) || obj("error") != null
        val took = toolDuration(text("durationMs")?.toLongOrNull() ?: elapsed)
        val status = if (failed) {
            val reason = if (exit != null && exit != 0) ImuxBundle.message("toolFold.exitCode", exit.toString())
                else ImuxBundle.message("toolFold.failed")
            "✗ " + listOfNotNull(reason, took).joinToString(" · ")
        } else listOfNotNull("✓", took).joinToString(" ")
        CodexToolRow(label(item, started), status)
    }

    private fun pending(item: JsonObject) = CodexToolRow(label(item), "…")

    fun details(result: JsonObject, snapshot: Snapshot): String? {
        val turns = result.obj("thread")?.array("turns") ?: return null
        // thread/read 在调用结束后才有结果。读取期间完成的调用以历史为准，按轮次和调用编号去重。
        val remaining = snapshot.running.toMutableMap()
        return buildString {
            fun appendCall(item: JsonObject, running: Boolean) {
                appendLine((if (running) pending(item) else completed(item, null)).text)
                appendLine(item.text("aggregatedOutput") ?: item.toString())
                appendLine()
            }
            for (entry in turns) {
                val body = entry.asObject() ?: continue
                for (value in body.array("items") ?: continue) {
                    val item = value.asObject() ?: continue
                    if (item.text("type") !in tools) continue
                    if (body.text("id") == snapshot.turn) remaining.remove(item.text("id"))
                    appendCall(item, item.text("status") == "inProgress")
                }
            }
            remaining.values.forEach { appendCall(it, true) }
        }
    }

    companion object {
        private val backticks = Regex("`+")
        private val tools = setOf("commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall",
            "webSearch", "imageView", "sleep", "imageGeneration")
        private val targetKeys = setOf(
            "symbol", "q", "query", "pattern", "configurationName", "file", "filePath", "file_path", "path",
            "line", "column", "offset", "limit", "direction", "depth", "max_results", "min_severity", "timeout",
        )
        private val fileListKeys = setOf("files", "filesToRebuild", "paths")
        private val whitespace = Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+")
        private val version = Regex("""0\.(\d+)\.\d+""")
        private fun supported(value: String?) = (version.matchEntire(value.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= 180
        private fun JsonElement.asObject() = takeIf { isJsonObject }?.asJsonObject
        private fun JsonObject.obj(key: String) = get(key)?.asObject()
        private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        private fun JsonObject.array(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
    }
}
