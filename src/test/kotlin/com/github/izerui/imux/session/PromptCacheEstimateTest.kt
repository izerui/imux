package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class PromptCacheEstimateTest {
    private fun claude(time: String, oneHour: Int = 0, fiveMin: Int = 0, sidechain: Boolean = false, model: String = "claude-opus-5-5") =
        """{"type":"assistant","isSidechain":$sidechain,"timestamp":"$time","message":{"role":"assistant","model":"$model","usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":$fiveMin}}}}"""

    private fun pi(time: String, provider: String, api: String, cacheWrite: Int = 0, cacheWrite1h: Int = 0) =
        """{"type":"message","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"$api","usage":{"input":1,"cacheRead":10,"cacheWrite":$cacheWrite,"cacheWrite1h":$cacheWrite1h}}}"""

    @Test fun `Claude 取最后一次请求的时间，档位沿用之前最近一次写入`() {
        val lines = listOf(
            claude("2026-12-15T10:00:00Z", oneHour = 500),
            claude("2026-12-15T10:03:00Z"),
        )
        val estimate = promptCacheEstimate(AgentType.CLAUDE, lines)!!
        assertEquals(Instant.parse("2026-12-15T10:03:00Z"), estimate.lastRequest)
        assertEquals(Duration.ofHours(1), estimate.ttl)
    }

    @Test fun `Claude 写进 5 分钟档时按 5 分钟算`() {
        val estimate = promptCacheEstimate(AgentType.CLAUDE, listOf(claude("2026-12-15T10:00:00Z", fiveMin = 300)))!!
        assertEquals(Duration.ofMinutes(5), estimate.ttl)
        assertEquals(Instant.parse("2026-12-15T10:05:00Z"), estimate.expiresAt)
    }

    @Test fun `Claude 只读不写又找不到档位时按默认 5 分钟`() {
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.CLAUDE, listOf(claude("2026-12-15T10:00:00Z")))!!.ttl)
    }

    @Test fun `Claude 子代理请求和占位回复都不算主对话的最后一次请求`() {
        val lines = listOf(
            claude("2026-12-15T10:00:00Z", fiveMin = 300),
            claude("2026-12-15T10:04:00Z", sidechain = true),
            claude("2026-12-15T10:04:30Z", model = "<synthetic>"),
        )
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), promptCacheEstimate(AgentType.CLAUDE, lines)!!.lastRequest)
    }

    @Test fun `Codex 按最后一条用量记录的时间加 30 分钟`() {
        val lines = listOf(
            """{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":18},"last_token_usage":{"input_tokens":10,"cached_input_tokens":8,"total_tokens":18}}}}""",
            """{"timestamp":"2026-12-15T10:01:00Z","type":"event_msg","payload":{"type":"token_count","info":null}}""",
        )
        val estimate = promptCacheEstimate(AgentType.CODEX, lines)!!
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), estimate.lastRequest)
        assertEquals(Duration.ofMinutes(30), estimate.ttl)
    }

    @Test fun `Pi 接 Anthropic 按记录的档位，接 OpenAI 按 30 分钟，接其他厂商按 5 分钟`() {
        val t = "2026-12-15T10:00:00Z"
        assertEquals(Duration.ofHours(1), promptCacheEstimate(AgentType.PI, listOf(pi(t, "anthropic", "anthropic-messages", 50, 50)))!!.ttl)
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, listOf(pi(t, "anthropic", "anthropic-messages", 50, 0)))!!.ttl)
        assertEquals(Duration.ofMinutes(30), promptCacheEstimate(AgentType.PI, listOf(pi(t, "openai", "openai-responses")))!!.ttl)
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, listOf(pi(t, "google", "google-generative-ai")))!!.ttl)
    }

    @Test fun `Pi 中途换厂商时不沿用前一家的档位`() {
        val toOpenAi = listOf(
            pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", 50, 50),
            pi("2026-12-15T10:02:00Z", "openai", "openai-responses"),
        )
        val openAi = promptCacheEstimate(AgentType.PI, toOpenAi)!!
        assertEquals(Instant.parse("2026-12-15T10:02:00Z"), openAi.lastRequest)
        assertEquals(Duration.ofMinutes(30), openAi.ttl)
        val toGoogle = listOf(
            pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", 50, 50),
            pi("2026-12-15T10:02:00Z", "google", "google-generative-ai"),
        )
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, toGoogle)!!.ttl)
        val backToClaude = listOf(
            pi("2026-12-15T09:00:00Z", "anthropic", "anthropic-messages", 50, 50),
            pi("2026-12-15T09:30:00Z", "openai", "openai-responses"),
            pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages"),
        )
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, backToClaude)!!.ttl)
    }

    @Test fun `用量全为零的失败或中断回复不重新计时`() {
        val zeroPi = """{"type":"message","timestamp":"2026-12-15T10:05:00Z","message":{"role":"assistant","provider":"openai","api":"openai-responses","stopReason":"error","usage":{"input":0,"output":0,"cacheRead":0,"cacheWrite":0}}}"""
        val pi = promptCacheEstimate(AgentType.PI, listOf(pi("2026-12-15T10:00:00Z", "openai", "openai-responses"), zeroPi))!!
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), pi.lastRequest)
        val zeroClaude = """{"type":"assistant","timestamp":"2026-12-15T10:05:00Z","message":{"role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":0,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}}"""
        val claude = promptCacheEstimate(AgentType.CLAUDE, listOf(claude("2026-12-15T10:00:00Z", fiveMin = 300), zeroClaude))!!
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), claude.lastRequest)
    }

    @Test fun `Codex 重复上报同一份累计用量时按最早那条计时`() {
        fun count(time: String, total: Int) =
            """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":100}}}}"""
        val lines = listOf(
            count("2026-12-15T09:50:00Z", 900),
            count("2026-12-15T10:00:00Z", 1000),
            count("2026-12-15T10:07:00Z", 1000),
            count("2026-12-15T10:12:00Z", 1000),
        )
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), promptCacheEstimate(AgentType.CODEX, lines)!!.lastRequest)
    }

    @Test fun `Pi 从请求开始时刻计时，不用回复写完的时刻`() {
        val row = """{"type":"message","timestamp":"2026-12-15T10:03:28Z","message":{"role":"assistant","provider":"anthropic","api":"anthropic-messages","timestamp":1797328800000,"usage":{"input":1,"cacheRead":10,"cacheWrite":5,"cacheWrite1h":0}}}"""
        assertEquals(Instant.ofEpochMilli(1797328800000), promptCacheEstimate(AgentType.PI, listOf(row))!!.lastRequest)
    }

    @Test fun `Claude 一条回复分几行写时取最早那行的时间，档位仍按这次写入`() {
        fun row(time: String, id: String, fiveMin: Int) =
            """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation":{"ephemeral_1h_input_tokens":0,"ephemeral_5m_input_tokens":$fiveMin}}}}"""
        val lines = listOf(
            claude("2026-12-15T09:00:00Z", oneHour = 500),
            row("2026-12-15T10:00:00Z", "msg_2", 300),
            row("2026-12-15T10:03:00Z", "msg_2", 300),
        )
        val estimate = promptCacheEstimate(AgentType.CLAUDE, lines)!!
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), estimate.lastRequest)
        assertEquals(Duration.ofMinutes(5), estimate.ttl)
    }

    @Test fun `Pi 借用 OpenAI 接口格式的其他厂商按 5 分钟估`() {
        val row = pi("2026-12-15T10:00:00Z", "deepseek", "openai-completions")
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, listOf(row))!!.ttl)
    }

    @Test fun `没有请求记录时不给估算`() {
        assertNull(promptCacheEstimate(AgentType.CLAUDE, listOf("""{"type":"user","timestamp":"2026-12-15T10:00:00Z","message":{"role":"user"}}""")))
        assertNull(promptCacheEstimate(AgentType.CODEX, emptyList()))
    }

    @Test fun `从文件尾部读到估算`() {
        val file = Files.createTempFile("imux-cache", ".jsonl")
        try {
            Files.writeString(file, claude("2026-12-15T10:00:00Z", fiveMin = 300) + "\n" + "{\"type\":\"mode\"}\n")
            assertEquals(Instant.parse("2026-12-15T10:05:00Z"), readPromptCacheEstimate(AgentType.CLAUDE, file)!!.expiresAt)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `提醒提前量是保留时长的五分之一且最多 2 分钟`() {
        val at = Instant.parse("2026-12-15T10:00:00Z")
        assertEquals(Duration.ofMinutes(1), PromptCacheEstimate(at, Duration.ofMinutes(5)).reminderLead)
        assertEquals(Duration.ofMinutes(2), PromptCacheEstimate(at, Duration.ofMinutes(30)).reminderLead)
        assertEquals(Duration.ofMinutes(2), PromptCacheEstimate(at, Duration.ofHours(1)).reminderLead)
    }

    @Test fun `Codex 上下文占比取尾部最后一次用量除以窗口`() {
        val file = Files.createTempFile("imux-context", ".jsonl")
        try {
            fun count(last: Int) = """{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":$last},"model_context_window":1000}}}"""
            Files.writeString(file, count(100) + "\n" + count(250) + "\n")
            assertEquals(0.25, readContextFraction(AgentType.CODEX, file)!!, 0.0001)
            assertNull(readContextFraction(AgentType.PI, file))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `同一次请求两档都写时按较短的 5 分钟算，Claude Code 和 Pi 接 Claude 都一样`() {
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.CLAUDE, listOf(claude("2026-12-15T10:00:00Z", oneHour = 500, fiveMin = 30)))!!.ttl)
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, listOf(pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", cacheWrite = 80, cacheWrite1h = 50)))!!.ttl)
        assertEquals(Duration.ofHours(1), promptCacheEstimate(AgentType.PI, listOf(pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", cacheWrite = 50, cacheWrite1h = 50)))!!.ttl)
    }

    @Test fun `Codex 记录没有累计用量时，按这次用量内容认出重复上报`() {
        fun count(time: String, last: Int) =
            """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":$last}}}}"""
        val lines = listOf(count("2026-12-15T10:00:00Z", 100), count("2026-12-15T10:06:00Z", 100))
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), promptCacheEstimate(AgentType.CODEX, lines)!!.lastRequest)
    }

    @Test fun `Pi 消息时间是 ISO 写法时也按请求开始计时`() {
        val row = """{"type":"message","timestamp":"2026-12-15T10:03:28Z","message":{"role":"assistant","provider":"openai","api":"openai-responses","timestamp":"2026-12-15T10:00:00Z","usage":{"input":1,"cacheRead":10}}}"""
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), promptCacheEstimate(AgentType.PI, listOf(row))!!.lastRequest)
    }
}
