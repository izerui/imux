package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * 读取 freehand 的会话库。
 *
 * 布局（freehand 0.1.5 的 `session.py`）：`<FREEHAND_HOME>/sessions/<编号>/`，编号形如 `20261217-102504-dd44c5`（本地日期 + 时刻 + 随机串）；
 * 其中 `session.json` 记 `cwd`、`title`（freehand 自己起，`/rename` 可改）、`created`、`interactive`；
 * `log/journal.jsonl` 每行一条记录（`kind` 区分 user、assistant、model_call、tool_call……）。
 *
 * 与另外三家的差别：
 * 1. 会话文件夹在 freehand 一启动就建好（早于第一句话），只有说过话的才列——此时它正在干活、占着会话锁，认领对得上时机；
 * 2. 后台 `-p` 开的会话 `interactive` 为假，freehand 自己的列表也不列，这里同样不列（imux 的后台任务用完即删）。
 */
class FreehandSessionReader(
    private val home: Path,
    /** cwd 比较用哪个平台的规则，见 [sameCodexCwd]。freehand 只支持 macOS、Linux，留着参数是为了与另外三家同一套比较。 */
    private val isWindows: Boolean = SystemInfo.isWindows,
) : AgentSessionStore {
    private val sessionsRoot: Path get() = home.resolve("sessions")

    /**
     * 编号以本地日期开头：新会话必然落在今天建的文件夹里，跨零点的还在昨天建的里写，所以只盯这两天的会话的 `log/` 目录（同 Codex 按日期盯）。
     * 每轮重算，新会话的记录一出现就进监听；续聊几天前的会话由开着的标签单独盯它的记录文件。
     */
    override fun watchedDirs(projectPath: String, today: LocalDate): List<Path> {
        val prefixes = listOf(today, today.minusDays(1)).map { it.format(DAY) }
        val root = sessionsRoot
        if (!Files.isDirectory(root)) return emptyList()
        return runCatching {
            Files.list(root).use { stream ->
                stream.toList()
                    .filter { dir -> prefixes.any { dir.fileName.toString().startsWith(it) } }
                    .sortedBy { it.fileName.toString() }
                    .map { it.resolve("log") }
            }
        }.getOrDefault(emptyList())
    }

    override fun read(projectPath: String): List<AgentSession> {
        val root = sessionsRoot
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { stream ->
            stream.toList()
                .filter { Files.isDirectory(it) }
                .mapNotNull { readOne(it, projectPath) }
        }
    }

    private fun readOne(dir: Path, projectPath: String): AgentSession? = runCatching {
        val meta = sessionJson(dir) ?: return null
        if (meta.get("interactive")?.takeIf { it.isJsonPrimitive }?.asBoolean != true) return null
        val cwd = meta.text("cwd") ?: return null
        if (!sameCodexCwd(cwd, projectPath, isWindows)) return null
        val journal = freehandJournalOf(dir)
        if (!Files.isRegularFile(journal) || !hasUserMessage(journal)) return null
        val id = meta.text("id") ?: dir.fileName.toString()
        AgentSession(
            id = id,
            title = meta.text("title")?.takeIf(String::isNotBlank)?.let(::truncate)
                ?: firstUserText(journal)?.let(::truncate)
                ?: truncate(id),
            agentType = AgentType.FREEHAND,
            lastActiveAt = lastTsOf(journal) ?: Files.getLastModifiedTime(journal).toInstant(),
            createdAt = meta.text("created")?.let(::parseCreated) ?: creationTimeOf(journal),
            filePath = journal,
        )
    }.onFailure { LOG.warn("跳过无法解析的 freehand 会话 $dir", it) }.getOrNull()

    private fun hasUserMessage(journal: Path): Boolean =
        Files.newBufferedReader(journal).useLines { lines -> lines.any { freehandKind(it) == "user" } }

    private fun firstUserText(journal: Path): String? =
        Files.newBufferedReader(journal).useLines { lines ->
            lines.filter { freehandKind(it) == "user" }.firstNotNullOfOrNull { line ->
                freehandRow(line)?.text("text")?.let(::stripFreehandContext)?.replace('\n', ' ')?.trim()?.takeIf(String::isNotEmpty)
            }
        }

    /** 记录最后一条的 `ts`（秒，带小数）。与另外三家同一口径：活动时间认记录自带的时刻，不认文件修改时间。 */
    private fun lastTsOf(journal: Path): Instant? =
        scanTail(journal) { lines -> lines.asReversed().firstNotNullOfOrNull { freehandRow(it)?.let(::freehandTimestamp) } }

    private fun truncate(text: String): String = if (text.length <= TITLE_MAX) text else text.take(TITLE_MAX) + "…"

    private companion object {
        val LOG = logger<FreehandSessionReader>()
        const val TITLE_MAX = 60
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")

        /** freehand 写的是 `2026-12-17T10:25:04+0800`（`time.strftime("%Y-%m-%dT%H:%M:%S%z")`）。 */
        val CREATED: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxx")

        fun parseCreated(text: String): Instant? = runCatching { OffsetDateTime.parse(text, CREATED).toInstant() }.getOrNull()
    }
}

/** 会话文件夹里的对话记录。 */
internal fun freehandJournalOf(sessionDir: Path): Path = sessionDir.resolve("log").resolve("journal.jsonl")

/** 对话记录所在的会话文件夹（记录在 `<会话>/log/journal.jsonl`）。 */
internal fun freehandSessionDirOf(journal: Path): Path = journal.parent.parent

internal fun sessionJson(sessionDir: Path): JsonObject? = runCatching {
    val file = sessionDir.resolve("session.json")
    if (!Files.isRegularFile(file)) null else JsonParser.parseString(Files.readString(file)).asJsonObject
}.getOrNull()

/** 一行记录；不是 JSON 对象返回 null。 */
internal fun freehandRow(line: String): JsonObject? =
    runCatching { JsonParser.parseString(line) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject

/** 只看字面取这一行的 `kind`，不解析整行（会话记录的单行可能很长）。 */
internal fun freehandKind(line: String): String? = JsonLineScanner.topLevelStringValue(line, "kind")

internal fun freehandTimestamp(row: JsonObject): Instant? =
    row.get("ts")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble
        ?.let { Instant.ofEpochMilli((it * 1000).toLong()) }

/**
 * 第一条用户消息前面附带的环境信息块（`<context>…</context>`，freehand 自己加给模型看的），去掉后才是用户真正说的话。
 * 不是以它开头的原样返回。
 */
internal fun stripFreehandContext(text: String): String {
    if (!text.startsWith(CONTEXT_OPEN)) return text
    val end = text.indexOf(CONTEXT_CLOSE)
    return if (end < 0) "" else text.substring(end + CONTEXT_CLOSE.length).trimStart()
}

private const val CONTEXT_OPEN = "<context>"
private const val CONTEXT_CLOSE = "</context>"

private fun JsonObject.text(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
