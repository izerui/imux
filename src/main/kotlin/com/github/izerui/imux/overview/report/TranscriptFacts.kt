package com.github.izerui.imux.overview.report

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * 逐行扫会话记录到 [limitBytes]（只认以换行结束的完整行，与轨迹的截止位置一致），得出报告里由插件统计的事实：
 * 首末时间戳之差（分钟，向下取整）与改动过的文件。坏行跳过。
 *
 * 改动文件只认编辑工具：Claude Code 的 Edit / MultiEdit / Write / NotebookEdit，Codex 的 apply_patch，Pi 的 edit / write；
 * Claude Code 与 Pi 被拒绝或执行失败的编辑不算（Codex 的失败结果格式未核对，暂都算）。
 * 经 shell 命令改的文件统计不到，是已知的低估。工程目录内的写相对路径，其余保留原样。
 */
internal fun transcriptFacts(agentType: AgentType, file: Path, limitBytes: Long, projectRoot: Path?): ReportFacts {
    var first: Instant? = null
    var last: Instant? = null
    // 按出现顺序记下每次编辑（调用 id 与路径）；失败的调用 id 另记，最后剔除
    val edits = ArrayList<Pair<String?, String>>()
    val failed = HashSet<String>()
    val format = ReportFactsFormat.forAgent(agentType)
    forEachCompleteLine(file, limitBytes) { line ->
        val root = runCatching { JsonParser.parseString(line) }.getOrNull() as? JsonObject ?: return@forEachCompleteLine
        format.timeOf(root)?.let { time ->
            if (first == null) first = time
            last = time
        }
        edits += format.edits(root)
        failed += format.failures(root)
    }
    val duration = first?.let { start -> last?.let { end -> Duration.between(start, end).toMinutes() } }
    val files = edits.filter { (id, _) -> id == null || id !in failed }.map { (_, path) -> display(path, projectRoot) }.distinct()
    return ReportFacts(duration, files)
}

/** 一家会话记录里「改了哪些文件、哪些调用失败」怎么认。新增智能体时在 [forAgent] 的穷举 `when` 里补一家。 */
internal interface ReportFactsFormat {
    /** 这一行里的编辑：(调用 id，路径)；拿不到调用 id 的为 null。 */
    fun edits(root: JsonObject): List<Pair<String?, String>>

    /** 这一行里失败了的调用 id。 */
    fun failures(root: JsonObject): Collection<String>

    /** 这一行的时刻（算这段对话用了多久）。Claude、Codex、Pi 的行都带 ISO 格式的 `timestamp`。 */
    fun timeOf(root: JsonObject): Instant? = root.string("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }

    companion object {
        fun forAgent(agent: AgentType): ReportFactsFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeReportFactsFormat
                AgentType.CODEX -> CodexReportFactsFormat
                AgentType.PI -> PiReportFactsFormat
                AgentType.FREEHAND -> FreehandReportFactsFormat
            }
    }
}

internal object ClaudeReportFactsFormat : ReportFactsFormat {
    override fun edits(root: JsonObject) = claudeEdits(root)

    override fun failures(root: JsonObject): Collection<String> = claudeFailures(root)
}

/** Codex 目前没把编辑与 `*_call_output` 的结果按 `call_id` 配对，编辑一律按成功算（与拆分前相同）。 */
internal object CodexReportFactsFormat : ReportFactsFormat {
    override fun edits(root: JsonObject): List<Pair<String?, String>> = codexEdits(root).map { null to it }

    override fun failures(root: JsonObject): Collection<String> = emptyList()
}

internal object PiReportFactsFormat : ReportFactsFormat {
    override fun edits(root: JsonObject) = piEdits(root)

    override fun failures(root: JsonObject): Collection<String> = listOfNotNull(piFailure(root))
}

/**
 * freehand 只有 bash 一个工具，改文件也是执行命令（写入、打补丁、sed……），从命令文字里认不准改了哪些文件，
 * 汇总报告的「改了哪些文件」对它为空，不去猜。时刻取记录的 `ts`（秒）。
 */
internal object FreehandReportFactsFormat : ReportFactsFormat {
    override fun edits(root: JsonObject): List<Pair<String?, String>> = emptyList()

    override fun failures(root: JsonObject): Collection<String> = emptyList()

    override fun timeOf(root: JsonObject): Instant? = com.github.izerui.imux.session.freehandTimestamp(root)
}

private val CLAUDE_EDIT_TOOLS = setOf("Edit", "MultiEdit", "Write")
private val PI_EDIT_TOOLS = setOf("edit", "write")
private val PATCH_HEADERS = listOf("*** Add File: ", "*** Update File: ", "*** Delete File: ", "*** Move to: ")

private fun claudeEdits(root: JsonObject): List<Pair<String?, String>> =
    contentBlocks(root, "tool_use").mapNotNull { block ->
        val input = block.get("input") as? JsonObject ?: return@mapNotNull null
        val path = when (block.string("name")) {
            in CLAUDE_EDIT_TOOLS -> input.string("file_path")
            "NotebookEdit" -> input.string("notebook_path")
            else -> null
        } ?: return@mapNotNull null
        block.string("id") to path
    }

/** 被拒绝或执行失败的工具调用：user 行里 is_error 为 true 的 tool_result。 */
private fun claudeFailures(root: JsonObject): List<String> =
    contentBlocks(root, "tool_result")
        .filter { it.get("is_error")?.takeIf(JsonElement::isJsonPrimitive)?.asBoolean == true }
        .mapNotNull { it.string("tool_use_id") }

private fun piEdits(root: JsonObject): List<Pair<String?, String>> =
    contentBlocks(root, "toolCall")
        .filter { it.string("name") in PI_EDIT_TOOLS }
        .mapNotNull { call -> (call.get("arguments") as? JsonObject)?.string("path")?.let { call.string("id") to it } }

/** 失败的工具调用：role 为 toolResult、isError 为 true 的消息。 */
private fun piFailure(root: JsonObject): String? {
    val message = root.get("message") as? JsonObject ?: return null
    if (message.string("role") != "toolResult") return null
    if (message.get("isError")?.takeIf(JsonElement::isJsonPrimitive)?.asBoolean != true) return null
    return message.string("toolCallId")
}

/** apply_patch 的补丁正文：custom_tool_call 在 `input`，function_call 在 `arguments`（JSON 字符串，取其 `input`）。 */
private fun codexEdits(root: JsonObject): List<String> {
    if (root.string("type") != "response_item") return emptyList()
    val payload = root.get("payload") as? JsonObject ?: return emptyList()
    if (payload.string("name") != "apply_patch") return emptyList()
    val patch = when (payload.string("type")) {
        "custom_tool_call" -> payload.string("input")
        "function_call" -> payload.string("arguments")?.let { arguments ->
            (runCatching { JsonParser.parseString(arguments) }.getOrNull() as? JsonObject)?.string("input") ?: arguments
        }
        else -> null
    } ?: return emptyList()
    return patch.lineSequence().mapNotNull { line ->
        PATCH_HEADERS.firstOrNull(line::startsWith)?.let { line.removePrefix(it).trim().ifEmpty { null } }
    }.toList()
}

private fun contentBlocks(root: JsonObject, type: String): List<JsonObject> {
    val content = (root.get("message") as? JsonObject)?.get("content") as? com.google.gson.JsonArray ?: return emptyList()
    return content.filterIsInstance<JsonObject>().filter { it.string("type") == type }
}

private fun display(path: String, projectRoot: Path?): String {
    val root = projectRoot?.toAbsolutePath()?.normalize() ?: return path
    val target = runCatching { Path.of(path).normalize() }.getOrNull() ?: return path
    if (!target.isAbsolute || !target.startsWith(root) || target == root) return path
    return root.relativize(target).joinToString("/")
}

private fun JsonObject.string(key: String): String? =
    get(key)?.takeIf(JsonElement::isJsonPrimitive)?.takeIf { it.asJsonPrimitive.isString }?.asString

/** 按字节逐行读到 [limitBytes]，只交出以换行结束的完整行。 */
private fun forEachCompleteLine(file: Path, limitBytes: Long, action: (String) -> Unit) {
    val line = ByteArrayOutputStream()
    var offset = 0L
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (offset < limitBytes) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), limitBytes - offset).toInt())
            if (read < 0) break
            for (i in 0 until read) {
                val b = buffer[i]
                if (b == '\n'.code.toByte()) {
                    action(line.toString(Charsets.UTF_8))
                    line.reset()
                } else {
                    line.write(b.toInt())
                }
            }
            offset += read
        }
    }
}
