package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * 估算的上下文缓存（prompt cache）失效时刻：主对话最后一次模型请求的时间 + 保留时长。
 *
 * 三个 CLI 的会话记录都没有「几点失效」，只能估：
 * - Claude（Claude Code，以及 Pi 走 Anthropic 时）：记录里写明新存的内容进了 5 分钟档还是 1 小时档，
 *   取最近一次有写入的那档；只读不写的请求沿用之前同一家、同一个模型连续几次里最近写入的档位，没有就按官方默认的 5 分钟。
 * - OpenAI（Codex，以及 Pi 走 OpenAI 时）：记录里只有复用、写入了多少，没有档位；按这次请求那一轮的模型估（[openAiCacheTtl]）：
 *   GPT-5.6 及以后走新接口，30 分钟是读价保障，按 30 分钟；更早的型号走旧机制、可能 5～10 分钟就清掉，按 5 分钟。
 * - Pi 接的其他厂商：默认保留多久没有核实，按偏保守的 5 分钟估。
 * - Pi 空闲时给 Claude 缓存发的保温请求（cache_warm）也算一次请求。
 *
 * 都只是估算：缓存可能比估算更早失效（中转站、服务器繁忙、旧机制），也可能保留更久，不保证提醒一定在失效之前。
 * 读数是倒计时，提示和说明里写明「估计」「可能已失效」。
 * 计时从最后一次请求起：缓存被复用会刷新保留时间，子代理的请求刷新的是它自己的那份，不算进主对话。
 */
internal data class PromptCacheEstimate(
    val lastRequest: Instant,
    val ttl: Duration,
    /** 这次请求的身份（Codex 的累计用量、Claude 的消息编号、Pi 的记录编号），用来认出同一次请求的重复记录。 */
    val requestKey: String? = null,
    /** 这次请求是哪家、哪个模型的（见 [CacheRequest.source]；Codex 是 `openai/模型`，认不出模型时为 `openai/`）。 */
    val source: String? = null,
) {
    val expiresAt: Instant get() = lastRequest + ttl

    /** 剩余时间最多按保留时长算：系统时钟被往回调、记录时间在未来时，读数不会超出这一档（也不会把提醒推迟）。 */
    fun remaining(now: Instant): Duration = minOf(Duration.between(now, expiresAt), ttl)

    /** 失效前多久开始提醒：保留时长的五分之一，最多 2 分钟（5 分钟档提前 1 分钟，30 分钟和 1 小时档提前 2 分钟）。 */
    val reminderLead: Duration get() = minOf(ttl.dividedBy(5), MAX_REMINDER_LEAD)

    companion object {
        val CLAUDE_DEFAULT: Duration = Duration.ofMinutes(5)
        val CLAUDE_LONG: Duration = Duration.ofHours(1)
        val OPENAI: Duration = Duration.ofMinutes(30)
        val OTHER: Duration = Duration.ofMinutes(5)
        private val MAX_REMINDER_LEAD: Duration = Duration.ofMinutes(2)
    }
}

/**
 * 一段时间里用掉的 Token 按缓存拆开：[read] 是输入里从缓存读到的（按缓存价计，Claude 约原价一成），
 * [fresh] 是输入里新算的（没命中的输入加写缓存，按全价或更高），[output] 是输出（最贵，Claude 约输入的 5 倍）。
 * 命中率只看输入：[read] ÷（[read] + [fresh]）。
 */
internal data class CacheHit(val read: Long, val fresh: Long, val output: Long = 0) {
    /** 命中比例（0～1）；输入两样都是 0 时为 null。 */
    val ratio: Double? get() = (read + fresh).takeIf { it > 0 }?.let { read.toDouble() / it }

    operator fun plus(other: CacheHit) = CacheHit(read + other.read, fresh + other.fresh, output + other.output)
    operator fun minus(other: CacheHit) = CacheHit(
        (read - other.read).coerceAtLeast(0), (fresh - other.fresh).coerceAtLeast(0), (output - other.output).coerceAtLeast(0),
    )

    companion object {
        val ZERO = CacheHit(0, 0)

        /** 账本口径的一次用量：缓存读取算命中，没命中的输入和写缓存算新算，输出单列。 */
        fun of(counts: TokenCounts) = CacheHit(counts.cacheRead, counts.input + counts.cacheWrite, counts.output)
    }
}

/**
 * 读一次账本的结果：缓存倒计时（没有请求时为 null）、上下文占比（0～1；拿不到时为 null），
 * 整个会话（主对话加子代理）累计的命中拆分 [sessionHit]（一次请求都没有时为 null）。
 */
internal class CacheSnapshot(
    val estimate: PromptCacheEstimate?,
    val context: Double?,
    val sessionHit: CacheHit? = null,
)

/** 这个会话的缓存估算；读不了文件、没有请求时返回 null。终端图标组的小表和会话信息弹窗都从这里取，结果一致。 */
internal fun readPromptCacheEstimate(agent: AgentType, transcript: Path): PromptCacheEstimate? = CacheLedgers.read(agent, transcript)?.estimate

/**
 * 把几行记录按文件顺序喂给一本新账，得到最后一次请求的估算（没有请求时返回 null）。规则见 [CacheLedger]。
 * 只看给的这些行：不读文件，也就不查 Claude Code 配置（上下文占比不在这里）。
 */
internal fun promptCacheEstimate(agent: AgentType, lines: List<String>): PromptCacheEstimate? =
    CacheLedger(agent).apply { lines.forEach(::accept) }.estimate()

/**
 * 每个会话文件一本账：第一次从头读一遍，之后只读新写进来的完整行，边读边更新下面这几样，不留原始记录（内存不随文件变大）。
 * 读到一半出错时整次作废（在副本上读，读完才换上），不会记一半；文件变短，或读到的位置之前的内容变了（被改写，不只是追加），
 * 就从头重记。
 *
 * 最后一行还没换行、但已是完整的 JSON 时（写的人还没补换行，或者就停在那里了）：在副本上临时算进去、只用于这次显示，
 * 不记进账里；补上换行后它作为完整的一行读一次，不会算两遍。
 *
 * 账本按「智能体 + 文件」缓存在内存里，最多留最近 [MAX_LEDGERS] 个；同一本账同一时刻只有一处在读（小表和弹窗不会重复读同一段）。
 */
internal object CacheLedgers {
    private class Entry(agent: AgentType, val child: Boolean) {
        var ledger = CacheLedger(agent, child)
        var scannedTo = 0L
        /** 读到的位置之前最后几个字节：下次读之前比一下，对不上说明文件被改写过（不只是追加），从头重记。 */
        var mark = ByteArray(0)
    }

    private val entries = object : LinkedHashMap<Triple<AgentType, Path, Boolean>, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<AgentType, Path, Boolean>, Entry>?) = size > MAX_LEDGERS
    }

    /**
     * 读到文件当前末尾，返回最新的结果；读不了（取不到大小、读的过程中出错）返回 null，账保持原样，下次接着从原来的位置读。
     * [readLines] 只在测试里替换（模拟读到一半出错）：从 from 读到 size，把每个完整的行交出去，返回读完的最后一个完整行之后的位置。
     */
    fun read(
        agent: AgentType,
        transcript: Path,
        readLines: (Path, Long, Long, (String) -> Unit) -> Long = ::forEachCompleteLine,
    ): CacheSnapshot? {
        val (main, children) = readOne(agent, transcript, false, readLines) ?: return null
        // 累计命中率连子代理一起算（主对话的锁已放开，再读子代理的账）：子代理还能再派子代理，逐层往下，visited 防止打转。
        // 某个子代理读不了时跳过它，不影响主对话的读数。
        val format = CacheRecordFormat.forAgent(agent)
        val visited = mutableSetOf(transcript.toAbsolutePath().normalize())
        var pending = format.subagentFiles(transcript, children)
        var total = main.sessionHit
        while (pending.isNotEmpty()) {
            pending = pending.filter { visited.add(it.toAbsolutePath().normalize()) }.flatMap { file ->
                val (child, grandchildren) = readOne(agent, file, true, readLines) ?: return@flatMap emptyList()
                child.sessionHit?.let { total = (total ?: CacheHit.ZERO) + it }
                format.subagentFiles(file, grandchildren)
            }
        }
        return CacheSnapshot(main.estimate, main.context, total)
    }

    /** 读一本账（主对话或某个子代理），返回结果和它派生出去的子代理标识（Codex 的子线程 id）。 */
    private fun readOne(
        agent: AgentType,
        transcript: Path,
        child: Boolean,
        readLines: (Path, Long, Long, (String) -> Unit) -> Long,
    ): Pair<CacheSnapshot, Set<String>>? {
        val key = Triple(agent, transcript.toAbsolutePath().normalize(), child)
        val entry = synchronized(entries) { entries.getOrPut(key) { Entry(agent, child) } }
        synchronized(entry) {
            val size = runCatching { Files.size(transcript) }.getOrNull() ?: return null
            if (size < entry.scannedTo || !markOf(transcript, entry.scannedTo).contentEquals(entry.mark)) {
                entry.ledger = CacheLedger(agent, entry.child)
                entry.scannedTo = 0L
                entry.mark = ByteArray(0)
            }
            if (size > entry.scannedTo) {
                val work = entry.ledger.copy()
                val end = runCatching { readLines(transcript, entry.scannedTo, size, work::accept) }.getOrNull() ?: return null
                entry.ledger = work
                entry.scannedTo = end
                entry.mark = markOf(transcript, end)
            }
            val view = if (entry.scannedTo < size) trailingLine(transcript, entry.scannedTo, size)
                ?.let { line -> entry.ledger.copy().apply { accept(line) } } ?: entry.ledger else entry.ledger
            return CacheSnapshot(view.estimate(), view.context(transcript), view.sessionHit()) to view.children()
        }
    }

    /** [position] 之前最后 [MARK_BYTES] 个字节；读不了时返回空（下次比对不上，从头重记）。 */
    private fun markOf(file: Path, position: Long): ByteArray {
        if (position <= 0) return ByteArray(0)
        val from = maxOf(0L, position - MARK_BYTES)
        return runCatching {
            java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.READ).use { channel ->
                val buffer = java.nio.ByteBuffer.allocate((position - from).toInt())
                channel.position(from)
                while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
                buffer.array().copyOf(buffer.position())
            }
        }.getOrDefault(ByteArray(0))
    }

    /** 文件末尾还没换行的那一行，已是完整的 JSON 才返回；太长（不会是用量记录）、读不了、还没写完都返回 null。 */
    private fun trailingLine(file: Path, from: Long, size: Long): String? {
        if (size - from > MAX_TRAILING_BYTES) return null
        val text = runCatching { readFrom(file, from, size) }.getOrNull() ?: return null
        return text.takeIf { runCatching { JsonParser.parseString(it).isJsonObject }.getOrDefault(false) }
    }

    /** 主对话加子代理各占一本；一个会话可能派出几十个子代理，留得比会话数多。 */
    private const val MAX_LEDGERS = 256
    private const val MARK_BYTES = 64L
    private const val MAX_TRAILING_BYTES = 1L shl 20
}

/**
 * 一本账：按文件顺序一行一行喂进来（[accept]），随时可以问最后一次请求的估算（[estimate]）和上下文占比（[context]）。
 *
 * 每读到一行：
 * 1. 不算请求的不理：用量全为零的回复（请求失败、中断时也会写一条）、子代理、`<synthetic>`、Codex 的 `info: null`、
 *    Pi 的压缩和分支摘要。
 * 2. 和最后一次请求是同一次（Claude 同一条消息分几行写、Codex 隔几分钟重复上报同一份累计用量）：时间按最早那行，
 *    Codex 的模型也不变——重复上报可能落在已经换了模型的新一轮里。
 * 3. 新请求：记下它；Codex 记下这时这一轮的模型（读到这里为止最后一条 `turn_context`）。
 * 4. 档位：Claude 写了就用写的；没写就沿用最近一段连续同一家、同一个模型的请求里最近写入的档位（换了家或模型就清空），
 *    都没有就按这家的默认值。Codex 和 Pi 的 OpenAI 按模型定时长。
 * 5. 上下文占比（Claude、Codex）：最后一次有效请求的用量与模型；Claude 之后做过压缩（/compact）就按压缩后的大小，下一次请求再覆盖。
 * 6. 缓存命中：这份记录里所有对话请求累计的「命中 / 新算 / 输出」（同一次请求的重复行只算一次，按最后一行）。
 *    Pi 的保温请求不算（只读缓存，会把命中率虚抬）。子代理的记录由 [CacheLedgers.read] 另读、加在一起。
 *
 * 计时起点尽量贴近请求发出的时刻，而不是回复写完的时刻（长回复能差好几分钟）：
 * Pi 用消息自带的 timestamp（请求开始时记下）；Claude Code 取同一消息 id 最早那行；
 * Codex 只有回复结束后的用量记录，本机统计与发出请求的时刻差距几乎都在 1 分钟内，直接用它。
 */
internal class CacheLedger(private val agent: AgentType, private val child: Boolean = false) {
    private val format = CacheRecordFormat.forAgent(agent)
    /** 只有某一家用的状态（Codex 的模型与窗口、Claude 的上下文与压缩后大小），见各家的 [CacheFormatState]。 */
    private var state = format.newState()
    private var last: CacheRequest? = null
    /** 最近一段连续同一家（[CacheRequest.source]）的请求，以及这段里最近一次写入的档位。 */
    private var runSource: String? = null
    private var runTier: Duration? = null
    /** 最后一次带用量的对话请求和它的用量（换成重复行时要先减掉），以及这份记录的累计。 */
    private var counted: CacheRequest? = null
    private var lastHit: CacheHit? = null
    private var totalHit: CacheHit = CacheHit.ZERO

    fun copy(): CacheLedger = CacheLedger(agent, child).also {
        it.state = state.copy()
        it.last = last
        it.runSource = runSource
        it.runTier = runTier
        it.counted = counted
        it.lastHit = lastHit
        it.totalHit = totalHit
    }

    fun accept(line: String) {
        // 先按字面筛掉大段工具输出，再解析 JSON。
        if (format.lineMarkers.none { it in line }) return
        val row = runCatching { JsonParser.parseString(line) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        if (state.consume(row)) return
        val time = format.timeOf(row) ?: return
        val request = format.requestOf(row, time, child) ?: return
        if (request.source != runSource) {
            runSource = request.source
            runTier = null
        }
        if (request.ttl != null) runTier = request.ttl
        val previous = last
        if (previous == null || !request.sameRequestAs(previous)) {
            last = request
            state.onNewRequest()
        }
        state.updateContext(row)
        format.countsOf(row)?.let(CacheHit::of)?.let { hit ->
            // 同一次请求分几行写（Claude）、重复上报（Codex）时，换成最后一行的量，不重复累计。
            val prior = counted
            if (prior != null && request.sameRequestAs(prior)) lastHit?.let { totalHit -= it }
            totalHit += hit
            lastHit = hit
            counted = request
        }
    }

    /** 这本账（主对话或一个子代理）累计的命中拆分；一次都没有时为 null。 */
    fun sessionHit(): CacheHit? = totalHit.takeIf { it.ratio != null }

    /** 这份记录派生出去的子代理标识（Codex 的子线程 id）；别家为空。 */
    fun children(): Set<String> = state.children()

    fun estimate(): PromptCacheEstimate? {
        val request = last ?: return null
        val ttl = state.ttlOverride() ?: when {
            runSource == request.source && runTier != null -> runTier!!
            else -> request.fallback
        }
        val source = state.sourceOverride() ?: request.source
        return PromptCacheEstimate(request.time, ttl, request.id ?: request.total, source)
    }

    /**
     * 上下文占比（0～1），按各 CLI 自己界面上的算法（[contextFraction]）；拿不到返回 null。
     * Claude 的窗口先看 Claude Code 配置里的 `[1m]`，再按模型名推算（[claudeSessionWindow]），认不出的模型不显示；
     * Codex 用记录里写明的窗口；Pi 的占比由扩展上报，不在会话文件里，由调用方另取。
     */
    fun context(transcript: Path): Double? = state.context(transcript) { used, window -> contextFraction(agent, used, window) }
}

/**
 * 一家会话记录里「哪一行是一次请求、上下文怎么算」。新增智能体时在 [forAgent] 的穷举 `when` 里补一家。
 * 各家规则从原来的 `CacheLedger` / `requestOf` 原样搬来。
 */
private interface CacheRecordFormat {
    fun newState(): CacheFormatState

    /**
     * 已解析出时间的一行是不是一次请求；不是返回 null。
     * [child] 表示读的是子代理自己的记录：Claude 子代理文件里每行都标着 isSidechain，这时不能按「子代理」排除。
     */
    fun requestOf(row: JsonObject, time: Instant, child: Boolean): CacheRequest?

    /**
     * 这份记录的子代理记录文件（累计命中率连子代理一起算）。Claude 在会话目录下的 `subagents/`；
     * Codex 是按派生记录里的子线程 id（[children]）找到的另一份会话文件；Pi 没有内置子代理，freehand 的调用都在同一份日志里，两家为空。
     */
    fun subagentFiles(transcript: Path, children: Set<String>): List<Path> = emptyList()

    /** 可能有用的行的字面特征，先按它筛掉其余的行再解析。Claude、Codex、Pi 共用 [LINE_MARKERS]。 */
    val lineMarkers: List<String> get() = LINE_MARKERS

    /** 已认作请求的一行里这次的用量（账本口径）；不算对话请求（Pi 的保温请求）或没有用量时返回 null。 */
    fun countsOf(row: JsonObject): TokenCounts?

    /** 这一行的时刻。Claude、Codex、Pi 的行都带 ISO 格式的 `timestamp`。 */
    fun timeOf(row: JsonObject): Instant? = row.str("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }

    companion object {
        fun forAgent(agent: AgentType): CacheRecordFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeCacheRecordFormat
                AgentType.CODEX -> CodexCacheRecordFormat
                AgentType.PI -> PiCacheRecordFormat
                AgentType.FREEHAND -> FreehandCacheRecordFormat
            }
    }
}

/** 一本账里只属于某一家的状态；增量读续接时随 [CacheLedger.copy] 一起复制。 */
private interface CacheFormatState {
    fun copy(): CacheFormatState

    /** 本家自己消费的行（不是请求）；返回 true 表示已处理、不再当请求读。 */
    fun consume(row: JsonObject): Boolean

    /** 认出一次新请求时。 */
    fun onNewRequest()

    fun updateContext(row: JsonObject)

    /** 不为 null 时取代按请求档位推算的保留时长。 */
    fun ttlOverride(): Duration?

    /** 不为 null 时取代请求自带的来源。 */
    fun sourceOverride(): String?

    /** [fraction] 由账本传入（按这一家界面的算法算占比），本家只负责取用量与窗口。 */
    fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double?

    /** 读到的派生子代理标识（Codex 的子线程 id）；别家为空。 */
    fun children(): Set<String> = emptySet()
}

private class ClaudeCacheState : CacheFormatState {
    /** 最后一次有效请求占的 Token（不含输出）、模型、工作目录；压缩后的大小。 */
    private var contextTokens: Long? = null
    private var contextModel: String? = null
    private var contextCwd: String? = null
    private var compactedTokens: Long? = null

    override fun copy() = ClaudeCacheState().also {
        it.contextTokens = contextTokens
        it.contextModel = contextModel
        it.contextCwd = contextCwd
        it.compactedTokens = compactedTokens
    }

    override fun consume(row: JsonObject): Boolean {
        if (row.str("subtype") != "compact_boundary") return false
        row.obj("compactMetadata")?.long("postTokens")?.takeIf { it >= 0 }?.let { compactedTokens = it }
        return true
    }

    override fun onNewRequest() = Unit

    override fun updateContext(row: JsonObject) {
        val message = row.obj("message") ?: return
        val tokens = message.obj("usage")?.let(::claudeContextTokens)?.takeIf { it > 0 } ?: return
        contextTokens = tokens
        contextModel = message.str("model")
        contextCwd = row.str("cwd")
        compactedTokens = null
    }

    override fun ttlOverride(): Duration? = null

    override fun sourceOverride(): String? = null

    override fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double? {
        val tokens = compactedTokens ?: contextTokens
        val window = contextModel?.let { claudeSessionWindow(transcript, it, contextCwd) }
        return if (tokens == null || window == null) null else fraction(tokens, window)
    }
}

private class CodexCacheState : CacheFormatState {
    /** 最后一次请求那一轮的模型；读到它之前没有 `turn_context` 时为 null（按认不出的型号估）。 */
    private var lastModel: String? = null
    /** 读到这里为止这一轮的模型。 */
    private var turnModel: String? = null
    private var contextTokens: Long? = null
    private var codexWindow: Long? = null
    private var spawned: Set<String> = emptySet()

    override fun copy() = CodexCacheState().also {
        it.lastModel = lastModel
        it.turnModel = turnModel
        it.contextTokens = contextTokens
        it.codexWindow = codexWindow
        it.spawned = spawned
    }

    override fun children(): Set<String> = spawned

    override fun consume(row: JsonObject): Boolean {
        // 派生子线程的记录（0.173 起写成 CollabAgentToolCall，同 CodexUsageFormat）：记下子线程 id，累计命中率要读它们的会话文件。
        val item = row.obj("payload")?.takeIf { it.str("type") == "item_completed" }?.obj("item")
        if (item != null) {
            if (item.str("type") == "CollabAgentToolCall" && item.str("tool") == "spawn_agent") {
                item.get("receiver_thread_ids")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.filter { it.isJsonPrimitive }?.forEach { spawned = spawned + it.asString }
            }
            return true
        }
        if (row.str("type") != "turn_context") return false
        row.obj("payload")?.str("model")?.let { turnModel = it }
        return true
    }

    override fun onNewRequest() {
        lastModel = turnModel
    }

    override fun updateContext(row: JsonObject) {
        val info = row.obj("payload")?.obj("info") ?: return
        contextTokens = info.obj("last_token_usage")?.long("total_tokens")?.takeIf { it > 0 } ?: return
        // 窗口取同一条记录里写的；没写就不显示占比，不拿上一条的窗口去除这次的用量。
        codexWindow = info.long("model_context_window")?.takeIf { it > 0 }
    }

    /** Codex 的档位按模型算、不沿用。 */
    override fun ttlOverride(): Duration = openAiCacheTtl(lastModel)

    override fun sourceOverride(): String = CODEX_SOURCE_PREFIX + lastModel.orEmpty()

    override fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double? {
        val tokens = contextTokens
        val window = codexWindow
        return if (tokens == null || window == null) null else fraction(tokens, window)
    }
}

/** Pi 没有只属于它的账本状态；上下文占比由扩展上报，不在会话文件里。 */
private object PiCacheState : CacheFormatState {
    override fun copy() = this

    override fun consume(row: JsonObject): Boolean = false

    override fun onNewRequest() = Unit

    override fun updateContext(row: JsonObject) = Unit

    override fun ttlOverride(): Duration? = null

    override fun sourceOverride(): String? = null

    override fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double? = null
}

/**
 * Codex 子线程 id → 会话文件。找文件要遍历会话目录（[codexSessionFilesFrom]），小表每次读账都会问：
 * 已找到的记住；还有没找到的 id（子线程的文件可能稍晚才建）时，同一个主会话最多每 10 秒重新遍历一次。
 */
internal object CodexThreadFiles {
    private class Known(val files: MutableMap<String, Path> = mutableMapOf(), var walkedAt: Instant = Instant.EPOCH)

    private val known = object : LinkedHashMap<Path, Known>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, Known>?) = size > 64
    }
    private val RETRY: Duration = Duration.ofSeconds(10)

    fun resolve(
        transcript: Path,
        ids: Set<String>,
        now: Instant = Instant.now(),
        walk: (Path) -> Map<String, Path> = ::codexSessionFilesFrom,
    ): List<Path> {
        if (ids.isEmpty()) return emptyList()
        val entry = synchronized(known) { known.getOrPut(transcript.toAbsolutePath().normalize()) { Known() } }
        synchronized(entry) {
            if (ids.any { it !in entry.files } && Duration.between(entry.walkedAt, now) >= RETRY) {
                entry.walkedAt = now
                entry.files.putAll(walk(transcript))
            }
            return ids.mapNotNull(entry.files::get)
        }
    }
}

/** 可能有用的行（请求、Codex 每轮开头的模型、Claude 的压缩记录）的字面特征，先按它筛掉其余的行再解析。 */
private val LINE_MARKERS = listOf("\"usage\"", "\"token_count\"", "\"turn_context\"", "\"compact_boundary\"")

private const val CODEX_SOURCE_PREFIX = "openai/"

/**
 * OpenAI 缓存按模型估多久（依据项目调研 docs/research/2026-12-04-cache）：GPT-5.6 及以后走新接口，30 分钟是读价保障，
 * 按 30 分钟估；GPT-5.5 及更早走旧机制，空闲 5～10 分钟就可能清掉，按 5 分钟偏保守地估；认不出的型号也按 5 分钟。
 * 都只是估算：新型号过了 30 分钟常常还在，也可能更早失效，不做「只早不晚」的保证。
 */
internal fun openAiCacheTtl(model: String?): Duration {
    val match = model?.trim()?.lowercase()?.let(GPT_VERSION::find) ?: return PromptCacheEstimate.OTHER
    val major = match.groupValues[1].toInt()
    val minor = match.groupValues[2].takeIf(String::isNotEmpty)?.toInt() ?: 0
    return if (major > 5 || (major == 5 && minor >= 6)) PromptCacheEstimate.OPENAI else PromptCacheEstimate.OTHER
}

/** Pi 内置的 OpenAI 系厂商名（Pi 1.10 的 model-resolver）：OpenAI 接口、ChatGPT 订阅登录、Azure 上的 OpenAI。 */
private val PI_OPENAI_PROVIDERS = setOf("openai", "openai-codex", "azure")

private val GPT_VERSION = Regex("""^gpt-(\d+)(?:\.(\d+))?""")

/** 厂商：决定档位能不能沿用、默认估多久。 */
internal enum class CacheVendor { ANTHROPIC, OPENAI, OTHER }

/**
 * 一次请求：[ttl] 是这次写入明确对应的档位（没写入、记录不写档位时为 null），[fallback] 是这家的默认估值，
 * [total] 是 Codex 上报的累计用量（没有时用这次用量的完整内容）、[id] 是 Claude 的消息 id，用来认出同一次请求的多行记录。
 * [vendor] 决定档位怎么定（走 Claude 格式接口的按记录里的写入定档位，没写就 5 分钟），[source] 决定「是不是同一家」。
 */
private class CacheRequest(
    val time: Instant, val vendor: CacheVendor, val ttl: Duration?, val fallback: Duration,
    val total: String? = null, val id: String? = null,
    /**
     * 「厂商/模型」：Pi 记录里写的 provider（没写时用接口名）加模型名；Claude Code 是 anthropic 加模型名。缓存按模型分开存，
     * 换了模型旧缓存用不上，所以档位只在同一家、同一个模型之间沿用。Codex 的档位按模型算、不沿用，只记厂商。
     */
    val source: String = vendor.name.lowercase(),
) {
    /** 同一次请求的另一行：Claude 同一消息 id 分几行写，Codex 重复上报同一份累计用量。 */
    fun sameRequestAs(other: CacheRequest) =
        (id != null && id == other.id) || (total != null && total == other.total)
}

private object CodexCacheRecordFormat : CacheRecordFormat {
    override fun newState(): CacheFormatState = CodexCacheState()

    override val lineMarkers: List<String> = LINE_MARKERS + "\"spawn_agent\""

    override fun subagentFiles(transcript: Path, children: Set<String>): List<Path> = CodexThreadFiles.resolve(transcript, children)

    /** Codex 的 `input_tokens` 已含缓存读取与写入，减掉才是没命中的部分（同 [CodexTokenParser]）。 */
    override fun countsOf(row: JsonObject): TokenCounts? {
        val last = row.obj("payload")?.obj("info")?.obj("last_token_usage") ?: return null
        val cached = last.long("cached_input_tokens") ?: 0
        val written = last.long("cache_write_input_tokens") ?: 0
        return TokenCounts(((last.long("input_tokens") ?: 0) - cached - written).coerceAtLeast(0), last.long("output_tokens") ?: 0, written, cached)
    }

    override fun requestOf(row: JsonObject, time: Instant, child: Boolean): CacheRequest? {
        val payload = row.obj("payload") ?: return null
        if (row.str("type") != "event_msg" || payload.str("type") != "token_count") return null
        val info = payload.obj("info") ?: return null
        if ((info.obj("last_token_usage")?.long("total_tokens") ?: 0) <= 0) return null
        // 认重复上报靠累计用量；有的记录没有累计用量，退一步用这次用量的完整内容（重复上报时一字不差）。
        val identity = info.obj("total_token_usage")?.long("total_tokens")?.toString() ?: info.obj("last_token_usage")?.toString()
        return CacheRequest(time, CacheVendor.OPENAI, null, PromptCacheEstimate.OPENAI, identity)
    }
}

private object ClaudeCacheRecordFormat : CacheRecordFormat {
    override fun newState(): CacheFormatState = ClaudeCacheState()

    override fun subagentFiles(transcript: Path, children: Set<String>): List<Path> = claudeSubagentTranscripts(transcript)

    override fun countsOf(row: JsonObject): TokenCounts? {
        val usage = row.obj("message")?.obj("usage") ?: return null
        return TokenCounts(
            usage.long("input_tokens") ?: 0, usage.long("output_tokens") ?: 0,
            usage.long("cache_creation_input_tokens") ?: 0, usage.long("cache_read_input_tokens") ?: 0,
        )
    }

    override fun requestOf(row: JsonObject, time: Instant, child: Boolean): CacheRequest? {
        if (row.str("type") != "assistant" || (!child && row.get("isSidechain")?.toString() == "true")) return null
        val message = row.obj("message") ?: return null
        if (message.str("model") == "<synthetic>") return null
        val usage = message.obj("usage") ?: return null
        if (usage.sum("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens") <= 0) return null
        val creation = usage.obj("cache_creation")
        // 同一次请求两档都写了时按较短的 5 分钟算：对话尾部通常在 5 分钟档，按 1 小时会把到期估晚。
        val ttl = when {
            (creation?.long("ephemeral_5m_input_tokens") ?: 0) > 0 -> PromptCacheEstimate.CLAUDE_DEFAULT
            (creation?.long("ephemeral_1h_input_tokens") ?: 0) > 0 -> PromptCacheEstimate.CLAUDE_LONG
            else -> null
        }
        return CacheRequest(time, CacheVendor.ANTHROPIC, ttl, PromptCacheEstimate.CLAUDE_DEFAULT, id = message.str("id"),
            source = "anthropic/" + message.str("model").orEmpty())
    }
}

private object PiCacheRecordFormat : CacheRecordFormat {
    override fun newState(): CacheFormatState = PiCacheState

    override fun countsOf(row: JsonObject): TokenCounts? {
        if (row.str("type") != "message") return null
        val usage = row.obj("message")?.obj("usage") ?: return null
        return TokenCounts(usage.long("input") ?: 0, usage.long("output") ?: 0, usage.long("cacheWrite") ?: 0, usage.long("cacheRead") ?: 0)
    }

    override fun requestOf(row: JsonObject, time: Instant, child: Boolean): CacheRequest? {
        // 两种行算请求：对话里的模型回复，以及 Pi 空闲时自动发的保温请求（`type:usage, kind:cache_warm`，
        // 重放原对话、只读缓存，会把缓存续上；Pi 默认开着，Claude 缓存最多续到原请求后 30 分钟）。
        // 压缩、分支摘要等其他 usage 用的是另一份内容，不续主对话的缓存，不算。
        val warm = row.str("type") == "usage" && row.str("kind") == "cache_warm"
        val message = if (warm) row else row.takeIf { it.str("type") == "message" }?.obj("message")
            ?.takeIf { it.str("role") == "assistant" } ?: return null
        val usage = message.obj("usage") ?: return null
        if (usage.sum("input", "output", "cacheRead", "cacheWrite") <= 0) return null
        val provider = message.str("provider").orEmpty()
        val api = message.str("api").orEmpty()
        // 回复自带的 timestamp 是请求开始时记下的（毫秒数，个别版本是 ISO 时间）；外层的写入时间要等回复写完。
        // 保温请求只输出一个 Token，写入时间就是请求时间。
        val started = if (warm) time else message.long("timestamp")?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
            ?: message.str("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: time
        return when {
            // 走 Claude 格式的接口时档位写在记录里，没写就按 5 分钟，偏保守，所以按接口格式定档位；
            // 但「是不是同一家」按厂商名（source），兼容 Claude 接口的第三方模型不沿用 Claude 的档位。
            provider == "anthropic" || api == "anthropic-messages" -> {
                // Pi 把写进 1 小时档的数量记作 cacheWrite1h（包含在 cacheWrite 里）。
                // 写入里有不在 1 小时档的部分就按 5 分钟算（同 Claude Code：两档都写时取较短的）。
                val written = usage.long("cacheWrite") ?: 0
                val longWritten = usage.long("cacheWrite1h") ?: 0
                val ttl = when {
                    written > longWritten -> PromptCacheEstimate.CLAUDE_DEFAULT
                    longWritten > 0 -> PromptCacheEstimate.CLAUDE_LONG
                    else -> null
                }
                CacheRequest(started, CacheVendor.ANTHROPIC, ttl, PromptCacheEstimate.CLAUDE_DEFAULT, id = row.str("id"),
                    source = provider.ifEmpty { api } + "/" + message.str("model").orEmpty())
            }
            // 30 分钟只对 OpenAI 自家成立：只认 Pi 内置的 OpenAI 厂商名（完全一致），自定义的第三方厂商
            // 即使名字带 openai、模型名像 gpt-5.6，也按「其他」估 5 分钟。Azure 的部署名可能是自定义的，仍按模型名判断。
            provider in PI_OPENAI_PROVIDERS ->
                CacheRequest(started, CacheVendor.OPENAI, null, openAiCacheTtl(message.str("model")), id = row.str("id"),
                    source = provider + "/" + message.str("model").orEmpty())
            else -> CacheRequest(started, CacheVendor.OTHER, null, PromptCacheEstimate.OTHER, id = row.str("id"),
                source = provider.ifEmpty { api } + "/" + message.str("model").orEmpty())
        }
    }
}

/**
 * freehand：每条 `model_call` 是一次请求，时刻是记录的 `ts`（秒）。行里不写厂商，按模型名定：`claude-*` 走 Anthropic
 * （freehand 打的是不带档位的 `ephemeral` 缓存标记，即 5 分钟，它自己在第 240 秒续），`gpt-*` 按 OpenAI 的模型估，其余按 5 分钟。
 * 它自己在长命令期间续缓存（`cache_keepalive`）的行不写模型，这里不算请求：长命令期间倒计时可能比实际先到期（偏保守）。
 * 上下文占比：最后一次请求的输入（已含缓存部分）÷ 会话配置里的窗口。
 */
private object FreehandCacheRecordFormat : CacheRecordFormat {
    override fun newState(): CacheFormatState = FreehandCacheState()

    /** freehand 的 `input_tokens` 已含缓存读取与写入，减掉才是没命中的部分（同 [freehandTokenRecord]）。 */
    override fun countsOf(row: JsonObject): TokenCounts? {
        val cached = row.long("cached_tokens") ?: 0
        val written = row.long("cache_write_tokens") ?: 0
        return TokenCounts(((row.long("input_tokens") ?: 0) - cached - written).coerceAtLeast(0), row.long("output_tokens") ?: 0, written, cached)
    }

    override val lineMarkers: List<String> = listOf("\"model_call\"", "\"transcript_edit\"", "\"compaction\"")

    override fun timeOf(row: JsonObject): Instant? = freehandTimestamp(row)

    override fun requestOf(row: JsonObject, time: Instant, child: Boolean): CacheRequest? {
        if (row.str("kind") != "model_call") return null
        if (row.sum("input_tokens", "output_tokens") <= 0) return null
        val model = row.str("model").orEmpty()
        val id = "${row.get("ts")}:${row.get("request")}"
        return when {
            model.startsWith("claude") -> {
                val written = row.long("cache_write_tokens") ?: 0
                CacheRequest(time, CacheVendor.ANTHROPIC, PromptCacheEstimate.CLAUDE_DEFAULT.takeIf { written > 0 },
                    PromptCacheEstimate.CLAUDE_DEFAULT, id = id, source = "anthropic/$model")
            }
            model.startsWith("gpt") ->
                CacheRequest(time, CacheVendor.OPENAI, null, openAiCacheTtl(model), id = id, source = "openai/$model")
            else -> CacheRequest(time, CacheVendor.OTHER, null, PromptCacheEstimate.OTHER, id = id, source = "other/$model")
        }
    }
}

private class FreehandCacheState(private var contextTokens: Long? = null) : CacheFormatState {
    override fun copy() = FreehandCacheState(contextTokens)

    override fun consume(row: JsonObject): Boolean {
        if (row.str("kind") == "model_call") return false
        updateContext(row)
        return true
    }

    override fun onNewRequest() = Unit

    override fun updateContext(row: JsonObject) {
        freehandContextTokens(row)?.let { contextTokens = it }
    }

    override fun ttlOverride(): Duration? = null

    override fun sourceOverride(): String? = null

    override fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double? {
        val used = contextTokens ?: return null
        val window = freehandContextWindow(transcript) ?: return null
        return fraction(used, window)
    }
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.long(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
private fun JsonObject.sum(vararg keys: String) = keys.sumOf { long(it) ?: 0 }
