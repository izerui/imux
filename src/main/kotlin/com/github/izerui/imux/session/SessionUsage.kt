package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

internal data class SessionUsage(
    val total: Long? = null,
    val last: Long? = null,
    val window: Long? = null,
    val model: String? = null,
    val skills: List<String> = emptyList(),
    val skillLocations: Map<String, String> = emptyMap(),
    val skillsReported: Boolean = false,
    val skillDescriptions: Map<String, String> = emptyMap(),
    /** 本会话主线里每个 MCP 服务被调用的次数；null 表示还没读到会话记录。 */
    val mcpCalls: Map<String, Int>? = null,
    /**
     * 子代理里每个 MCP 服务被调用的次数，与主线分开记。Claude 读会话目录下的子代理记录，
     * Codex 顺着派生记录找子线程的会话文件；Pi 没有内置子代理（示例扩展另起 pi 进程，记录与本会话无关联），不统计。
     */
    val subagentMcpCalls: Map<String, Int> = emptyMap(),
    /** Codex 本会话派生出的子线程 id，用来找它们的会话文件；不显示。 */
    val subagentThreadIds: Set<String> = emptySet(),
    /** 未读到记录时为 null；MCP 工具统一记为 mcp__服务__工具。 */
    val toolCalls: Map<String, Int>? = null,
    val subagentToolCalls: Map<String, Int> = emptyMap(),
    /** 只认 Claude 的显式 Skill 调用；Pi、Codex 的技能清单和文件读取不能证明调用，返回 null。 */
    val skillCalls: Map<String, Int>? = null,
    val subagentSkillCalls: Map<String, Int> = emptyMap(),
    /** 最近一次有效请求所在的工作目录（Claude 查项目自己的 `.claude/` 配置用）；不显示。 */
    val requestCwd: String? = null,
    /** 估算的上下文缓存失效时刻；没读到请求记录时为 null。由 [readPromptCacheEstimate] 另读文件填入。 */
    val cache: PromptCacheEstimate? = null,
    /** 整个会话（含子代理）累计的缓存命中拆分（与 [cache] 同一次读账本）；拿不到时为 null。 */
    val sessionCacheHit: CacheHit? = null,
    val provider: String? = null,
    val catalogProvider: String? = null,
    val windowSource: WindowSource? = null,
    val entryId: String? = null,
)

internal fun SessionUsage.resolveWindow(
    format: UsageFormat, transcript: Path, track: (Path) -> Unit = {},
    lookup: (String?, String) -> WindowLimit? = WindowCatalog::lookup,
    modelEnv: Map<String, String>? = null,
): SessionUsage {
    if (window != null) return this
    val local = format.withSessionWindow(this, transcript, track, modelEnv)
    if (local.window != null) return local.copy(windowSource = local.windowSource ?: WindowSource.CONFIG)
    val name = local.model ?: return local
    if (local.last == null) return local
    val limit = lookup(local.catalogProvider ?: local.provider, name)
        ?: claudeContextWindow(name)?.let { WindowLimit(it, WindowSource.INFERRED) }
        ?: return local
    return local.copy(window = limit.size, windowSource = limit.source)
}

internal data class ContextReading(
    val used: Long?, val window: Long?, val fraction: Double?, val source: WindowSource? = null, val entryId: String? = null,
) {
    val estimated get() = source?.estimated == true

    fun withReport(report: PiSessionReport?): ContextReading {
        if (report == null || !report.hasContext) return this
        if (entryId != report.messageId || (entryId == null && used != null)) return this
        val tokens = report.contextTokens ?: used
        val percent = report.contextPercent?.takeIf { it >= 0 }
        val limit = report.contextWindow ?: window.takeUnless { estimated && percent != null }
        val ratio = percent?.div(100.0) ?: if (tokens != null && limit != null) plainContextFraction(tokens, limit) else null
        return copy(used = tokens, window = limit, fraction = ratio,
            source = if (report.contextWindow != null || percent != null) WindowSource.REPORTED else source)
    }
}

internal fun SessionUsage.reading(agent: AgentType) = ContextReading(
    last, window, window?.let { size -> last?.let { contextFraction(agent, it, size) } },
    windowSource ?: WindowSource.REPORTED.takeIf { window != null }, entryId,
)

/**
 * 从工具名里认出 MCP 服务名。三个 CLI 的写法：
 * Claude、Pi 的工具名是 `mcp__服务__工具`；Codex 把 `mcp__服务` 单独放在 namespace 里，工具名不带前缀。
 */
internal fun mcpServerOf(name: String?, namespace: String? = null): String? {
    namespace?.takeIf { it.startsWith(MCP_PREFIX) }?.let { return it.removePrefix(MCP_PREFIX).takeIf(String::isNotEmpty)?.let(::canonicalServer) }
    val rest = name?.takeIf { it.startsWith(MCP_PREFIX) }?.removePrefix(MCP_PREFIX) ?: return null
    return rest.substringBefore("__").takeIf { it.isNotEmpty() && it != rest }?.let(::canonicalServer)
}

/**
 * Claude 和 Codex 把 IDEA MCP 登记成两份（常用的 `idea`、其余的 `idea_more`，见 [com.github.izerui.imux.model.IDEA_MORE_SERVER]），
 * 对用户都是同一个 IDE 服务：调用次数、工具名都记在 `idea` 名下，会话信息里那一行才算得全、对得上 IDE 的工具清单。
 */
private fun canonicalServer(server: String): String =
    if (server == com.github.izerui.imux.model.IDEA_MORE_SERVER) "idea" else server

private fun canonicalToolName(name: String): String =
    "$MCP_PREFIX${com.github.izerui.imux.model.IDEA_MORE_SERVER}__".let { more ->
        if (name.startsWith(more)) "${MCP_PREFIX}idea__" + name.removePrefix(more) else name
    }

private const val MCP_PREFIX = "mcp__"

/**
 * 终端右上角图标组用的上下文占比（0～1），拿不到返回 null。和缓存倒计时同一本账（[CacheLedgers]），口径与会话信息弹窗一致：
 * 只取文件读数，Pi 对应请求的扩展上报由界面另行合并。
 */
internal fun readContextFraction(agent: AgentType, transcript: Path): Double? = CacheLedgers.read(agent, transcript)?.context

/** Claude 一次请求消耗的 Token：输入、读缓存、写缓存加输出，用来累计总用量。四项都没有时返回 null。 */
private fun claudeRequestTokens(usage: JsonObject): Long? =
    listOf("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
        .mapNotNull(usage::number).takeIf { it.isNotEmpty() }?.sum()

/**
 * Claude 一次请求占用的上下文：输入、读缓存、写缓存，不含这次的输出。与 Claude Code 自己算上下文占比的口径一致
 * （本机 41 个会话与它交给状态栏的数字核对过）。三项都没有时返回 null。
 */
internal fun claudeContextTokens(usage: JsonObject): Long? =
    listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
        .mapNotNull(usage::number).takeIf { it.isNotEmpty() }?.sum()

/**
 * 「最近一次请求占的上下文 ÷ 窗口」，按各 CLI 自己界面上的算法，显示的数字才和 CLI 里看到的一致：
 * Codex 先从两边各扣掉固定的 1.2 万 Token（系统提示和工具说明，一直占着、用户管不了；Codex 源码 BASELINE_TOKENS），
 * 并从它界面上四舍五入后的「还剩 X%」反推，两边显示的数字加起来正好 100；Claude Code 直接相除。窗口不足 1.2 万时（不正常的数据）直接相除。
 */
internal fun contextFraction(agent: AgentType, used: Long, window: Long): Double? {
    if (window <= 0) return null
    return UsageFormat.forAgent(agent).contextFraction(used, window)
}

/** 直接相除（Claude Code 界面的算法，也是别家的默认）。 */
internal fun plainContextFraction(used: Long, window: Long): Double = used.toDouble() / window

/**
 * Codex 界面上显示的「还剩 X%」，逐步照 Codex 源码 `percent_of_context_window_remaining` 算：
 * 先算剩余 Token（整数），再「剩余 ÷ 有效窗口 × 100」，最后四舍五入（Rust 的 round：.5 一律进位）。
 * 运算顺序不能换：换成「1 − 已用比例」在浮点上会差一点点，卡在 .5 时就舍入到另一边。
 */
internal fun codexRemainingPercent(used: Long, window: Long): Long {
    val effective = window - CODEX_BASELINE_TOKENS
    if (effective <= 0) return 0
    val usedPart = (used - CODEX_BASELINE_TOKENS).coerceAtLeast(0)
    val remaining = (effective - usedPart).coerceAtLeast(0)
    val percent = (remaining.toDouble() / effective.toDouble() * 100.0).coerceIn(0.0, 100.0)
    val floor = kotlin.math.floor(percent)
    return (if (percent - floor >= 0.5) floor + 1 else floor).toLong()
}

private const val CODEX_BASELINE_TOKENS = 12_000L

internal fun readSessionUsage(
    agent: AgentType, transcript: Path, branch: PiBranch? = null, modelEnv: Map<String, String>? = null, onLine: () -> Unit,
): SessionUsage {
    val format = UsageFormat.forAgent(agent)
    val seen = mutableSetOf<String>()
    fun read(file: Path) = Files.newBufferedReader(file).useLines {
        parseUsage(format, it.onEach { onLine() }, seen, file != transcript, branch)
    }
    val main = read(transcript)
    val usage = withSubagentCalls(format, transcript, main, ::read)
    return usage.resolveWindow(format, transcript, modelEnv = modelEnv)
}

/** 主记录里的旧式子代理行与独立子代理文件合并，读不到的文件跳过。 */
private fun withSubagentCalls(
    format: UsageFormat, transcript: Path, main: SessionUsage, read: (Path) -> SessionUsage,
): SessionUsage {
    val servers = main.subagentMcpCalls.toMutableMap()
    val tools = main.subagentToolCalls.toMutableMap()
    val skills = main.subagentSkillCalls.toMutableMap()
    fun add(file: Path): SessionUsage? {
        if (file == transcript) return null
        val usage = try {
            read(file)
        } catch (_: java.io.IOException) { return null } catch (_: java.io.UncheckedIOException) { return null }
        usage.subagentMcpCalls.forEach { (key, count) -> servers.merge(key, count, Int::plus) }
        usage.subagentToolCalls.forEach { (key, count) -> tools.merge(key, count, Int::plus) }
        usage.subagentSkillCalls.forEach { (key, count) -> skills.merge(key, count, Int::plus) }
        return usage
    }
    format.forEachSubagentFile(transcript, main, ::add)
    return main.copy(subagentMcpCalls = servers, subagentToolCalls = tools, subagentSkillCalls = skills)
}

/** Claude 把子代理记录放在 `<会话 id>/subagents/agent-*.jsonl`，与主记录 `<会话 id>.jsonl` 同级。 */
internal fun claudeSubagentTranscripts(transcript: Path): List<Path> {
    val dir = transcript.resolveSibling(transcript.fileName.toString().removeSuffix(".jsonl")).resolve("subagents")
    if (!Files.isDirectory(dir)) return emptyList()
    return try {
        Files.list(dir).use { files -> files.filter { it.fileName.toString().endsWith(".jsonl") }.sorted().toList() }
    } catch (_: java.io.IOException) { emptyList() } catch (_: java.io.UncheckedIOException) { emptyList() }
}

/**
 * Codex 的会话文件按 `sessions/年/月/日/rollout-时间-<线程 id>.jsonl` 存放，子线程同样各占一个文件。
 * 子线程不会早于主会话创建，只看主会话那天及以后的日期目录，返回 线程 id → 文件。
 */
internal fun codexSessionFilesFrom(transcript: Path): Map<String, Path> {
    val day = transcript.parent ?: return emptyMap()
    val root = day.parent?.parent?.parent ?: return emptyMap()
    val from = root.relativize(day).joinToString("/")
    if (!Regex("""\d{4}/\d{2}/\d{2}""").matches(from)) return emptyMap()
    return try {
        Files.walk(root, 4).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.nameCount - root.nameCount == 4 }
                .filter { root.relativize(it.parent).joinToString("/") >= from }
                .toList()
        }.mapNotNull { file ->
            val name = file.fileName.toString().takeIf { it.endsWith(".jsonl") }?.removeSuffix(".jsonl")
            name?.takeIf { it.length > 36 }?.takeLast(36)?.let { it to file }
        }.toMap()
        // 遍历中途遇到读不了的目录时，Files.walk 抛的是 UncheckedIOException，不是 IOException。
    } catch (_: java.io.IOException) { emptyMap() } catch (_: java.io.UncheckedIOException) { emptyMap() }
}

internal fun sessionUsage(agent: AgentType, lines: Sequence<String>): SessionUsage =
    parseUsage(UsageFormat.forAgent(agent), lines, mutableSetOf(), false)

private fun parseUsage(
    format: UsageFormat, lines: Sequence<String>, previousIds: MutableSet<String>, childFile: Boolean,
    branch: PiBranch? = null,
): SessionUsage {
    val acc = UsageAccumulator(previousIds, childFile)
    for (line in lines) {
        if (line.none { it == '{' }) continue
        val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: continue
        if (!format.processRecord(row, acc.context)) continue
        format.accept(row, acc)
    }
    return acc.build(format.countsSkillCalls, branch)
}

/**
 * 一家会话记录里用量、工具调用、技能怎么读。新增智能体时在 [forAgent] 的穷举 `when` 里补一家。
 * 各家规则从原来的 `parseUsage` / `readSessionUsage` / `contextFraction` 原样搬来；Claude 与 Pi 共用的
 * 助手回复段只有一份（[acceptAssistantRow]），由两家各自传入字段名与取值方式。
 */
internal interface UsageFormat {
    /** 两个入口都先判定记录归属。返回 false 时累计用量、缓存计时和命中统计也跳过。 */
    fun processRecord(row: JsonObject, context: RequestContext): Boolean {
        updateContext(row, context)
        return true
    }

    /** 弹窗全量读取与小表增量读取共用。上下文是否有效不取决于缓存明细或请求时间。 */
    fun updateContext(row: JsonObject, context: RequestContext)

    /** 「最近一次请求 ÷ 窗口」按这一家 CLI 界面的算法；[window] 已保证大于 0。 */
    fun contextFraction(used: Long, window: Long): Double?

    /** 记录里不写窗口时补上；不需要时原样返回。 */
    fun withSessionWindow(usage: SessionUsage, transcript: Path, track: (Path) -> Unit, modelEnv: Map<String, String>?): SessionUsage

    /** 子代理记录文件，按本家布局逐个交给 [add]。 */
    fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?)

    /** 解析一行（已确认是 JSON 对象），把结果累加进 [acc]。 */
    fun accept(row: JsonObject, acc: UsageAccumulator)

    /** 统计 Skill 调用次数；为 false 时 [SessionUsage.skillCalls] 为 null。 */
    val countsSkillCalls: Boolean

    /** 会话信息「工具」页里不列出的工具名。 */
    val hiddenToolNames: Set<String>

    companion object {
        fun forAgent(agent: AgentType): UsageFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeUsageFormat
                AgentType.CODEX -> CodexUsageFormat
                AgentType.PI -> PiUsageFormat
                AgentType.FREEHAND -> FreehandUsageFormat
            }
    }
}

/** 增量读取时只需复制这份状态，不保留整段对话或累计工具记录。 */
internal data class RequestContext(
    var usage: SessionUsage = SessionUsage(),
    var turnModel: String? = null,
    var requestIdentity: String? = null,
    var sessionProvider: String? = null,
    var planProvider: String? = null,
    var turnId: String? = null,
    var turnWindow: Long? = null,
    var requestTurnId: String? = null,
    var requestWindow: Long? = null,
    var piTail: String? = null,
    var piEntries: MutableMap<String, SessionUsage>? = null,
) {
    fun selected(branch: PiBranch?): SessionUsage {
        if (branch == null || branch.tailId != piTail) return usage
        return branch.leafId?.let { piEntries?.get(it) } ?: SessionUsage()
    }
}

/** 读一份会话记录时累加的全部结果。 */
internal class UsageAccumulator(private val previousIds: MutableSet<String>, private val childFile: Boolean) {
    val context = RequestContext()
    var total: Long? = null
    var skills = emptyList<String>()
    var locations = emptyMap<String, String>()
    var skillsReported = false
    val descriptions = mutableMapOf<String, String>()
    val messages = mutableMapOf<String, Long>()
    private val mcpCalls = mutableMapOf<String, Int>()
    private val subagentCalls = mutableMapOf<String, Int>()
    private val tools = mutableMapOf<String, Int>()
    private val childTools = mutableMapOf<String, Int>()
    private val skillCalls = mutableMapOf<String, Int>()
    private val childSkills = mutableMapOf<String, Int>()
    val childThreads = mutableSetOf<String>()
    // 文件读完才登记 id，避免半途读失败时把后续文件里的有效副本也排除。
    private val seenCalls = mutableSetOf<String>()

    /**
     * 计一次工具调用。[callIdKey] 是调用 id 的键名；[mcpNamespace] 为真时 MCP 服务名可能单独放在 namespace 里；
     * [skillTool] 是显式技能调用的工具名（没有就为 null）。
     */
    fun countCall(call: JsonObject, sidechain: Boolean, callIdKey: String, mcpNamespace: Boolean, skillTool: String?) {
        val name = call.text("name")?.takeIf(String::isNotBlank) ?: return
        val id = call.text(callIdKey)
        if (!id.isNullOrBlank() && (id in previousIds || !seenCalls.add(id))) return
        val child = childFile || sidechain
        val namespace = call.text("namespace")?.takeIf { mcpNamespace && it.startsWith(MCP_PREFIX) }
        val fullName = canonicalToolName(if (namespace != null && !name.startsWith(MCP_PREFIX)) "${namespace}__$name" else name)
        (if (child) childTools else tools).merge(fullName, 1, Int::plus)
        mcpServerOf(name, namespace)?.let { server ->
            (if (child) subagentCalls else mcpCalls).merge(server, 1, Int::plus)
        }
        if (skillTool != null && name == skillTool) {
            val skill = call.obj("input")?.text("skill")?.trim()?.takeIf(String::isNotEmpty) ?: return
            (if (child) childSkills else skillCalls).merge(skill, 1, Int::plus)
        }
    }

    fun build(countsSkillCalls: Boolean, branch: PiBranch?): SessionUsage {
        previousIds.addAll(seenCalls)
        return context.selected(branch).copy(total = total ?: messages.values.takeIf { it.isNotEmpty() }?.sum(),
            skills = skills, skillLocations = locations, skillsReported = skillsReported, skillDescriptions = descriptions, mcpCalls = mcpCalls,
            subagentMcpCalls = subagentCalls, subagentThreadIds = childThreads,
            toolCalls = tools, subagentToolCalls = childTools,
            skillCalls = skillCalls.takeIf { countsSkillCalls }, subagentSkillCalls = childSkills)
    }
}

private inline fun RequestContext.assistant(row: JsonObject, rowType: String, tokens: (JsonObject) -> Long?) {
    // 精简记录可能只有内层角色。外层有类型时排除保温、摘要及请求副本。
    val type = row.text("type")
    if ((type != null && type != rowType) || row.get("isSidechain")?.toString() == "true") return
    val message = row.obj("message") ?: return
    if (message.text("role") != "assistant" || message.text("model") == SYNTHETIC_MODEL) return
    val used = message.obj("usage")?.let(tokens)?.takeIf { it > 0 } ?: return
    // 用量和来源必须来自同一请求。新请求缺字段时不能沿用上一个模型的配置。
    usage = SessionUsage(last = used, model = message.text("model"), provider = message.text("provider"), requestCwd = row.text("cwd"))
}

/** Claude 与 Pi 的累计用量需要按消息编号去重，缺编号不影响上下文读数。 */
private fun acceptAssistantRow(
    row: JsonObject,
    acc: UsageAccumulator,
    rowType: String,
    callType: String,
    skillTool: String?,
    requestTokens: (JsonObject) -> Long?,
) {
    val message = row.obj("message") ?: return
    if (message.text("role") != "assistant") return
    // Claude Code 恢复会话、出错时补的占位回复：model 写 <synthetic>、用量全 0，不是真的请求。
    // 算进来会把模型显示成 <synthetic>、最近一次请求显示成 0（TranscriptDecoders 也跳过它）。
    if (message.text("model") == SYNTHETIC_MODEL) return
    val sidechain = row.get("isSidechain")?.toString() == "true"
    // Claude 的回复行类型是 assistant（另有 api-request-blob 等副本行要跳过）；Pi 是 message。
    if (row.text("type") == rowType) {
        message.get("content")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { block ->
            val call = block.takeIf { it.isJsonObject }?.asJsonObject?.takeIf { it.text("type") == callType }
                ?: return@forEach
            acc.countCall(call, sidechain, "id", mcpNamespace = false, skillTool = skillTool)
        }
    }
    // 子代理的 Token 不占主线上下文，不计入。
    if (sidechain) return
    val usage = message.obj("usage") ?: return
    // 用量全为零的回复（请求失败、被中断时照样写一条）不算一次请求：不当成最近一次请求，也不改模型名，
    // 和终端图标组、缓存估算的口径一致，免得弹窗把占比显示成 0%。
    val count = requestTokens(usage)?.takeIf { it > 0 } ?: return
    val id = message.text("id") ?: row.text("id") ?: row.text("uuid") ?: return
    acc.messages[id] = count
}

internal object ClaudeUsageFormat : UsageFormat {
    private const val SKILL_TOOL = "Skill"

    override fun updateContext(row: JsonObject, context: RequestContext) {
        if (row.text("type") == "system" && row.text("subtype") == "compact_boundary") {
            row.obj("compactMetadata")?.number("postTokens")?.let { context.usage = context.usage.copy(last = it) }
        } else {
            context.assistant(row, "assistant", ::claudeContextTokens)
        }
    }

    override fun contextFraction(used: Long, window: Long): Double = plainContextFraction(used, window)

    // 此处只识别明确设置的窗口，公共目录和型号推算由 resolveWindow 统一处理。
    // 弹窗据此按「最近一次请求 ÷ 窗口」算占比。工作目录取最近一次有效请求那一行写的 cwd（项目自己的 .claude 配置在那里），
    // 与终端图标组的账本（[CacheLedger]）取同一行：请求之后切到子目录，也不会两边读到不同的配置。
    override fun withSessionWindow(usage: SessionUsage, transcript: Path, track: (Path) -> Unit, modelEnv: Map<String, String>?): SessionUsage =
        usage.copy(window = claudeConfiguredWindow(transcript, usage.model, usage.requestCwd, track, modelEnv))

    override fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?) {
        claudeSubagentTranscripts(transcript).forEach { add(it) }
    }

    override fun accept(row: JsonObject, acc: UsageAccumulator) {
        if (row.text("type") == "attachment") {
            val attachment = row.obj("attachment")
            if (attachment?.text("type") == "skill_listing" && row.get("isSidechain")?.toString() != "true") {
                val names = attachment.get("names")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
                val listed = names.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }.map { it.asString }
                if (attachment.get("isInitial")?.toString() == "true") acc.descriptions.clear()
                attachment.text("content")?.lineSequence()?.filter { it.startsWith("- ") }?.forEach { line ->
                    val entry = line.removePrefix("- ")
                    val name = entry.substringBefore(": ")
                    val description = entry.substringAfter(": ", "").trim()
                    if (name in listed && description.isNotEmpty()) acc.descriptions[name] = description
                }
                acc.skills = (if (attachment.get("isInitial")?.toString() == "true") listed else acc.skills + listed).distinct().sorted()
                acc.skillsReported = true
            }
        }
        acceptAssistantRow(row, acc, "assistant", "tool_use", SKILL_TOOL, ::claudeRequestTokens)
    }

    override val countsSkillCalls = true

    override val hiddenToolNames = setOf(SKILL_TOOL)
}

internal object CodexUsageFormat : UsageFormat {
    override fun processRecord(row: JsonObject, context: RequestContext): Boolean {
        val payload = row.obj("payload")
        if (row.text("type") == "event_msg" && payload?.text("type") == "token_count") {
            val turn = payload.text("turn_id")
            if (turn != null && turn != context.turnId) return false
            val identity = payload.obj("info")?.let(::codexRequestIdentity)
            if (codexOlder(identity, context.requestIdentity)) return false
        }
        return super.processRecord(row, context)
    }

    override fun updateContext(row: JsonObject, context: RequestContext) {
        val payload = row.obj("payload") ?: return
        val previous = context.usage
        when (row.text("type")) {
            "session_meta" -> {
                val provider = payload.text("model_provider")
                if (context.sessionProvider != provider) {
                    context.planProvider = null
                    context.turnId = null
                    context.turnWindow = null
                    context.turnModel = null
                }
                context.sessionProvider = provider
            }
            "turn_context" -> {
                val id = payload.text("turn_id")
                if (id != context.turnId) context.turnWindow = null
                context.turnId = id
                context.turnModel = payload.text("model") ?: context.turnModel
                if (previous.last == null) context.usage = previous.copy(model = context.turnModel)
            }
            "event_msg" -> {
                if (payload.text("type") == "task_started") {
                    context.turnId = payload.text("turn_id")
                    context.turnWindow = payload.number("model_context_window")?.takeIf { it > 0 && context.turnId != null }
                    return
                }
                if (payload.text("type") != "token_count") return
                val turn = context.turnId
                val info = payload.obj("info")
                // 换模型后可能先重复上报上一轮的用量，只有新请求才改用新模型。
                val identity = info?.let(::codexRequestIdentity)
                // 套餐可能单独上报。既供后续请求使用，也补给同一服务最近的请求。
                val plan = payload.obj("rate_limits")?.text("plan_type")
                if (context.sessionProvider == "openai" && plan in CHATGPT_PLANS) {
                    context.planProvider = "openai-codex"
                    if (previous.provider == context.sessionProvider) {
                        context.usage = previous.copy(catalogProvider = context.planProvider)
                    }
                }
                val used = info?.obj("last_token_usage")?.number("total_tokens")?.takeIf { it > 0 } ?: return
                val window = info.number("model_context_window")?.takeIf { it > 0 }
                // 同一请求的重复记录只能补齐窗口。换模型后重播的记录可能带着新模型的窗口。
                if (identity != null && identity == context.requestIdentity) {
                    if (context.requestTurnId == turn && previous.model == context.turnModel && previous.provider == context.sessionProvider) {
                        context.requestWindow = context.requestWindow ?: window
                        context.usage = context.usage.copy(window = context.requestWindow ?: previous.window)
                    }
                    return
                }
                context.requestTurnId = turn
                context.requestWindow = window
                context.usage = previous.copy(last = used, window = window ?: context.turnWindow, model = context.turnModel,
                    provider = context.sessionProvider, catalogProvider = context.planProvider)
                context.requestIdentity = identity
            }
        }
    }

    private val CHATGPT_PLANS = setOf(
        "free", "go", "plus", "pro", "prolite", "promax", "team", "business", "enterprise", "edu",
        "self_serve_business_prolite", "self_serve_business_usage_based", "enterprise_cbp_automation",
        "enterprise_cbp_usage_based", "ent26", "hc_consumption", "law", "finserv",
    )

    /**
     * Codex 先从两边各扣掉固定的 1.2 万 Token 再从它界面上的「还剩 X%」反推（见 [codexRemainingPercent]）；
     * 窗口不足 1.2 万时（不正常的数据）直接相除。
     */
    override fun contextFraction(used: Long, window: Long): Double =
        if (window > CODEX_BASELINE_TOKENS) (100 - codexRemainingPercent(used, window)) / 100.0
        else plainContextFraction(used, window)

    override fun withSessionWindow(usage: SessionUsage, transcript: Path, track: (Path) -> Unit, modelEnv: Map<String, String>?): SessionUsage {
        if (usage.window != null || usage.model == null || usage.provider == null || usage.last == null) return usage
        return usage.copy(window = runCatching {
            codexConfiguredWindow(AgentHomes.current().codex, usage.model, providerId = usage.provider, track = track)
        }.getOrNull())
    }

    override fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?) {
        if (main.subagentThreadIds.isEmpty()) return
        val files = codexSessionFilesFrom(transcript)
        val visited = mutableSetOf<String>()
        var pending = main.subagentThreadIds
        // 子代理还能再派子代理：逐层往下找，visited 防止记录互相引用时打转。
        while (pending.isNotEmpty()) {
            pending = pending.filter(visited::add).flatMap { id ->
                files[id]?.let(add)?.subagentThreadIds.orEmpty()
            }.toSet()
        }
    }

    override fun accept(row: JsonObject, acc: UsageAccumulator) {
        val payload = row.obj("payload")
        when (row.text("type")) {
            "response_item" -> when (payload?.text("type")) {
                "function_call", "custom_tool_call" -> acc.countCall(payload, false, "call_id", mcpNamespace = true, skillTool = null)
            }
            "world_state" -> payload?.obj("state")?.obj("host_skills")?.text("body")?.let { body ->
                acc.skillsReported = true
                acc.descriptions.clear()
                val roots = body.lineSequence().mapNotNull { line ->
                    ROOT_ENTRY.matchEntire(line)?.destructured?.let { (key, path) -> key to path }
                }.toMap()
                acc.locations = body.lineSequence().filter { it.startsWith("- ") && " (file: " in it }
                    .associate { line ->
                        val path = line.substringAfterLast(" (file: ").removeSuffix(")")
                        val base = roots[path.substringBefore('/')]
                        val location = if (base != null && '/' in path) "$base/${path.substringAfter('/')}" else path
                        val entry = line.removePrefix("- ").substringBeforeLast(" (file: ")
                        val name = entry.substringBefore(": ")
                        entry.substringAfter(": ", "").trim().takeIf(String::isNotEmpty)?.let { acc.descriptions[name] = it }
                        name to location
                    }
                acc.skills = acc.locations.keys.sorted()
            }
            "event_msg" -> if (payload?.text("type") == "item_completed") {
                // 派生子线程的记录：0.173 起写成 CollabAgentToolCall，receiver_thread_ids 是子线程 id。
                val item = payload.obj("item")
                if (item?.text("type") == "CollabAgentToolCall" && item.text("tool") == "spawn_agent") {
                    item.get("receiver_thread_ids")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.filter { it.isJsonPrimitive }?.forEach { acc.childThreads += it.asString }
                }
            } else if (payload?.text("type") == "token_count") {
                val info = payload.obj("info") ?: return
                info.obj("total_token_usage")?.number("total_tokens")?.let { acc.total = it }
            }
        }
    }

    override val countsSkillCalls = false

    override val hiddenToolNames = emptySet<String>()
}

internal object PiUsageFormat : UsageFormat {
    override fun updateContext(row: JsonObject, context: RequestContext) {
        // 每个节点只引用分支上最近的读数。用户消息、工具结果等不复制用量，也不保留正文。
        val id = row.text("id")
        if (row.text("type") == "session") return
        if (row.has("parentId")) {
            context.usage = row.text("parentId")?.let { context.piEntries?.get(it) } ?: SessionUsage()
        }
        // Pi 压缩行的 tokensBefore 和摘要请求都不能代表压缩后的主对话。
        if (row.text("type") == "compaction") {
            context.usage = context.usage.copy(last = null, entryId = id)
        } else {
            val previous = context.usage
            context.assistant(row, "message", ::piContextTokens)
            if (previous !== context.usage) context.usage = context.usage.copy(entryId = id)
        }
        if (id != null) {
            val entries = context.piEntries ?: mutableMapOf<String, SessionUsage>().also { context.piEntries = it }
            entries[id] = context.usage
            context.piTail = id
        }
    }

    override fun contextFraction(used: Long, window: Long): Double = plainContextFraction(used, window)

    override fun withSessionWindow(usage: SessionUsage, transcript: Path, track: (Path) -> Unit, modelEnv: Map<String, String>?): SessionUsage {
        if (usage.window != null || usage.model == null || usage.provider == null || usage.last == null) return usage
        return usage.copy(window = runCatching {
            piConfiguredWindow(AgentHomes.current().piAgent, usage.provider, usage.model, track)
        }.getOrNull())
    }

    /** Pi 没有内置子代理。 */
    override fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?) = Unit

    override fun accept(row: JsonObject, acc: UsageAccumulator) {
        acceptAssistantRow(row, acc, "message", "toolCall", null, ::piContextTokens)
    }

    override val countsSkillCalls = false

    override val hiddenToolNames = emptySet<String>()
}

internal fun piContextTokens(usage: JsonObject): Long = usage.number("totalTokens")
    ?: listOf("input", "output", "cacheRead", "cacheWrite").sumOf { usage.number(it) ?: 0 }

internal fun codexRequestIdentity(info: JsonObject): String? =
    info.obj("total_token_usage")?.number("total_tokens")?.toString() ?: info.obj("last_token_usage")?.toString()

private fun codexOlder(identity: String?, previous: String?): Boolean {
    val total = identity?.toLongOrNull() ?: return false
    return total < (previous?.toLongOrNull() ?: return false)
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private const val SYNTHETIC_MODEL = "<synthetic>"
private val ROOT_ENTRY = Regex("""- `([^`]+)` = `([^`]+)`""")
private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.number(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()?.takeIf { it >= 0 }
