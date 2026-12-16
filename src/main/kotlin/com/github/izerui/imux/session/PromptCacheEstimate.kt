package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * 估算的上下文缓存（prompt cache）失效时刻：主对话最后一次模型请求的时间 + 保留时长。
 *
 * 三个 CLI 的会话记录都没有「几点失效」，只能估：
 * - Claude（Claude Code，以及 Pi 走 Anthropic 时）：记录里写明新存的内容进了 5 分钟档还是 1 小时档，
 *   取最近一次有写入的那档；只读不写的请求沿用前一次的档位，找不到就按官方默认的 5 分钟。
 * - OpenAI（Codex，以及 Pi 走 OpenAI 时）：记录里只有复用、写入了多少，没有档位；按这一轮的模型估（[openAiCacheTtl]）：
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
    /** 这次请求是哪家、哪个模型的（见 [CacheRequest.source]）。档位只在同一家、同一个模型之间沿用。 */
    val source: String? = null,
    /**
     * 档位是不是已经确定：从写入记录里看到了，或往前找时碰到别家的请求（中间换过厂商，更早的写入接不上）。
     * false 表示读到的范围里既没看到写入、也没碰到换厂商，用的是这家的默认值，有更早的同一家写入时应沿用它。
     */
    val tierKnown: Boolean = true,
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
 * 从会话文件尾部估算；读不到、没有请求记录时返回 null。只读尾部，不整文件扫描。
 * 末尾这一段若还不足以判断（同一次请求更早的几行、Codex 第一次上报、之前写入的档位可能在这段之外），
 * 就把读取范围往前加倍再看，直到看全或到上限；到上限仍看不全时，用读到的最大范围里的结果。
 */
internal fun readPromptCacheEstimate(agent: AgentType, transcript: Path): PromptCacheEstimate? = readPromptCacheScan(agent, transcript)?.estimate

/** 同 [readPromptCacheEstimate]，另外报告看全了没有（[EstimateScan.complete]）：没看全时调用方应再用 [readSince] 查证。 */
internal fun readPromptCacheScan(agent: AgentType, transcript: Path): EstimateScan? {
    var partial: EstimateScan? = null
    // Codex 每一轮的模型记在那一轮开头，长回合会离文件末尾很远（超过尾部读取的上限），单独记下换模型的时间线。
    val codexModels = if (agent == AgentType.CODEX) CodexTurnModels.timeline(transcript) else null
    return scanTail(transcript) { lines ->
        val scan = scanEstimate(agent, lines, codexModels)
        if (scan != null) partial = scan
        scan?.takeIf { it.complete }
    } ?: partial
}

/**
 * 给只读一次的地方（会话信息弹窗）用：先读尾部，读不到或没看全（同一次请求最早的那行、档位、重复上报的原记录在尾部之外）
 * 就把整个文件从头查一遍，结果与终端图标组的小表一致；从头查失败时返回 null（不显示），不用没看全的尾部结果。
 */
internal fun readPromptCacheEstimateThorough(
    agent: AgentType,
    transcript: Path,
    /** 从头查的那一步；测试里换成会失败的，验证失败时不退回尾部结果。 */
    fullScan: (AgentType, Path) -> SinceRead? = { a, t -> readSince(a, t, 0L) },
): PromptCacheEstimate? {
    val scan = readPromptCacheScan(agent, transcript)
    if (scan != null && scan.complete) return scan.estimate
    // 只用从头查的结果；查不成（读文件出错）就不显示，不退回没看全的尾部结果（末尾只有一次重复上报时会从它的时间重新倒数，
    // 和终端图标组保持原样的做法对不上）。点刷新会再读。
    return fullScan(agent, transcript)?.estimate
}

/**
 * [readSince] 的结果：新写进来的那一段里最后一次请求的估算和占比（没有新请求时都为空）、读到的位置，
 * 以及这一段里有没有压缩上下文的记录（[compacted]：有的话即使没有新请求，占比也已经变了）。
 */
internal class SinceRead(
    val estimate: PromptCacheEstimate?,
    val context: Double?,
    val scannedTo: Long,
    val compacted: Boolean = false,
    /** 结果靠得住：Codex 找到了这次请求那一轮的模型。false 时先按保守的值显示，调用方应稍后补读。 */
    val certain: Boolean = true,
    /** 这次是从文件开头查的：整份文件都看过了，不确定也不会因为再查一遍而变确定。 */
    val fromStart: Boolean = false,
)

/**
 * 只读 [from] 之后新写进来的那一段，找有没有新请求（和上次 [previous] 是同一次请求的不算；看不出档位时沿用上次同一家的）。用在尾部读不到请求时（一大段工具输出把用量挤出了尾部的读取范围）：
 * 末尾读不到并不能证明期间没有新请求（标签在后台时没在读），要把这一段从头查一遍才知道。只留下可能是请求的行，内存有上限。
 */
internal fun readSince(
    agent: AgentType,
    transcript: Path,
    from: Long,
    previous: PromptCacheEstimate? = null,
    /** 整份文件的 Codex 模型时间线；测试里换成读不到的，验证这时靠这一段里记下的模型。 */
    codexTimeline: (Path) -> CodexModelTimeline? = { CodexTurnModels.timeline(it) },
): SinceRead? {
    val size = runCatching { java.nio.file.Files.size(transcript) }.getOrNull() ?: return null
    if (from >= size) return SinceRead(null, null, from)
    var compacted = false
    val kept = ArrayDeque<String>()
    // 只留最后 [SINCE_LINES] 条候选记录（内存有上限），档位和换厂商却不能靠它们：一边扫一边记。
    // runSource / runTier：最近一段连续同一家的请求，以及这一段里最近一次写入的档位（换了家就清空）；
    // sources：这一段里出现过的厂商（看有没有换过）。
    var runSource: String? = null
    var runTier: Duration? = null
    val sources = mutableSetOf<String>()
    // Codex 每一轮开头的模型也一边扫一边记（只记换模型的时间点）：模型时间线读不到、这一轮的模型记录又在尾部之外时靠它。
    val turnChanges = mutableListOf<Pair<Instant, String>>()
    val end = runCatching {
        forEachCompleteLine(transcript, from, size) { line ->
            if ("\"compact_boundary\"" in line) compacted = true
            if (agent == AgentType.CODEX && "\"turn_context\"" in line) codexTurn(line)?.let { turn ->
                if (turnChanges.lastOrNull()?.second != turn.second) turnChanges += turn
            }
            if (REQUEST_MARKERS.any { it in line }) {
                val request = requestOf(agent, line)
                // 只留真正算请求的记录和压缩记录：没有用量的事件（Codex 的 `info: null`、全零的失败回复）再多，也挤不掉真正的请求。
                if (request != null || "\"compact_boundary\"" in line) {
                    kept.addLast(line)
                    if (kept.size > SINCE_LINES) kept.removeFirst()
                }
                if (request != null) {
                    sources += request.source
                    if (request.source != runSource) {
                        runSource = request.source
                        runTier = null
                    }
                    if (request.ttl != null) runTier = request.ttl
                }
            }
        }
    }.getOrNull() ?: return null
    val lines = kept.toList()
    // Codex 的模型：先用整份文件的时间线；读不到就只用这一段里记下的。不拿上次请求的模型去补这一段之前的空白——
    // 换模型的记录可能早在上次读时就读过了、只是新请求还没回来，补上就会沿用旧模型。找不到就标成不确定（见下）。
    val timeline = if (agent != AgentType.CODEX) null else codexTimeline(transcript) ?: CodexModelTimeline(turnChanges)
    // 和上次读到的是同一次请求（Codex 隔几分钟重复上报同一份用量、Claude 同一条回复的后几行）就不算新请求，
    // 不管上次的结果确不确定：是不是同一次请求看身份，跟知不知道模型无关。重复上报可能落在已经换了模型的新一轮里，
    // 当成新请求会按它的时间和新模型重新起算，已经到期的缓存又显示还剩半小时。
    val scanned = scanEstimate(agent, lines, timeline)?.estimate
    val sameRequest = scanned != null && previous?.requestKey != null && scanned.requestKey == previous.requestKey
    // 同一次请求、上次没找到模型（Codex）：只补模型，按「那次请求原来的时间」查，不用重复上报的时间；还是找不到就原样交回，仍算不确定。
    val resolved = previous?.takeIf { sameRequest && agent == AgentType.CODEX && codexModelOf(it) == null }?.let { old ->
        timeline?.modelAt(old.lastRequest)?.let { model -> old.copy(ttl = openAiCacheTtl(model), source = CODEX_SOURCE_PREFIX + model) } ?: old
    }
    val found = scanned?.takeIf { !sameRequest }
    // 新请求在留下的那些记录里看不出档位时：先用一边扫一边记下的——这一段里同一家最近一次写入的档位；
    // 这一段里换过厂商而之后没再写入，就是这家的默认值；整段都是同一家、也没写入，才沿用上次同一家的档位。
    val estimate = resolved ?: found?.let {
        when {
            it.tierKnown -> it
            runSource == it.source && runTier != null -> it.copy(ttl = runTier!!, tierKnown = true)
            sources.any { source -> source != it.source } -> it.copy(tierKnown = true)
            previous != null && previous.tierKnown && previous.source == it.source -> it.copy(ttl = previous.ttl, tierKnown = true)
            else -> it
        }
    }
    val context = estimate?.let { contextFractionIn(agent, transcript, lines)?.takeIf { it >= 0 } }
    val certain = agent != AgentType.CODEX || estimate == null || codexModelOf(estimate) != null
    return SinceRead(estimate, context, end, compacted, certain, fromStart = from <= 0L)
}

private val REQUEST_MARKERS = listOf("\"usage\"", "\"token_count\"", "\"compact_boundary\"")
private const val SINCE_LINES = 400

/**
 * 从若干完整的记录行里找主对话最后一次请求。行按文件顺序给出。
 * 档位只沿用同一家厂商之前的写入：Pi 同一会话里可以从 Claude 换到 OpenAI，
 * 往前翻到别家的记录就停，不把 Claude 的 5 分钟或 1 小时档套到 OpenAI 的请求上。
 * 同一批行里找不到写入记录时用这家的默认估值。
 *
 * 不算作请求的：用量全为零的回复（Pi 请求失败、中断时照样写一条带 usage 的消息，Claude 偶尔也有），
 * 没有证据说明缓存被刷新；Codex 有时隔几分钟重复上报同一份累计用量，连续相同的几条按最早那条的时间算。
 *
 * 计时起点尽量贴近请求发出的时刻，而不是回复写完的时刻（长回复能差好几分钟）：
 * Pi 用消息自带的 timestamp（请求开始时记下）；Claude Code 一条回复分几行写，取同一消息 id 最早那行；
 * Codex 只有回复结束后的用量记录，本机统计与发出请求的时刻差距几乎都在 1 分钟内，直接用它。
 */
internal fun promptCacheEstimate(agent: AgentType, lines: List<String>): PromptCacheEstimate? = scanEstimate(agent, lines)?.estimate

/** 一段行里的估算；[complete] 为 false 表示判断要用到这段之前的行（同一次请求的更早几行、之前写入的档位）。 */
internal class EstimateScan(val estimate: PromptCacheEstimate, val complete: Boolean)

internal fun scanEstimate(agent: AgentType, lines: List<String>, codexModels: CodexModelTimeline? = null): EstimateScan? {
    var latest: CacheRequest? = null
    var ttl: Duration? = null
    // 先把属于最后一次请求的几行都并进来（取最早的时间），再往前找档位。
    var grouping = true
    var complete = false
    var vendorSwitched = false
    // Codex 的用量记录里没有模型名，模型写在每一轮开头的设置记录（turn_context）里。有时间线就按最后一次请求的时间查
    // （新一轮刚开始、还没有用量时，最后一次请求属于上一轮，用上一轮的模型），否则在这段里从最后一次请求往前找。
    // 没有时间线时在这段里找：碰到一轮开头的模型记录先记下、不立刻停——同一次请求的更早几行（例如重复上报的原记录）
    // 可能还在更前面的一轮里；每并进一条更早的行，之前记下的就作废（那一轮开头在这行之后），最后取紧挨在最早那行之前的那一轮。
    var codexModel: String? = null
    for (line in lines.asReversed()) {
        if (agent == AgentType.CODEX && latest != null && codexModels == null && "\"turn_context\"" in line) {
            if (codexModel == null) codexModel = codexTurnModel(line)
            if (!grouping && codexModel != null) {
                complete = true
                break
            }
            continue
        }
        if (agent == AgentType.CODEX && !grouping) continue
        val request = requestOf(agent, line) ?: continue
        val first = latest
        if (first == null) {
            latest = request
            ttl = request.ttl
            continue
        }
        if (grouping && request.sameRequestAs(first)) {
            latest = request
            if (ttl == null) ttl = request.ttl
            if (agent == AgentType.CODEX && codexModels == null) codexModel = null
            continue
        }
        grouping = false
        // Codex：最后一次请求的几行已看全。模型已知（有时间线，或在它和最早那行之间已找到这一轮的模型）就到此为止，
        // 否则接着只往前找这一轮的模型名（上面）。
        if (agent == AgentType.CODEX) {
            if (codexModels != null || codexModel != null) {
                complete = true
                break
            }
            continue
        }
        // 走到了更早的另一次请求：最后一次请求的几行都已看全。档位已定、换了厂商、或这家记录里本来没有档位，就到此为止。
        // 「同一家」按厂商名加模型名认（[CacheRequest.source]），不按接口格式：兼容 Claude 接口的第三方模型和 Claude 不是一家，
        // 换了模型也算换了（缓存按模型分开存）。
        if (ttl != null || request.source != first.source || first.vendor != CacheVendor.ANTHROPIC) {
            // 往前找档位时碰到别家或别的模型的请求：这次请求之前换过，更早的写入接不上了，档位就是这家的默认值（已确定，不再沿用）。
            if (ttl == null && request.source != first.source) vendorSwitched = true
            complete = true
            break
        }
        ttl = request.ttl
        if (ttl != null) {
            complete = true
            break
        }
    }
    val request = latest ?: return null
    if (codexModels != null) codexModel = codexModels.modelAt(request.time)
    val fallback = if (agent == AgentType.CODEX) openAiCacheTtl(codexModel) else request.fallback
    val tierKnown = ttl != null || vendorSwitched || agent == AgentType.CODEX || request.vendor != CacheVendor.ANTHROPIC
    // Codex 的估算记下当时用的模型（找不到就空着），接着读时能用上，也能看出这次是不是按「认不出」估的。
    val source = if (agent == AgentType.CODEX) CODEX_SOURCE_PREFIX + codexModel.orEmpty() else request.source
    // Codex 找不到这次请求那一轮的模型：按认不出的 5 分钟估，标成没看全，交给查证。
    if (agent == AgentType.CODEX && codexModel == null) complete = false
    return EstimateScan(PromptCacheEstimate(request.time, ttl ?: fallback, request.id ?: request.total, source, tierKnown), complete)
}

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

/** Codex 会话里换模型的时间线：每次换模型记一笔（这一轮开头的时间 → 模型）。 */
internal class CodexModelTimeline(private val changes: List<Pair<Instant, String>>) {
    /** 这个时刻用的模型：时刻之前（含）最后一次换上的；比第一轮还早时没有。 */
    fun modelAt(time: Instant): String? = changes.lastOrNull { !it.first.isAfter(time) }?.second
}

/**
 * 每个 Codex 会话文件换模型的时间线。第一次从头扫一遍，之后只读新写进来的部分，文件再长也找得到，
 * 也不用每秒重读整个文件。文件变短（被截断、换了内容）时从头再扫。只认完整的行，半行留到下次再读。
 */
internal object CodexTurnModels {
    private class Memo(val scanned: Long, val changes: List<Pair<Instant, String>>)

    private val memos = java.util.concurrent.ConcurrentHashMap<Path, Memo>()

    /**
     * 这个文件的换模型时间线；读不了（取不到大小、读新增部分出错）时返回 null，表示「不知道」，下次从上次读到的地方接着读。
     * 不返回读失败前的旧时间线：新的一轮可能刚换了模型，用旧的会按旧模型的时长算，还被当成看全了、不再补读。
     * 返回 null 时，估算退回在尾部找这一轮的模型记录，找不到就算没看全，交给查证和补读。[readTurns] 只在测试里替换。
     */
    fun timeline(
        file: Path,
        readTurns: (Path, Long, Long, List<Pair<Instant, String>>) -> Pair<List<Pair<Instant, String>>, Long> = ::scanTurns,
    ): CodexModelTimeline? {
        val size = runCatching { java.nio.file.Files.size(file) }.getOrNull() ?: return null
        val memo = memos[file]?.takeIf { it.scanned <= size }
        val known = memo?.changes.orEmpty()
        val from = memo?.scanned ?: 0L
        if (from == size) return CodexModelTimeline(known)
        val (changes, scannedTo) = runCatching { readTurns(file, from, size, known) }.getOrNull() ?: return null
        memos[file] = Memo(scannedTo, changes)
        return CodexModelTimeline(changes)
    }

    /** 从 [from] 读到 [size]，在 [known] 后面接上新的换模型记录，并返回读完的最后一个完整行之后的位置。 */
    private fun scanTurns(file: Path, from: Long, size: Long, known: List<Pair<Instant, String>>): Pair<List<Pair<Instant, String>>, Long> {
        val changes = known.toMutableList()
        val end = forEachCompleteLine(file, from, size) { text ->
            if ("\"turn_context\"" in text) codexTurn(text)?.let { turn ->
                if (changes.lastOrNull()?.second != turn.second) changes += turn
            }
        }
        return changes to end
    }
}

/** Codex 估算记下的模型（见 scanEstimate 里的 source）；没记下或不是 Codex 的估算返回 null。 */
internal fun codexModelOf(estimate: PromptCacheEstimate?): String? =
    estimate?.source?.takeIf { it.startsWith(CODEX_SOURCE_PREFIX) }?.removePrefix(CODEX_SOURCE_PREFIX)?.takeIf(String::isNotEmpty)

private const val CODEX_SOURCE_PREFIX = "openai/"

/** Codex 每轮开头的设置记录：时间和模型名。 */
private fun codexTurn(line: String): Pair<Instant, String>? {
    val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return null
    if (row.str("type") != "turn_context") return null
    val time = row.str("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val model = row.obj("payload")?.str("model") ?: return null
    return time to model
}

/** Codex 每轮开头的设置记录里写的模型名。 */
private fun codexTurnModel(line: String): String? {
    val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return null
    if (row.str("type") != "turn_context") return null
    return row.obj("payload")?.str("model")
}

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

private fun requestOf(agent: AgentType, line: String): CacheRequest? {
    // 先按字面筛掉大段工具输出，再解析 JSON。
    val marker = if (agent == AgentType.CODEX) "\"token_count\"" else "\"usage\""
    if (marker !in line) return null
    val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return null
    val time = row.str("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return when (agent) {
        AgentType.CODEX -> {
            val payload = row.obj("payload") ?: return null
            if (row.str("type") != "event_msg" || payload.str("type") != "token_count") return null
            val info = payload.obj("info") ?: return null
            if ((info.obj("last_token_usage")?.long("total_tokens") ?: 0) <= 0) return null
            // 认重复上报靠累计用量；有的记录没有累计用量，退一步用这次用量的完整内容（重复上报时一字不差）。
            val identity = info.obj("total_token_usage")?.long("total_tokens")?.toString() ?: info.obj("last_token_usage")?.toString()
            CacheRequest(time, CacheVendor.OPENAI, null, PromptCacheEstimate.OPENAI, identity)
        }
        AgentType.CLAUDE -> {
            if (row.str("type") != "assistant" || row.get("isSidechain")?.toString() == "true") return null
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
            CacheRequest(time, CacheVendor.ANTHROPIC, ttl, PromptCacheEstimate.CLAUDE_DEFAULT, id = message.str("id"),
                source = "anthropic/" + message.str("model").orEmpty())
        }
        AgentType.PI -> {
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
            when {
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
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.long(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
private fun JsonObject.sum(vararg keys: String) = keys.sumOf { long(it) ?: 0 }
