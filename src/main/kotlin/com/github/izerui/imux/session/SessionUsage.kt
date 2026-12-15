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
    /** 估算的上下文缓存失效时刻；没读到请求记录时为 null。由 [readPromptCacheEstimate] 另读文件尾部填入。 */
    val cache: PromptCacheEstimate? = null,
)

/**
 * 从工具名里认出 MCP 服务名。三个 CLI 的写法：
 * Claude、Pi 的工具名是 `mcp__服务__工具`；Codex 把 `mcp__服务` 单独放在 namespace 里，工具名不带前缀。
 */
internal fun mcpServerOf(name: String?, namespace: String? = null): String? {
    namespace?.takeIf { it.startsWith(MCP_PREFIX) }?.let { return it.removePrefix(MCP_PREFIX).takeIf(String::isNotEmpty) }
    val rest = name?.takeIf { it.startsWith(MCP_PREFIX) }?.removePrefix(MCP_PREFIX) ?: return null
    return rest.substringBefore("__").takeIf { it.isNotEmpty() && it != rest }
}

private const val MCP_PREFIX = "mcp__"

/**
 * 只读一点点文件就能得到的上下文占比（0～1），给终端右上角图标组用；拿不到返回 null。不依赖任何插件，口径与会话信息弹窗一致：
 * Claude 取会话文件尾部主对话最后一次请求用掉的 Token ÷ 上下文窗口（[claudeSessionWindow]：先看 Claude Code 配置里的 `[1m]`，再按模型名推算，认不出的模型不给）；
 * Codex 取最后一次用量 ÷ 记录里写明的上下文窗口。Pi 的占比由扩展上报，不在会话文件里，由调用方从上报里取。
 */
internal fun readContextFraction(agent: AgentType, transcript: Path): Double? = when (agent) {
    AgentType.CLAUDE -> scanTail(transcript) { lines ->
        // 从后往前找主对话最后一次请求；它之后若做过压缩（/compact），上下文已经变小，用压缩记录里写的压缩后大小。
        var compacted: Long? = null
        lines.asReversed().firstNotNullOfOrNull { line ->
            if ("\"compact_boundary\"" in line && compacted == null) {
                compacted = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                    ?.takeIf { it.text("subtype") == "compact_boundary" }?.obj("compactMetadata")?.number("postTokens")
                return@firstNotNullOfOrNull null
            }
            if ("\"usage\"" !in line) return@firstNotNullOfOrNull null
            val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@firstNotNullOfOrNull null
            if (row.text("type") != "assistant" || row.get("isSidechain")?.toString() == "true") return@firstNotNullOfOrNull null
            val message = row.obj("message")?.takeIf { it.text("model") != SYNTHETIC_MODEL } ?: return@firstNotNullOfOrNull null
            val tokens = compacted ?: claudeContextTokens(message.obj("usage") ?: return@firstNotNullOfOrNull null)?.takeIf { it > 0 }
                ?: return@firstNotNullOfOrNull null
            // 认不出模型（经中转接了别家）就给不出窗口：返回 -1 让扫描停在这一条，最后折成 null。
            val window = claudeSessionWindow(transcript, message.text("model"), row.text("cwd")) ?: return@firstNotNullOfOrNull -1.0
            (tokens.toDouble() / window).coerceIn(0.0, 1.0)
        }
    }?.takeIf { it >= 0 }
    AgentType.CODEX -> scanTail(transcript) { lines ->
        lines.asReversed().firstNotNullOfOrNull { line ->
            if ("\"token_count\"" !in line) return@firstNotNullOfOrNull null
            val info = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                ?.obj("payload")?.takeIf { it.text("type") == "token_count" }?.obj("info") ?: return@firstNotNullOfOrNull null
            val window = info.number("model_context_window")?.takeIf { it > 0 } ?: return@firstNotNullOfOrNull null
            val last = info.obj("last_token_usage")?.number("total_tokens") ?: return@firstNotNullOfOrNull null
            (last.toDouble() / window).coerceIn(0.0, 1.0)
        }
    }
    AgentType.PI -> null
}

/** Claude 一次请求消耗的 Token：输入、读缓存、写缓存加输出，用来累计总用量。四项都没有时返回 null。 */
private fun claudeRequestTokens(usage: JsonObject): Long? =
    listOf("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
        .mapNotNull(usage::number).takeIf { it.isNotEmpty() }?.sum()

/**
 * Claude 一次请求占用的上下文：输入、读缓存、写缓存，不含这次的输出。与 Claude Code 自己算上下文占比的口径一致
 * （本机 41 个会话与它交给状态栏的数字核对过）。三项都没有时返回 null。
 */
private fun claudeContextTokens(usage: JsonObject): Long? =
    listOf("input_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
        .mapNotNull(usage::number).takeIf { it.isNotEmpty() }?.sum()

internal fun readSessionUsage(agent: AgentType, transcript: Path, onLine: () -> Unit): SessionUsage {
    val seen = mutableSetOf<String>()
    fun read(file: Path) = Files.newBufferedReader(file).useLines {
        parseUsage(agent, it.onEach { onLine() }, seen, file != transcript)
    }
    val main = read(transcript)
    val usage = withSubagentCalls(agent, transcript, main, ::read)
    // Claude 的记录里不写上下文窗口：先看 Claude Code 配置里的 `[1m]`，再按模型名推算（不依赖状态栏插件）；
    // 弹窗据此按「最近一次请求 ÷ 窗口」算占比。工作目录取记录尾部最近一行写的 cwd（项目自己的 .claude 配置在那里）。
    if (agent != AgentType.CLAUDE) return usage
    val cwd = scanTail(transcript) { lines -> lines.asReversed().firstNotNullOfOrNull { JsonLineScanner.topLevelStringValue(it, "cwd") } }
    return usage.copy(window = claudeSessionWindow(transcript, usage.model, cwd))
}

/** 主记录里的旧式子代理行与独立子代理文件合并，读不到的文件跳过。 */
private fun withSubagentCalls(
    agent: AgentType, transcript: Path, main: SessionUsage, read: (Path) -> SessionUsage,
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
    when (agent) {
        AgentType.CLAUDE -> claudeSubagentTranscripts(transcript).forEach(::add)
        AgentType.CODEX -> {
            if (main.subagentThreadIds.isEmpty()) return main
            val files = codexSessionFilesFrom(transcript)
            val visited = mutableSetOf<String>()
            var pending = main.subagentThreadIds
            // 子代理还能再派子代理：逐层往下找，visited 防止记录互相引用时打转。
            while (pending.isNotEmpty()) {
                pending = pending.filter(visited::add).flatMap { id ->
                    files[id]?.let(::add)?.subagentThreadIds.orEmpty()
                }.toSet()
            }
        }
        else -> Unit
    }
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
    parseUsage(agent, lines, mutableSetOf(), false)

private fun parseUsage(
    agent: AgentType, lines: Sequence<String>, previousIds: MutableSet<String>, childFile: Boolean,
): SessionUsage {
    var total: Long? = null
    var last: Long? = null
    var window: Long? = null
    var model: String? = null
    var skills = emptyList<String>()
    var locations = emptyMap<String, String>()
    var skillsReported = false
    val descriptions = mutableMapOf<String, String>()
    val messages = mutableMapOf<String, Long>()
    val mcpCalls = mutableMapOf<String, Int>()
    val subagentCalls = mutableMapOf<String, Int>()
    val tools = mutableMapOf<String, Int>()
    val childTools = mutableMapOf<String, Int>()
    val skillCalls = mutableMapOf<String, Int>()
    val childSkills = mutableMapOf<String, Int>()
    val childThreads = mutableSetOf<String>()
    // 文件读完才登记 id，避免半途读失败时把后续文件里的有效副本也排除。
    val seenCalls = mutableSetOf<String>()
    fun countCall(call: JsonObject, sidechain: Boolean = false) {
        val name = call.text("name")?.takeIf(String::isNotBlank) ?: return
        val id = call.text(if (agent == AgentType.CODEX) "call_id" else "id")
        if (!id.isNullOrBlank() && (id in previousIds || !seenCalls.add(id))) return
        val child = childFile || sidechain
        val namespace = call.text("namespace")?.takeIf { agent == AgentType.CODEX && it.startsWith(MCP_PREFIX) }
        val fullName = if (namespace != null && !name.startsWith(MCP_PREFIX)) "${namespace}__$name" else name
        (if (child) childTools else tools).merge(fullName, 1, Int::plus)
        mcpServerOf(name, namespace)?.let { server ->
            (if (child) subagentCalls else mcpCalls).merge(server, 1, Int::plus)
        }
        if (agent == AgentType.CLAUDE && name == "Skill") {
            val skill = call.obj("input")?.text("skill")?.trim()?.takeIf(String::isNotEmpty) ?: return
            (if (child) childSkills else skillCalls).merge(skill, 1, Int::plus)
        }
    }
    for (line in lines) {
        if (line.none { it == '{' }) continue
        val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: continue
        val payload = row.obj("payload")
        if (agent == AgentType.CODEX) {
            when (row.text("type")) {
                "response_item" -> when (payload?.text("type")) {
                    "function_call", "custom_tool_call" -> countCall(payload)
                }
                "turn_context" -> model = payload?.text("model") ?: model
                "world_state" -> payload?.obj("state")?.obj("host_skills")?.text("body")?.let { body ->
                    skillsReported = true
                    descriptions.clear()
                    val roots = body.lineSequence().mapNotNull { line ->
                        ROOT_ENTRY.matchEntire(line)?.destructured?.let { (key, path) -> key to path }
                    }.toMap()
                    locations = body.lineSequence().filter { it.startsWith("- ") && " (file: " in it }
                        .associate { line ->
                            val path = line.substringAfterLast(" (file: ").removeSuffix(")")
                            val base = roots[path.substringBefore('/')]
                            val location = if (base != null && '/' in path) "$base/${path.substringAfter('/')}" else path
                            val entry = line.removePrefix("- ").substringBeforeLast(" (file: ")
                            val name = entry.substringBefore(": ")
                            entry.substringAfter(": ", "").trim().takeIf(String::isNotEmpty)?.let { descriptions[name] = it }
                            name to location
                        }
                    skills = locations.keys.sorted()
                }
                "event_msg" -> if (payload?.text("type") == "item_completed") {
                    // 派生子线程的记录：0.173 起写成 CollabAgentToolCall，receiver_thread_ids 是子线程 id。
                    val item = payload.obj("item")
                    if (item?.text("type") == "CollabAgentToolCall" && item.text("tool") == "spawn_agent") {
                        item.get("receiver_thread_ids")?.takeIf { it.isJsonArray }?.asJsonArray
                            ?.filter { it.isJsonPrimitive }?.forEach { childThreads += it.asString }
                    }
                } else if (payload?.text("type") == "token_count") {
                    val info = payload.obj("info") ?: continue
                    total = info.obj("total_token_usage")?.number("total_tokens") ?: total
                    last = info.obj("last_token_usage")?.number("total_tokens") ?: last
                    window = info.number("model_context_window") ?: window
                }
            }
            continue
        }
        if (agent == AgentType.CLAUDE && row.text("type") == "attachment") {
            val attachment = row.obj("attachment")
            if (attachment?.text("type") == "skill_listing" && row.get("isSidechain")?.toString() != "true") {
                val names = attachment.get("names")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                val listed = names.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }.map { it.asString }
                if (attachment.get("isInitial")?.toString() == "true") descriptions.clear()
                attachment.text("content")?.lineSequence()?.filter { it.startsWith("- ") }?.forEach { line ->
                    val entry = line.removePrefix("- ")
                    val name = entry.substringBefore(": ")
                    val description = entry.substringAfter(": ", "").trim()
                    if (name in listed && description.isNotEmpty()) descriptions[name] = description
                }
                skills = (if (attachment.get("isInitial")?.toString() == "true") listed else skills + listed).distinct().sorted()
                skillsReported = true
            }
        }
        // 压缩上下文（/compact）后、下一次请求前，上下文就是压缩后的大小（压缩记录里写着）。
        if (agent == AgentType.CLAUDE && row.text("type") == "system" && row.text("subtype") == "compact_boundary") {
            row.obj("compactMetadata")?.number("postTokens")?.let { last = it }
            continue
        }
        val message = row.obj("message") ?: continue
        if (message.text("role") != "assistant") continue
        // Claude Code 恢复会话、出错时补的占位回复：model 写 <synthetic>、用量全 0，不是真的请求。
        // 算进来会把模型显示成 <synthetic>、最近一次请求显示成 0（TranscriptDecoders 也跳过它）。
        if (message.text("model") == SYNTHETIC_MODEL) continue
        val sidechain = row.get("isSidechain")?.toString() == "true"
        // Claude 的回复行类型是 assistant（另有 api-request-blob 等副本行要跳过）；Pi 是 message。
        if (row.text("type") == (if (agent == AgentType.PI) "message" else "assistant")) {
            val callType = if (agent == AgentType.PI) "toolCall" else "tool_use"
            message.get("content")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { block ->
                val call = block.takeIf { it.isJsonObject }?.asJsonObject?.takeIf { it.text("type") == callType }
                    ?: return@forEach
                countCall(call, sidechain)
            }
        }
        // 子代理的 Token 不占主线上下文，不计入。
        if (sidechain) continue
        val usage = message.obj("usage") ?: continue
        val count = (if (agent == AgentType.PI) usage.number("totalTokens") else claudeRequestTokens(usage)) ?: continue
        // 「最近一次请求」占的上下文：Claude 不含输出（与 Claude Code 的占比同一口径）；Pi 用它报的总数。
        val context = if (agent == AgentType.PI) count else claudeContextTokens(usage) ?: count
        val id = message.text("id") ?: row.text("id") ?: row.text("uuid") ?: continue
        messages[id] = count
        last = context
        model = message.text("model") ?: model
    }
    previousIds.addAll(seenCalls)
    return SessionUsage(total ?: messages.values.takeIf { it.isNotEmpty() }?.sum(), last, window, model,
        skills, locations, skillsReported, skillDescriptions = descriptions, mcpCalls = mcpCalls,
        subagentMcpCalls = subagentCalls, subagentThreadIds = childThreads,
        toolCalls = tools, subagentToolCalls = childTools,
        skillCalls = skillCalls.takeIf { agent == AgentType.CLAUDE }, subagentSkillCalls = childSkills)
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private const val SYNTHETIC_MODEL = "<synthetic>"
private val ROOT_ENTRY = Regex("""- `([^`]+)` = `([^`]+)`""")
private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.number(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()?.takeIf { it >= 0 }
