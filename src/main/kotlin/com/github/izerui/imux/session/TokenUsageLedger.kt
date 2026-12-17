package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.EnumSet

/**
 * 一段时间里用掉的 token，拆成四类。
 *
 * [cacheRead] 是每轮把前面的上下文从缓存里重读一遍，长对话里能占九成以上（实测 Claude Code 一天十亿级），
 * 算进去的话数字大到失去参考意义，所以界面上的格子只算 [counted]，缓存读取单列在提示里。
 */
internal data class TokenCounts(
    val input: Long = 0,
    val output: Long = 0,
    val cacheWrite: Long = 0,
    val cacheRead: Long = 0,
) {
    /** 格子里显示的量：输入 + 输出 + 写入缓存，不含缓存读取。 */
    val counted: Long get() = input + output + cacheWrite

    operator fun plus(other: TokenCounts) =
        TokenCounts(input + other.input, output + other.output, cacheWrite + other.cacheWrite, cacheRead + other.cacheRead)

    companion object {
        val ZERO = TokenCounts()
    }
}

/** 会话记录里的一次模型调用。[key] 用来去重：续接、分叉出来的会话文件会把旧记录原样抄一遍。 */
internal data class TokenRecord(
    val key: String,
    val atMillis: Long,
    val counts: TokenCounts,
)

/**
 * 从三个 CLI 的会话记录行里认出 token 用量。三者都是一行一个 JSON，每次模型回复带一份用量和时间：
 *
 * - Claude Code：`type=assistant` 的行，`message.usage` 里 `input_tokens / output_tokens /
 *   cache_creation_input_tokens / cache_read_input_tokens`。同一条回复按内容块拆成多行、用量重复写，
 *   按 `message.id + requestId` 去重。
 * - Codex：`payload.type=token_count` 的事件，`payload.info.last_token_usage` 是这一次调用的量，
 *   `input_tokens` 已包含 `cached_input_tokens`，要减掉才是未命中缓存的输入。同一次调用的事件可能发两遍，
 *   累计值 `total_token_usage.total_tokens` 没变的就是重复，跳过（见 [CodexTokenParser]）。
 * - Pi：`type=message` 且 `message.role=assistant` 的行，`message.usage` 里 `input / output / cacheWrite / cacheRead`。
 *
 * 只截 usage 那一小段交给 JSON 解析器（[JsonLineScanner.objectText]），不反序列化整行。
 * 格式对不上的行一律返回 null：CLI 升级改了格式，代价只是少统计，不会抛出。
 */
internal object TokenLineParsers {
    fun claude(line: String): TokenRecord? {
        if (!line.contains("\"usage\"") || JsonLineScanner.topLevelStringValue(line, "type") != "assistant") return null
        val usage = obj(JsonLineScanner.objectText(line, "message", "usage")) ?: return null
        val at = millis(JsonLineScanner.topLevelStringValue(line, "timestamp")) ?: return null
        val id = JsonLineScanner.objectStringValue(line, "message", "id")
        val request = JsonLineScanner.topLevelStringValue(line, "requestId")
        val key =
            if (id != null) "$id:${request.orEmpty()}" else JsonLineScanner.topLevelStringValue(line, "uuid") ?: return null
        return TokenRecord(
            key,
            at,
            TokenCounts(
                input = usage.long("input_tokens"),
                output = usage.long("output_tokens"),
                cacheWrite = usage.long("cache_creation_input_tokens"),
                cacheRead = usage.long("cache_read_input_tokens"),
            ),
        )
    }

    fun pi(line: String): TokenRecord? {
        if (!line.contains("\"usage\"") || JsonLineScanner.topLevelStringValue(line, "type") != "message") return null
        if (JsonLineScanner.objectStringValue(line, "message", "role") != "assistant") return null
        val usage = obj(JsonLineScanner.objectText(line, "message", "usage")) ?: return null
        val stamp = JsonLineScanner.topLevelStringValue(line, "timestamp")
        val at = millis(stamp) ?: return null
        val id = JsonLineScanner.topLevelStringValue(line, "id") ?: return null
        return TokenRecord(
            "$id:$stamp",
            at,
            TokenCounts(
                input = usage.long("input"),
                output = usage.long("output"),
                cacheWrite = usage.long("cacheWrite"),
                cacheRead = usage.long("cacheRead"),
            ),
        )
    }

    internal fun obj(text: String?): JsonObject? =
        text?.let { runCatching { JsonParser.parseString(it) }.getOrNull()?.takeIf { e -> e.isJsonObject }?.asJsonObject }

    internal fun millis(stamp: String?): Long? = stamp?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    internal fun JsonObject.long(name: String): Long =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.coerceAtLeast(0) ?: 0
}

/**
 * 一家会话记录里用量行怎么认、怎么解析。新增智能体时在 [forAgent] 的穷举 `when` 里补一家。
 */
internal interface TokenUsageFormat {
    /** 可能含用量的行的字面特征（按字节匹配），先按它筛掉其余的行。 */
    val lineMarker: ByteArray

    /** 每个文件一个解析器；[previousTotal] 是上次增量读留下的累计值（只有 Codex 用）。 */
    fun parser(previousTotal: Long?): TokenUsageLineParser

    /** 这一家的会话记录放在哪些目录下（跟随环境变量，见 [AgentHomes]）。 */
    fun sessionRoots(homes: AgentHomes): List<Path>

    companion object {
        fun forAgent(agent: AgentType): TokenUsageFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeTokenUsageFormat
                AgentType.CODEX -> CodexTokenUsageFormat
                AgentType.PI -> PiTokenUsageFormat
                AgentType.FREEHAND -> FreehandTokenUsageFormat
            }
    }
}

internal interface TokenUsageLineParser {
    fun parse(line: String): TokenRecord?

    /** 读到这里的累计值，存回文件状态供下次增量读续接；不需要的返回 null。 */
    val lastTotal: Long?
}

private val USAGE_MARKER = "\"usage\"".toByteArray()
private val TOKEN_COUNT_MARKER = "\"token_count\"".toByteArray()

/** 无状态的逐行解析器（Claude、Pi）。 */
internal class StatelessTokenParser(private val parse: (String) -> TokenRecord?) : TokenUsageLineParser {
    override fun parse(line: String): TokenRecord? = parse.invoke(line)

    override val lastTotal: Long? = null
}

internal object ClaudeTokenUsageFormat : TokenUsageFormat {
    override val lineMarker: ByteArray get() = USAGE_MARKER

    override fun parser(previousTotal: Long?): TokenUsageLineParser = StatelessTokenParser(TokenLineParsers::claude)

    override fun sessionRoots(homes: AgentHomes): List<Path> = listOf(homes.claude.resolve("projects"))
}

internal object CodexTokenUsageFormat : TokenUsageFormat {
    override val lineMarker: ByteArray get() = TOKEN_COUNT_MARKER

    override fun parser(previousTotal: Long?): TokenUsageLineParser = CodexTokenParser(previousTotal)

    override fun sessionRoots(homes: AgentHomes): List<Path> =
        listOf(homes.codex.resolve("sessions"), homes.codex.resolve("archived_sessions"))
}

internal object PiTokenUsageFormat : TokenUsageFormat {
    override val lineMarker: ByteArray get() = USAGE_MARKER

    override fun parser(previousTotal: Long?): TokenUsageLineParser = StatelessTokenParser(TokenLineParsers::pi)

    override fun sessionRoots(homes: AgentHomes): List<Path> =
        listOfNotNull(homes.piAgent.resolve("sessions"), homes.piSessions).distinct()
}

/** Codex 要记住上一条事件的累计值才能认出重复事件，所以按文件各用一个实例，增量读时接着用。 */
internal class CodexTokenParser(
    override var lastTotal: Long? = null,
) : TokenUsageLineParser {
    override fun parse(line: String): TokenRecord? {
        if (!line.contains("\"token_count\"") || JsonLineScanner.objectStringValue(line, "payload", "type") != "token_count") {
            return null
        }
        val info = TokenLineParsers.obj(JsonLineScanner.objectText(line, "payload", "info")) ?: return null
        val total = info.getAsJsonObject("total_token_usage")?.let { with(TokenLineParsers) { it.long("total_tokens") } }
        val last = info.get("last_token_usage")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        if (total != null) {
            if (total == lastTotal) return null
            lastTotal = total
        }
        val stamp = JsonLineScanner.topLevelStringValue(line, "timestamp")
        val at = TokenLineParsers.millis(stamp) ?: return null
        return with(TokenLineParsers) {
            val cached = last.long("cached_input_tokens")
            val cacheWrite = last.long("cache_write_input_tokens")
            TokenRecord(
                "$stamp:${total ?: last.long("total_tokens")}",
                at,
                TokenCounts(
                    input = (last.long("input_tokens") - cached - cacheWrite).coerceAtLeast(0),
                    output = last.long("output_tokens"),
                    cacheWrite = cacheWrite,
                    cacheRead = cached,
                ),
            )
        }
    }
}

/** 每个智能体最近几天的用量，由旧到新，最后一格是 [days] 的最后一天（今天）。 */
internal data class TokenUsageSnapshot(
    val days: List<LocalDate>,
    val perAgent: Map<AgentType, List<TokenCounts>>,
    /** 目录存在却读不出来的智能体；目录不存在（没装、没用过）不算失败，按全零显示。 */
    val failed: Set<AgentType> = emptySet(),
)

/**
 * 扫三个 CLI 的会话目录，按天汇总 token。全部工程一起算：这是「这个工具每天用了多少」，不分工程。
 *
 * 会话目录可能有几个 GB，所以：
 * - 只看最近 [windowDays] 天内改过的文件（改动时间更早的文件里不可能有窗口内的记录）；
 * - 每个文件记住读到的字节位置和已认出的记录，下次只读追加的部分；文件变短或被替换就从头读；
 * - 末尾没写完的半行不算读过，下次从那一行开头接着读。
 *
 * 线程：[scan] 加锁串行，供后台线程调用；不碰 UI。一次扫描内部按文件并行读，缓存用并发表。
 */
internal class TokenUsageLedger(
    private val roots: (AgentType) -> List<Path>,
    private val windowDays: Int,
) {
    private class FileState(
        val agent: AgentType,
        val modified: Long,
        val offset: Long,
        val records: List<TokenRecord>,
        val codexTotal: Long?,
    )

    private val files = java.util.concurrent.ConcurrentHashMap<Path, FileState>()

    @Synchronized
    fun scan(
        agents: Collection<AgentType>,
        now: Instant,
        zone: ZoneId,
    ): TokenUsageSnapshot {
        val today = now.atZone(zone).toLocalDate()
        val days = (windowDays - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val from = days.first().atStartOfDay(zone).toInstant().toEpochMilli()
        // 留一天余量：文件改动时间与记录时间戳可能差一点点
        val cutoff = from - DAY_MILLIS
        val failed = EnumSet.noneOf(AgentType::class.java)
        val perAgent = LinkedHashMap<AgentType, List<TokenCounts>>()
        val seenPaths = HashSet<Path>()
        for (agent in agents) {
            val found =
                try {
                    roots(agent).flatMap { listRecent(it, cutoff) }
                } catch (_: IOException) {
                    failed.add(agent)
                    emptyList()
                }
            val buckets = Array(days.size) { TokenCounts.ZERO }
            val seenKeys = HashSet<String>()
            found.forEach { seenPaths.add(it.first) }
            // 各文件互不相干，并行读：首次统计要读上 GB 的记录，单线程要七八秒
            val states = found.parallelStream().map { (path, modified) -> refresh(agent, path, modified, cutoff) }.toList()
            // toList 保持 found 的顺序；重复记录内容相同，留哪一份都一样
            for (state in states) {
                if (state == null) continue
                for (record in state.records) {
                    if (record.atMillis < from || !seenKeys.add(record.key)) continue
                    val day = Instant.ofEpochMilli(record.atMillis).atZone(zone).toLocalDate()
                    val index = days.indexOf(day)
                    if (index >= 0) buckets[index] = buckets[index] + record.counts
                }
            }
            perAgent[agent] = buckets.toList()
        }
        // 移出窗口或已删除的文件不再占内存；没参与这次扫描的智能体的缓存也一起清掉
        files.keys.retainAll(seenPaths)
        return TokenUsageSnapshot(days, perAgent, failed)
    }

    /** 读一个文件新增的部分。读不了（被删、无权限）返回 null，并丢掉旧缓存。 */
    private fun refresh(
        agent: AgentType,
        path: Path,
        modified: Long,
        cutoff: Long,
    ): FileState? {
        val old = files[path]?.takeIf { it.agent == agent }
        if (old != null && old.modified == modified) return old
        return try {
            FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                val resume = old?.takeIf { size >= it.offset }
                val start = resume?.offset ?: 0L
                val kept = resume?.records?.filter { it.atMillis >= cutoff }.orEmpty()
                val format = TokenUsageFormat.forAgent(agent)
                val parser = format.parser(resume?.codexTotal)
                channel.position(start)
                val added = ArrayList<TokenRecord>()
                val consumed = readLines(Channels.newInputStream(channel), format.lineMarker) { line -> parser.parse(line)?.let(added::add) }
                FileState(agent, modified, start + consumed, kept + added, parser.lastTotal)
            }.also { files[path] = it }
        } catch (_: IOException) {
            files.remove(path)
            null
        }
    }

    companion object {
        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
        private const val NEWLINE = '\n'.code.toByte()

        /** 目录下最近改过的 `*.jsonl`；目录不存在返回空。最深四层，覆盖三个 CLI 的布局（见 [tokenUsageRoots]）。 */
        internal fun listRecent(
            root: Path,
            cutoff: Long,
        ): List<Pair<Path, Long>> {
            if (!Files.isDirectory(root)) return emptyList()
            val out = ArrayList<Pair<Path, Long>>()
            try {
                Files.walkFileTree(
                    root,
                    EnumSet.noneOf(java.nio.file.FileVisitOption::class.java),
                    4,
                    object : SimpleFileVisitor<Path>() {
                        override fun visitFile(
                            file: Path,
                            attrs: BasicFileAttributes,
                        ): FileVisitResult {
                            val modified = attrs.lastModifiedTime().toMillis()
                            if (attrs.isRegularFile && modified >= cutoff && file.fileName.toString().endsWith(".jsonl")) {
                                out += file to modified
                            }
                            return FileVisitResult.CONTINUE
                        }

                        // 子目录读不了（权限、遍历中被删）就跳过它，不让整个智能体失败；
                        // 但根目录本身读不了要如实报失败，不能当成「没用过」显示全零
                        override fun visitFileFailed(
                            file: Path,
                            exc: IOException,
                        ): FileVisitResult {
                            if (file == root) throw exc
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (_: NoSuchFileException) {
                return emptyList()
            }
            return out
        }

        /**
         * 按字节逐行读到末尾，每个完整的行（以换行结尾）交给 [onLine]，返回完整行占的字节数。
         * 末尾没有换行的半行不交出、不计入：CLI 可能正写到一半，下次从这一行开头重读。
         * 给了 [marker] 时，不含这段字节的行直接跳过、不解码成字符串——会话文件里绝大多数行是工具输出，
         * 没有用量，省掉解码能让首次统计快一倍多。
         */
        internal fun readLines(
            input: InputStream,
            marker: ByteArray? = null,
            onLine: (String) -> Unit,
        ): Long {
            val buffer = ByteArray(1 shl 16)
            var line = ByteArray(1 shl 12)
            var length = 0
            var consumed = 0L
            fun append(from: Int, count: Int) {
                if (length + count > line.size) line = line.copyOf(maxOf(line.size * 2, length + count))
                System.arraycopy(buffer, from, line, length, count)
                length += count
            }
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                var start = 0
                for (i in 0 until n) {
                    if (buffer[i] != NEWLINE) continue
                    append(start, i - start)
                    consumed += length + 1
                    if (marker == null || contains(line, length, marker)) onLine(String(line, 0, length, Charsets.UTF_8))
                    length = 0
                    start = i + 1
                }
                append(start, n - start)
            }
            return consumed
        }

        private fun contains(
            data: ByteArray,
            length: Int,
            marker: ByteArray,
        ): Boolean {
            val first = marker[0]
            val last = length - marker.size
            var i = 0
            outer@ while (i <= last) {
                if (data[i] != first) {
                    i++
                    continue
                }
                for (j in 1 until marker.size) {
                    if (data[i + j] != marker[j]) {
                        i++
                        continue@outer
                    }
                }
                return true
            }
            return false
        }

    }
}

/**
 * 三个 CLI 存会话记录的目录，跟随 [AgentHomes] 里的环境变量：
 * - Claude Code：`<CLAUDE_CONFIG_DIR>/projects/<工程>/<会话>.jsonl`，子代理在 `<会话>/subagents/` 下；
 * - Codex：`<CODEX_HOME>/sessions/年/月/日/` 下的 `.jsonl`，归档的在 `archived_sessions/`；
 * - Pi：`<agent 目录>/sessions/<工程>/` 下的 `.jsonl`，设了 `PI_CODING_AGENT_SESSION_DIR` 的再加上它。
 *   Pi 还允许在工程设置里另指 `sessionDir`，那是按工程的，这里统计全部工程，顾不到，不算。
 */
internal fun tokenUsageRoots(
    homes: AgentHomes,
    agent: AgentType,
): List<Path> = TokenUsageFormat.forAgent(agent).sessionRoots(homes)
