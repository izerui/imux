package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal data class SessionUsage(
    val total: Long? = null,
    val last: Long? = null,
    val window: Long? = null,
    val model: String? = null,
    val skills: List<String> = emptyList(),
    val skillLocations: Map<String, String> = emptyMap(),
    val skillsReported: Boolean = false,
    val reportedContextPercent: Int? = null,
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

internal fun claudeContextCachePath(transcript: Path): Path? {
    val path = transcript.toAbsolutePath().normalize()
    val projects = path.parent?.parent?.takeIf { it.fileName?.toString() == "projects" } ?: return null
    val hash =
        java.util.HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(path.toString().toByteArray(Charsets.UTF_8))
        )
    return projects.resolveSibling("plugins").resolve("claude-hud/context-cache").resolve("$hash.json")
}

internal fun readSessionUsage(agent: AgentType, transcript: Path, onLine: () -> Unit): SessionUsage {
    val main = Files.newBufferedReader(transcript).useLines { sessionUsage(agent, it.onEach { onLine() }) }
    val usage = main.copy(subagentMcpCalls = subagentMcpCalls(agent, transcript, main, onLine))
    if (agent != AgentType.CLAUDE) return usage
    // Claude HUD keys its last status-line snapshot by the normalized absolute transcript path.
    val cache = claudeContextCachePath(transcript) ?: return usage
    val snapshot = try {
        Files.newBufferedReader(cache).use { JsonParser.parseReader(it) }.takeIf { it.isJsonObject }?.asJsonObject
    } catch (_: java.io.IOException) { null } catch (_: com.google.gson.JsonParseException) { null }
    val percent = snapshot?.number("used_percentage")?.takeIf { it in 0..100 }?.toInt() ?: return usage
    return usage.copy(reportedContextPercent = percent, window = snapshot.number("context_window_size")?.takeIf { it > 0 })
}

/** 子代理记录里的 MCP 调用，加上主记录里标成子代理的旧式行。读不到的子代理记录跳过，不影响主线统计。 */
internal fun subagentMcpCalls(agent: AgentType, transcript: Path, main: SessionUsage, onLine: () -> Unit): Map<String, Int> {
    val total = main.subagentMcpCalls.toMutableMap()
    fun add(file: Path): SessionUsage? {
        val usage = try {
            Files.newBufferedReader(file).useLines { sessionUsage(agent, it.onEach { onLine() }) }
        } catch (_: java.io.IOException) { return null } catch (_: java.io.UncheckedIOException) { return null }
        // 子代理文件里的行，Claude 标成子代理，Codex 不标：两边都算进子代理。
        (usage.mcpCalls.orEmpty().entries + usage.subagentMcpCalls.entries).forEach { (server, count) ->
            total.merge(server, count, Int::plus)
        }
        return usage
    }
    when (agent) {
        AgentType.CLAUDE -> claudeSubagentTranscripts(transcript).forEach(::add)
        AgentType.CODEX -> {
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
    return total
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

internal fun sessionUsage(agent: AgentType, lines: Sequence<String>): SessionUsage {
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
    val childThreads = mutableSetOf<String>()
    // Claude 会把同一次调用写进不止一行（同一条回复拆成多行），按调用 id 去重。
    val seenCalls = mutableSetOf<String>()
    fun countCall(server: String?, id: String?, subagent: Boolean = false) {
        if (server == null || (id != null && !seenCalls.add(id))) return
        (if (subagent) subagentCalls else mcpCalls).merge(server, 1, Int::plus)
    }
    for (line in lines) {
        if (line.none { it == '{' }) continue
        val row = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: continue
        val payload = row.obj("payload")
        if (agent == AgentType.CODEX) {
            when (row.text("type")) {
                "response_item" -> if (payload?.text("type") == "function_call") {
                    countCall(mcpServerOf(payload.text("name"), payload.text("namespace")), payload.text("call_id"))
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
        val message = row.obj("message") ?: continue
        if (message.text("role") != "assistant") continue
        val sidechain = row.get("isSidechain")?.toString() == "true"
        // Claude 的回复行类型是 assistant（另有 api-request-blob 等副本行要跳过）；Pi 是 message。
        if (row.text("type") == (if (agent == AgentType.PI) "message" else "assistant")) {
            val callType = if (agent == AgentType.PI) "toolCall" else "tool_use"
            message.get("content")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { block ->
                val call = block.takeIf { it.isJsonObject }?.asJsonObject?.takeIf { it.text("type") == callType }
                    ?: return@forEach
                countCall(mcpServerOf(call.text("name")), call.text("id"), sidechain)
            }
        }
        // 子代理的 Token 不占主线上下文，不计入。
        if (sidechain) continue
        val usage = message.obj("usage") ?: continue
        val count = if (agent == AgentType.PI) usage.number("totalTokens") else {
            listOf("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens")
                .mapNotNull(usage::number).takeIf { it.isNotEmpty() }?.sum()
        } ?: continue
        val id = message.text("id") ?: row.text("id") ?: row.text("uuid") ?: continue
        messages[id] = count
        last = count
        model = message.text("model") ?: model
    }
    return SessionUsage(total ?: messages.values.takeIf { it.isNotEmpty() }?.sum(), last, window, model,
        skills, locations, skillsReported, skillDescriptions = descriptions, mcpCalls = mcpCalls,
        subagentMcpCalls = subagentCalls, subagentThreadIds = childThreads)
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private val ROOT_ENTRY = Regex("""- `([^`]+)` = `([^`]+)`""")
private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.number(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()?.takeIf { it >= 0 }
