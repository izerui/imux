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
 * - OpenAI（Codex，以及 Pi 走 OpenAI 时）：记录里只有复用、写入了多少，没有档位；
 *   OpenAI 新接口的最短档是 30 分钟，作者本机历史记录实测两次请求间隔 30 分钟内缓存基本都还在，按 30 分钟估。
 * - Pi 接的其他厂商：默认保留多久没有核实，按偏保守的 5 分钟估，宁可早提醒。
 *
 * 即使是 Claude，请求经过中转站、服务器繁忙时也可能提前失效，所以一律当估算：读数是倒计时，提示和说明里写明「估计」「可能已失效」。
 * 计时从最后一次请求起：缓存被复用会刷新保留时间，子代理的请求刷新的是它自己的那份，不算进主对话。
 */
internal data class PromptCacheEstimate(val lastRequest: Instant, val ttl: Duration) {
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

/** 从会话文件尾部估算；读不到、没有请求记录时返回 null。只读尾部，不整文件扫描。 */
internal fun readPromptCacheEstimate(agent: AgentType, transcript: Path): PromptCacheEstimate? =
    scanTail(transcript) { lines -> promptCacheEstimate(agent, lines) }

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
internal fun promptCacheEstimate(agent: AgentType, lines: List<String>): PromptCacheEstimate? {
    var latest: CacheRequest? = null
    var ttl: Duration? = null
    // 先把属于最后一次请求的几行都并进来（取最早的时间），再往前找档位。
    var grouping = true
    for (line in lines.asReversed()) {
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
            continue
        }
        grouping = false
        if (ttl != null || request.vendor != first.vendor) break
        // Codex 记录里没有档位，找到真正的最后一次请求就够了。
        if (agent == AgentType.CODEX) break
        ttl = request.ttl
        if (ttl != null) break
    }
    val request = latest ?: return null
    return PromptCacheEstimate(request.time, ttl ?: request.fallback)
}

/** 厂商：决定档位能不能沿用、默认估多久。 */
private enum class CacheVendor { ANTHROPIC, OPENAI, OTHER }

/**
 * 一次请求：[ttl] 是这次写入明确对应的档位（没写入、记录不写档位时为 null），[fallback] 是这家的默认估值，
 * [total] 是 Codex 上报的累计用量（没有时用这次用量的完整内容）、[id] 是 Claude 的消息 id，用来认出同一次请求的多行记录。
 */
private class CacheRequest(
    val time: Instant, val vendor: CacheVendor, val ttl: Duration?, val fallback: Duration,
    val total: String? = null, val id: String? = null,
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
            CacheRequest(time, CacheVendor.ANTHROPIC, ttl, PromptCacheEstimate.CLAUDE_DEFAULT, id = message.str("id"))
        }
        AgentType.PI -> {
            if (row.str("type") != "message") return null
            val message = row.obj("message")?.takeIf { it.str("role") == "assistant" } ?: return null
            val usage = message.obj("usage") ?: return null
            if (usage.sum("input", "output", "cacheRead", "cacheWrite") <= 0) return null
            val provider = message.str("provider").orEmpty()
            val api = message.str("api").orEmpty()
            // 消息自带的 timestamp 是请求开始时记下的（毫秒数，个别版本是 ISO 时间）；外层的写入时间要等回复写完。
            val started = message.long("timestamp")?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
                ?: message.str("timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: time
            when {
                // 走 Claude 格式的接口时档位写在记录里，没写就按 5 分钟，偏保守，所以按接口格式认。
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
                    CacheRequest(started, CacheVendor.ANTHROPIC, ttl, PromptCacheEstimate.CLAUDE_DEFAULT)
                }
                // 30 分钟只对 OpenAI 自家成立：借用 OpenAI 接口格式的其他厂商按厂商名归到「其他」，估 5 分钟。
                provider.startsWith("openai") || provider.startsWith("azure-openai") ->
                    CacheRequest(started, CacheVendor.OPENAI, null, PromptCacheEstimate.OPENAI)
                else -> CacheRequest(started, CacheVendor.OTHER, null, PromptCacheEstimate.OTHER)
            }
        }
    }
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
private fun JsonObject.long(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
private fun JsonObject.sum(vararg keys: String) = keys.sumOf { long(it) ?: 0 }
