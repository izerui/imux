package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class PromptCacheEstimateTest {
    private fun claude(time: String, oneHour: Int = 0, fiveMin: Int = 0, sidechain: Boolean = false, model: String = "claude-opus-5-5") =
        """{"type":"assistant","isSidechain":$sidechain,"timestamp":"$time","message":{"role":"assistant","model":"$model","usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":$fiveMin}}}}"""

    private fun pi(time: String, provider: String, api: String, cacheWrite: Int = 0, cacheWrite1h: Int = 0, model: String = "gpt-5.6") =
        """{"type":"message","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"$api","model":"$model","usage":{"input":1,"cacheRead":10,"cacheWrite":$cacheWrite,"cacheWrite1h":$cacheWrite1h}}}"""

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

    @Test fun `Codex 新接口型号按最后一条用量记录的时间加 30 分钟`() {
        val lines = listOf(
            """{"timestamp":"2026-12-15T09:59:00Z","type":"turn_context","payload":{"model":"gpt-5.6"}}""",
            """{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":18},"last_token_usage":{"input_tokens":10,"cached_input_tokens":8,"total_tokens":18}}}}""",
            """{"timestamp":"2026-12-15T10:01:00Z","type":"event_msg","payload":{"type":"token_count","info":null}}""",
        )
        val estimate = promptCacheEstimate(AgentType.CODEX, lines)!!
        assertEquals(Instant.parse("2026-12-15T10:00:00Z"), estimate.lastRequest)
        assertEquals(Duration.ofMinutes(30), estimate.ttl)
    }

    @Test fun `Pi 接 Anthropic 按记录的档位，接 OpenAI 新接口型号按 30 分钟，接其他厂商按 5 分钟`() {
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

    /** 一行约 1KB 的无关记录（工具输出之类），用来把需要的行推到文件末尾 64KB 之外。 */
    private val filler = """{"type":"user","timestamp":"2026-12-15T10:01:00Z","message":{"role":"user","content":"${"x".repeat(1000)}"}}"""

    @Test fun `需要的行在文件末尾 64KB 之外时会往前多读`() {
        val file = Files.createTempFile("imux-cache-far", ".jsonl")
        try {
            fun row(time: String, id: String, oneHour: Int, fiveMin: Int) =
                """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":$fiveMin}}}}"""
            // 更早一次请求写进 1 小时档，之后 100KB 无关内容，最后一次请求只读不写：档位要往前找到那次写入
            val tier = listOf(row("2026-12-15T09:00:00Z", "m1", 500, 0)) + List(100) { filler } + row("2026-12-15T10:00:00Z", "m2", 0, 0)
            Files.writeString(file, tier.joinToString("\n", postfix = "\n"))
            assertEquals(Duration.ofHours(1), readPromptCacheEstimate(AgentType.CLAUDE, file)!!.ttl)
            // 同一条回复的第一行在 100KB 之前：计时要从第一行算
            val group = listOf(row("2026-12-15T09:00:00Z", "m0", 0, 300), row("2026-12-15T10:00:00Z", "m1", 0, 300)) +
                List(100) { filler } + row("2026-12-15T10:04:00Z", "m1", 0, 300)
            Files.writeString(file, group.joinToString("\n", postfix = "\n"))
            assertEquals(Instant.parse("2026-12-15T10:00:00Z"), readPromptCacheEstimate(AgentType.CLAUDE, file)!!.lastRequest)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `Pi 的保温请求会把计时续上，压缩等其他用量不算`() {
        val reply = pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", 50, 0)
        val warm = """{"type":"usage","timestamp":"2026-12-15T10:04:30Z","kind":"cache_warm","provider":"anthropic","model":"claude-opus-5-5","usage":{"input":2,"output":1,"cacheRead":98769,"cacheWrite":0}}"""
        val compaction = """{"type":"usage","timestamp":"2026-12-15T10:06:00Z","kind":"compaction","provider":"anthropic","model":"claude-opus-5-5","usage":{"input":5000,"output":800,"cacheRead":0,"cacheWrite":0}}"""
        val estimate = promptCacheEstimate(AgentType.PI, listOf(reply, warm, compaction))!!
        assertEquals("保温那一刻重新计时", Instant.parse("2026-12-15T10:04:30Z"), estimate.lastRequest)
        assertEquals("保温只读不写，档位沿用之前的写入", Duration.ofMinutes(5), estimate.ttl)
    }

    /**
     * Codex 界面上的「还剩」，照 Codex 源码 percent_of_context_window_remaining 逐字翻译（独立于被测代码）：
     * remaining as f64 / effective as f64 * 100.0，再 .clamp(0,100).round()（Rust：.5 进位）。
     */
    private fun codexRemainingShown(used: Long, window: Long): Long {
        val effective = window - 12_000
        val usedPart = maxOf(used - 12_000, 0)
        val remaining = maxOf(effective - usedPart, 0)
        val x = (remaining.toDouble() / effective.toDouble() * 100.0).coerceIn(0.0, 100.0)
        return java.math.BigDecimal(x).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
    }

    @Test fun `Codex 弹窗和图标组显示的已用与 Codex 界面的还剩加起来正好 100`() {
        // 44500 / 272000 是舍入正好卡在 .5 的例子：Codex 显示还剩 88%
        // 127700 是浮点卡在 .5 附近的例子：先算已用再用 1 减，会得 55.49999…，Codex 的顺序得 55.50000…1
        for (used in listOf(44_500L, 127_700L, 100_000L, 8_000L, 271_000L)) {
            val fraction = contextFraction(AgentType.CODEX, used, 272_000)!!
            val strip = com.github.izerui.imux.terminal.contextReadout(fraction).first
            val popup = java.text.NumberFormat.getPercentInstance(java.util.Locale.ROOT).format(fraction)
            val remaining = codexRemainingShown(used, 272_000)
            assertEquals("图标组 used=$used", "${100 - remaining}%", strip)
            assertEquals("弹窗 used=$used", "${100 - remaining}%", popup)
        }
    }

    @Test fun `Claude 的占比直接相除，窗口为零时不给`() {
        assertEquals(0.5, contextFraction(AgentType.CLAUDE, 500_000, 1_000_000)!!, 1e-9)
        assertNull(contextFraction(AgentType.CLAUDE, 1, 0))
    }

    @Test fun `图标组读 Codex 占比时用同一个算法`() {
        val file = Files.createTempFile("imux-codex-ctx", ".jsonl")
        try {
            Files.writeString(file, """{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":100000},"model_context_window":272000}}}""" + "\n")
            assertEquals(contextFraction(AgentType.CODEX, 100_000, 272_000)!!, readContextFraction(AgentType.CODEX, file)!!, 1e-12)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun codexTurn(time: String, model: String) =
        """{"timestamp":"$time","type":"turn_context","payload":{"model":"$model"}}"""
    private fun codexCount(time: String, total: Int) =
        """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":100}}}}"""

    @Test fun `Codex 按这一轮的模型估：新接口型号 30 分钟，旧型号和认不出的 5 分钟`() {
        fun ttl(model: String) = promptCacheEstimate(AgentType.CODEX,
            listOf(codexTurn("2026-12-15T09:59:00Z", model), codexCount("2026-12-15T10:00:00Z", 100), codexCount("2026-12-15T10:01:00Z", 200)))!!.ttl
        assertEquals(Duration.ofMinutes(30), ttl("gpt-5.6"))
        assertEquals(Duration.ofMinutes(30), ttl("gpt-6.3-astra"))
        assertEquals(Duration.ofMinutes(5), ttl("gpt-5.5"))
        assertEquals(Duration.ofMinutes(5), ttl("o3"))
    }

    @Test fun `Codex 换了模型时按最后一轮的模型`() {
        val lines = listOf(codexTurn("2026-12-15T09:00:00Z", "gpt-5.5"), codexCount("2026-12-15T09:01:00Z", 100),
            codexTurn("2026-12-15T10:00:00Z", "gpt-5.6"), codexCount("2026-12-15T10:01:00Z", 200))
        assertEquals(Duration.ofMinutes(30), promptCacheEstimate(AgentType.CODEX, lines)!!.ttl)
    }

    @Test fun `Pi 接 OpenAI 也按模型估`() {
        fun row(model: String) = """{"type":"message","timestamp":"2026-12-15T10:00:00Z","message":{"role":"assistant","provider":"openai","api":"openai-responses","model":"$model","usage":{"input":1,"cacheRead":10}}}"""
        assertEquals(Duration.ofMinutes(30), promptCacheEstimate(AgentType.PI, listOf(row("gpt-6-astra")))!!.ttl)
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, listOf(row("gpt-5.4")))!!.ttl)
    }

    @Test fun `Codex 长回合里这一轮的模型记录离末尾超过 1MB 也找得到，之后新的一轮只读新增部分`() {
        val file = Files.createTempFile("imux-codex-long", ".jsonl")
        try {
            val far = List(1300) { filler }   // 约 1.3MB，超过尾部读取上限
            Files.writeString(file, (listOf(codexTurn("2026-12-15T09:00:00Z", "gpt-5.6")) + far +
                codexCount("2026-12-15T10:00:00Z", 100)).joinToString("\n", postfix = "\n"))
            assertEquals("模型在 1MB 之外仍认出是新接口", Duration.ofMinutes(30), readPromptCacheEstimate(AgentType.CODEX, file)!!.ttl)
            // 追加新的一轮，换成旧型号：只读新增部分也能认出来
            Files.writeString(file, codexTurn("2026-12-15T10:10:00Z", "gpt-5.5") + "\n" + codexCount("2026-12-15T10:11:00Z", 200) + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            assertEquals(Duration.ofMinutes(5), readPromptCacheEstimate(AgentType.CODEX, file)!!.ttl)
            // 文件变短（换了内容）时从头再扫
            Files.writeString(file, codexTurn("2026-12-15T11:00:00Z", "gpt-6-astra") + "\n" + codexCount("2026-12-15T11:01:00Z", 50) + "\n")
            assertEquals(Duration.ofMinutes(30), readPromptCacheEstimate(AgentType.CODEX, file)!!.ttl)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `Codex 换了模型但新一轮还没有用量时，按最后一次请求那一轮的模型`() {
        // 上一轮 GPT-5.5（5 分钟），十分钟后换成 GPT-5.6，新请求失败没有用量：缓存仍按上一轮的 5 分钟算，不会变回还剩 20 分钟
        val lines = listOf(codexTurn("2026-12-15T09:00:00Z", "gpt-5.5"), codexCount("2026-12-15T09:01:00Z", 100),
            codexTurn("2026-12-15T09:11:00Z", "gpt-5.6"))
        val inTail = promptCacheEstimate(AgentType.CODEX, lines)!!
        assertEquals("只看尾部时", Duration.ofMinutes(5), inTail.ttl)
        val file = Files.createTempFile("imux-codex-switch", ".jsonl")
        try {
            Files.writeString(file, lines.joinToString("\n", postfix = "\n"))
            val fromFile = readPromptCacheEstimate(AgentType.CODEX, file)!!
            assertEquals("按换模型时间线查时", Duration.ofMinutes(5), fromFile.ttl)
            assertEquals(Instant.parse("2026-12-15T09:01:00Z"), fromFile.lastRequest)
            // 新一轮有了用量，就按新模型
            Files.writeString(file, codexCount("2026-12-15T09:12:00Z", 200) + "\n", java.nio.file.StandardOpenOption.APPEND)
            assertEquals(Duration.ofMinutes(30), readPromptCacheEstimate(AgentType.CODEX, file)!!.ttl)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `Pi 只认内置的 OpenAI 厂商名，名字带 openai 的自定义厂商按其他厂商估`() {
        fun ttl(provider: String) = promptCacheEstimate(AgentType.PI, listOf(
            """{"type":"message","id":"a","timestamp":"2026-12-15T10:00:00Z","message":{"role":"assistant","provider":"$provider","api":"openai-responses","model":"gpt-5.6","usage":{"input":1,"cacheRead":10}}}""",
        ))!!.ttl
        assertEquals(Duration.ofMinutes(30), ttl("openai"))
        assertEquals(Duration.ofMinutes(30), ttl("openai-codex"))
        assertEquals(Duration.ofMinutes(30), ttl("azure"))
        assertEquals("自定义的第三方厂商", Duration.ofMinutes(5), ttl("openai-proxy"))
    }

    @Test fun `Claude Code 换了模型、新请求只读不写时，不沿用旧模型的 1 小时档`() {
        fun row(time: String, id: String, model: String, oneHour: Int) =
            """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"$model","usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":0}}}}"""
        val switched = listOf(row("2026-12-15T10:00:00Z", "m1", "claude-opus-5-5", 500), row("2026-12-15T10:05:00Z", "m2", "claude-sonnet-5-5", 0))
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.CLAUDE, switched)!!.ttl)
        val same = listOf(row("2026-12-15T10:00:00Z", "m1", "claude-opus-5-5", 500), row("2026-12-15T10:05:00Z", "m2", "claude-opus-5-5", 0))
        assertEquals("同一个模型照样沿用", Duration.ofHours(1), promptCacheEstimate(AgentType.CLAUDE, same)!!.ttl)
    }

    @Test fun `Pi 在 Claude 里换了模型、新请求只读不写时，不沿用旧模型的 1 小时档`() {
        fun row(time: String, id: String, model: String, write: Int, write1h: Int) =
            """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"anthropic","api":"anthropic-messages","model":"$model","usage":{"input":1,"cacheRead":100,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
        val lines = listOf(row("2026-12-15T10:00:00Z", "a", "claude-opus-5-5", 500, 500), row("2026-12-15T10:05:00Z", "b", "claude-sonnet-5-5", 0, 0))
        assertEquals(Duration.ofMinutes(5), promptCacheEstimate(AgentType.PI, lines)!!.ttl)
    }

    @Test fun `Codex 新一轮只有上一轮的重复上报时，仍按上一轮的模型和原来的时间算`() {
        // 上一轮 GPT-5.5 在 10:00 有用量；十分钟后换成 GPT-5.6，新一轮只重复上报了同一份累计用量
        val lines = listOf(codexTurn("2026-12-15T09:59:00Z", "gpt-5.5"), codexCount("2026-12-15T10:00:00Z", 100),
            codexTurn("2026-12-15T10:10:00Z", "gpt-5.6"), codexCount("2026-12-15T10:10:30Z", 100))
        val estimate = promptCacheEstimate(AgentType.CODEX, lines)!!
        assertEquals("按原来那次的时间", Instant.parse("2026-12-15T10:00:00Z"), estimate.lastRequest)
        assertEquals("按上一轮的模型：5 分钟", Duration.ofMinutes(5), estimate.ttl)
    }

    @Test fun `Codex 新一轮的真实请求按新一轮的模型算`() {
        val lines = listOf(codexTurn("2026-12-15T09:59:00Z", "gpt-5.5"), codexCount("2026-12-15T10:00:00Z", 100),
            codexTurn("2026-12-15T10:10:00Z", "gpt-5.6"), codexCount("2026-12-15T10:10:30Z", 200))
        val estimate = promptCacheEstimate(AgentType.CODEX, lines)!!
        assertEquals(Instant.parse("2026-12-15T10:10:30Z"), estimate.lastRequest)
        assertEquals(Duration.ofMinutes(30), estimate.ttl)
    }

    @Test fun `Codex 请求之前没有这一轮的模型记录时按认不出的型号算 5 分钟`() {
        val estimate = promptCacheEstimate(AgentType.CODEX, listOf(codexCount("2026-12-15T10:00:00Z", 100)))!!
        assertEquals(Duration.ofMinutes(5), estimate.ttl)
        assertEquals("openai/", estimate.source)
    }

    /** 增量读要靠 copy() 续接：漏复制某一家的状态，续读后的估算就会跳回。前半段的状态必须影响结果，否则测不出漏复制。 */
    private fun assertCopyMidwayMatches(agent: AgentType, first: List<String>, rest: List<String>) {
        val transcript = Files.createTempFile("ledger", ".jsonl")
        val whole = CacheLedger(agent).apply { (first + rest).forEach(::accept) }
        val half = CacheLedger(agent).apply { first.forEach(::accept) }
        val resumed = half.copy().apply { rest.forEach(::accept) }
        assertTrue("一次读完要有估算，否则比较没有意义", whole.estimate() != null)
        assertEquals(whole.estimate(), resumed.estimate())
        assertEquals(whole.context(transcript), resumed.context(transcript))
        Files.deleteIfExists(transcript)
    }

    /** 和上面一样，但还要求一次读完的上下文占比不为空：占比也由前半段的状态决定时才比得出漏复制。 */
    private fun assertCopyMidwayKeepsContext(agent: AgentType, first: List<String>, rest: List<String>) {
        val transcript = Files.createTempFile("ledger", ".jsonl")
        val whole = CacheLedger(agent).apply { (first + rest).forEach(::accept) }
        val resumed = CacheLedger(agent).apply { first.forEach(::accept) }.copy().apply { rest.forEach(::accept) }
        assertTrue("一次读完要有上下文占比，否则比较没有意义", whole.context(transcript) != null)
        assertEquals(whole.estimate(), resumed.estimate())
        assertEquals(whole.context(transcript), resumed.context(transcript))
        Files.deleteIfExists(transcript)
    }

    /**
     * 后半段只放不会改写本家状态的行（Claude 的子代理请求、Codex 换模型但还没请求），
     * 最终的估算与占比全由前半段的状态决定：本家状态漏复制任何一个字段都会对不上。
     */
    @Test fun `Claude 与 Codex 的账本状态在复制后保留到续读结束`() {
        assertCopyMidwayKeepsContext(
            AgentType.CLAUDE,
            listOf(claude("2026-12-15T10:00:00Z", oneHour = 300),
                """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:00:30Z","compactMetadata":{"postTokens":50}}"""),
            listOf(claude("2026-12-15T10:01:00Z", sidechain = true)),
        )
        assertCopyMidwayKeepsContext(
            AgentType.CODEX,
            listOf(codexTurn("2026-12-15T09:59:00Z", "gpt-5.6"),
                """{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":100},"last_token_usage":{"total_tokens":100},"model_context_window":200000}}}"""),
            listOf(codexTurn("2026-12-15T10:02:00Z", "gpt-4o")),
        )
    }

    @Test fun `每家的账本读到一半复制后接着读，与一次读完结果相同`() {
        assertCopyMidwayMatches(
            AgentType.CLAUDE,
            listOf(claude("2026-12-15T10:00:00Z", oneHour = 300),
                """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:00:30Z","compactMetadata":{"postTokens":50}}"""),
            listOf(claude("2026-12-15T10:01:00Z")),
        )
        assertCopyMidwayMatches(
            AgentType.CODEX,
            listOf(codexTurn("2026-12-15T09:59:00Z", "gpt-5.6")),
            listOf("""{"timestamp":"2026-12-15T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":100},"last_token_usage":{"total_tokens":100},"model_context_window":200000}}}"""),
        )
        assertCopyMidwayMatches(
            AgentType.PI,
            listOf(pi("2026-12-15T10:00:00Z", "anthropic", "anthropic-messages", cacheWrite = 300, cacheWrite1h = 300)),
            listOf(pi("2026-12-15T10:01:00Z", "anthropic", "anthropic-messages")),
        )
    }
}
