package com.github.izerui.imux.terminal

import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class PromptCacheReminderTest {
    private val start = Instant.parse("2026-12-15T10:00:00Z")
    private val fiveMin = PromptCacheEstimate(start, Duration.ofMinutes(5))

    @Test fun `剩余时间写成分秒，满一小时带小时，过期按 0`() {
        assertEquals("3:05", formatCacheRemaining(Duration.ofSeconds(185)))
        assertEquals("1:00:00", formatCacheRemaining(Duration.ofHours(1)))
        assertEquals("0:00", formatCacheRemaining(Duration.ofSeconds(-3)))
    }

    @Test fun `倒计时线从满格往左缩短，颜色从绿到橙到红，到期后只剩灰色轨道`() {
        val zone = java.time.ZoneOffset.UTC
        val fresh = promptCacheBar(fiveMin, start.plusSeconds(60), zone)
        assertEquals(CacheLevel.FRESH, fresh.level)
        assertEquals(0.8, fresh.remaining, 0.001)
        assertEquals("4:00", fresh.text)
        assertEquals(CacheLevel.SOON, promptCacheBar(fiveMin, start.plusSeconds(190), zone).level)
        assertEquals(CacheLevel.EXPIRING, promptCacheBar(fiveMin, start.plusSeconds(250), zone).level)
        val expired = promptCacheBar(fiveMin, start.plusSeconds(300), zone)
        assertEquals(CacheLevel.EXPIRED, expired.level)
        assertEquals(0.0, expired.remaining, 0.0)
        assertEquals("到期后读数是灰色", com.intellij.util.ui.UIUtil.getContextHelpForeground(), cacheLevelColor(expired.level))
        assertNotEquals("0:00", expired.text)
        assertTrue(expired.tooltip, expired.tooltip.contains("10:05"))
    }

    @Test fun `读数按这一档最宽的写法留宽，倒数时图标组不跳`() {
        // 5 分钟档：小表在刚开始、快到期、到期后三个时刻换内容，都不要求重新布局
        val strip = StripMeter(com.github.izerui.imux.model.AgentType.CLAUDE)
        strip.show(SessionMeter(0.09, promptCacheBar(fiveMin, start.plusSeconds(10))))
        val width = strip.preferredSize.width
        for (t in listOf(250L, 299L, 400L)) {
            assertFalse("第 $t 秒换内容不应触发重新布局", strip.show(SessionMeter(0.09, promptCacheBar(fiveMin, start.plusSeconds(t)))))
            assertEquals(width, strip.preferredSize.width)
        }
        // 1 小时档：读数从 h:mm:ss 掉到 m:ss，宽度不变
        val hour = PromptCacheEstimate(start, Duration.ofHours(1))
        strip.show(SessionMeter(0.09, promptCacheBar(hour, start)))
        assertFalse(strip.show(SessionMeter(0.09, promptCacheBar(hour, start.plusSeconds(3500)))))
    }

    @Test fun `顶部倒数只在最后的提醒时段出现`() {
        assertNull(promptCacheNotice("k", fiveMin, start.plusSeconds(200)))
        val notice = promptCacheNotice("k", fiveMin, start.plusSeconds(250))
        assertTrue(notice?.text.orEmpty().contains("0:50"))
        assertNull(promptCacheNotice("k", fiveMin, start.plusSeconds(300)))
    }

    @Test fun `不同请求的倒数提示 key 不同`() {
        val next = PromptCacheEstimate(start.plusSeconds(600), Duration.ofMinutes(5))
        val first = promptCacheNotice("k", fiveMin, start.plusSeconds(250))!!
        val second = promptCacheNotice("k", next, start.plusSeconds(850))!!
        assertNotEquals(first.key, second.key)
    }

    @Test fun `弹窗灰字未到期写到期时刻，到期后写可能已失效`() {
        val zone = java.time.ZoneOffset.UTC
        val before = promptCacheStatus(fiveMin, start.plusSeconds(60), zone)
        val after = promptCacheStatus(fiveMin, start.plusSeconds(400), zone)
        assertTrue(before, before.contains("10:05"))
        assertTrue(after, after.contains("10:05"))
        assertNotEquals(before, after)
    }

    @Test fun `上下文读数到 80% 起改为建议压缩或开新会话`() {
        val (low, lowTip) = contextReadout(0.08)
        val (high, highTip) = contextReadout(0.82)
        assertEquals("8%", low)
        assertEquals("82%", high)
        assertNotEquals(lowTip.replace("8%", ""), highTip.replace("82%", ""))
    }


    @Test fun `两行共用的分割线是 50% 和 80% 两条，80% 与压缩按钮变色的门槛是同一个数`() {
        assertEquals(listOf(0.5, 0.8), SHARED_GRID)
        assertEquals(0.8, COMPACT_NEAR_LIMIT, 0.0)
        assertEquals(cacheLevelColor(CacheLevel.SOON), sharedGridColor(0.8))
        assertNotEquals(cacheLevelColor(CacheLevel.SOON), sharedGridColor(0.5))
    }

    // ---- 每秒一帧的决定（PromptCacheWatchState）----
    private val key = "s1"
    private fun expiredAt(estimate: PromptCacheEstimate) = estimate.expiresAt.plusSeconds(1)

    @Test fun `顶部倒数从无到无不提交，出现、变化、撤掉才提交`() {
        val state = PromptCacheWatchState()
        assertEquals("刚开始没有倒数，不提交 null（否则会清掉收起记录）", NoticeUpdate.Keep, state.frame(key, fiveMin, 0.1, start.plusSeconds(10), enabled = true, running = false).notice)
        val shown = state.frame(key, fiveMin, 0.1, start.plusSeconds(250), enabled = true, running = false).notice
        assertTrue("进入提醒时段要提交", shown is NoticeUpdate.Change && shown.notice != null)
        val gone = state.frame(key, fiveMin, 0.1, start.plusSeconds(250), enabled = true, running = true).notice
        assertEquals("会话又开始执行，撤掉倒数", NoticeUpdate.Change(null), gone)
        assertEquals("撤掉之后再是「无」，不重复提交", NoticeUpdate.Keep, state.frame(key, fiveMin, 0.1, start.plusSeconds(251), enabled = true, running = true).notice)
    }

    @Test fun `到期提示只闪一次`() {
        val state = PromptCacheWatchState()
        state.onEstimate(null, fiveMin, start)
        assertNotNull(state.frame(key, fiveMin, null, expiredAt(fiveMin), enabled = true, running = false).flash)
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin).plusSeconds(1), enabled = true, running = false).flash)
    }

    @Test fun `读到时已经到期的不补闪`() {
        val state = PromptCacheWatchState()
        state.onEstimate(null, fiveMin, start.plusSeconds(400))
        assertNull(state.frame(key, fiveMin, null, start.plusSeconds(401), enabled = true, running = false).flash)
    }

    @Test fun `到期那一刻标签不在屏幕上，之后切回来也不补闪`() {
        val state = PromptCacheWatchState()
        state.onEstimate(null, fiveMin, start)
        state.offscreen(fiveMin, expiredAt(fiveMin))
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin).plusSeconds(60), enabled = true, running = false).flash)
    }

    @Test fun `到期那一刻开关关着，之后打开也不补闪`() {
        val state = PromptCacheWatchState()
        state.onEstimate(null, fiveMin, start)
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin), enabled = false, running = false).flash)
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin).plusSeconds(5), enabled = true, running = false).flash)
    }

    @Test fun `到期那一刻会话在执行，停下后也不补闪`() {
        val state = PromptCacheWatchState()
        state.onEstimate(null, fiveMin, start)
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin), enabled = true, running = true).flash)
        assertNull(state.frame(key, fiveMin, null, expiredAt(fiveMin).plusSeconds(5), enabled = true, running = false).flash)
    }

    @Test fun `执行中小表照常显示，开关关着时不显示`() {
        val state = PromptCacheWatchState()
        assertNotNull(state.frame(key, fiveMin, 0.3, start.plusSeconds(10), enabled = true, running = true).meter)
        assertNull(state.frame(key, fiveMin, 0.3, start.plusSeconds(10), enabled = false, running = false).meter)
    }

    @Test fun `换会话时撤掉挂着的倒数，下一个请求还能再闪`() {
        val state = PromptCacheWatchState()
        state.frame(key, fiveMin, null, start.plusSeconds(250), enabled = true, running = false)
        assertEquals(NoticeUpdate.Change(null), state.reset())
        val next = PromptCacheEstimate(start.plusSeconds(600), Duration.ofMinutes(5))
        state.onEstimate(null, next, start.plusSeconds(600))
        assertNotNull(state.frame("s2", next, null, expiredAt(next), enabled = true, running = false).flash)
    }

    @Test fun `时钟往回调时剩余时间不超过保留时长`() {
        assertEquals(Duration.ofMinutes(5), fiveMin.remaining(start.minusSeconds(3600)))
        assertEquals("读数也不会变成一小时以上", "5:00", promptCacheBar(fiveMin, start.minusSeconds(3600)).text)
    }

    @Test fun `没读到新请求时，只有查证过确实没有新请求才沿用上次的两个值，否则清空`() {
        assertEquals(fiveMin to 0.3, mergeRead(fiveMin, 0.3, null, null, noNewRequest = true))
        assertEquals(null to null, mergeRead(fiveMin, 0.3, null, null, noNewRequest = false))
    }

    @Test fun `读到了新请求就完全以这次为准，认不出窗口的模型不沿用上一个模型的占比`() {
        // 同一会话从 Claude 切到认不出窗口大小的 GLM：缓存倒计时更新，占比不显示
        val next = PromptCacheEstimate(start.plusSeconds(60), Duration.ofMinutes(5))
        assertEquals(next to null, mergeRead(fiveMin, 0.3, next, null, noNewRequest = true))
        assertEquals(next to 0.5, mergeRead(fiveMin, 0.3, next, 0.5, noNewRequest = false))
    }

    private val agentCodex = com.github.izerui.imux.model.AgentType.CODEX
    private fun turn(time: String) = """{"timestamp":"$time","type":"turn_context","payload":{"model":"gpt-5.6"}}"""
    private fun count(time: String, total: Int, last: Int) =
        """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":$last},"model_context_window":272000}}}"""
    private val bigOutput = List(1300) { """{"timestamp":"2026-12-15T10:20:10Z","type":"response_item","payload":{"type":"function_call_output","output":"${"x".repeat(1000)}"}}""" }

    @Test fun `后台期间有了新请求、随后又被大段工具输出挤出尾部时，查新写入的部分能找到这次请求`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-bg", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val checkedTo = java.nio.file.Files.size(file)
            // 标签在后台：先来了一次新请求，再来约 1.3MB 工具输出
            java.nio.file.Files.writeString(file, (listOf(count("2026-12-15T10:20:00Z", 200000, 150000)) + bigOutput).joinToString("\n", postfix = "\n"),
                java.nio.file.StandardOpenOption.APPEND)
            assertNull("只看尾部读不到", com.github.izerui.imux.session.readPromptCacheEstimate(agentCodex, file))
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo)!!
            assertEquals("找到了后台期间的新请求", java.time.Instant.parse("2026-12-15T10:20:00Z"), since.estimate!!.lastRequest)
            assertEquals(com.github.izerui.imux.session.contextFraction(agentCodex, 150000, 272000)!!, since.context!!, 1e-12)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `新写入的部分确实没有请求时，查证结果为没有新请求，并记下读到的位置`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-none", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file, bigOutput.joinToString("\n", postfix = "\n"), java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo)!!
            assertNull(since.estimate)
            assertEquals("读到了文件末尾", java.nio.file.Files.size(file), since.scannedTo)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `上次读到时一行还没写完，查新写入的部分时从这一行开头读起`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-half", ".jsonl")
        try {
            val first = turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n"
            val request = count("2026-12-15T10:20:00Z", 200000, 150000)
            // 上次读的时候这条请求只写了一半
            java.nio.file.Files.writeString(file, first + request.substring(0, 40))
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file, request.substring(40) + "\n", java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:20:00Z"), since.estimate!!.lastRequest)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `后台期间只有一次重复上报、随后被挤出尾部时，查新写入的部分不把它当新请求`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-dup", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val before = com.github.izerui.imux.session.readPromptCacheEstimate(agentCodex, file)!!
            val checkedTo = java.nio.file.Files.size(file)
            // 十分钟后重复上报同一份累计用量，再来约 1.3MB 工具输出
            java.nio.file.Files.writeString(file, (listOf(count("2026-12-15T10:10:00Z", 100, 100)) + bigOutput).joinToString("\n", postfix = "\n"),
                java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo, before)!!
            assertNull("重复上报不算新请求，倒计时不会多出十分钟", since.estimate)
            assertNotNull("不告诉它上次的请求时，确实会把重复上报认作一次请求（说明去重起了作用）",
                com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo)!!.estimate)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `刚打开标签时最后一次用量已在尾部 1MB 之外，从头查一遍能找到`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-open", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100000, 100000)) + bigOutput)
                .joinToString("\n", postfix = "\n"))
            assertNull("只看尾部读不到", com.github.izerui.imux.session.readPromptCacheEstimate(agentCodex, file))
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:00:00Z"), since.estimate!!.lastRequest)
            assertEquals(Duration.ofMinutes(30), since.estimate!!.ttl)
            assertNotNull("占比也有", since.context)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `先有大段工具输出再重复上报时，尾部只剩重复记录，会标成没看全，弹窗的读法按原来那次请求计时`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-dup-tail", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)) + bigOutput +
                count("2026-12-15T10:10:00Z", 100, 100)).joinToString("\n", postfix = "\n"))
            val tail = com.github.izerui.imux.session.readPromptCacheScan(agentCodex, file)!!
            assertEquals("尾部只看得到 10:10 的重复记录", java.time.Instant.parse("2026-12-15T10:10:00Z"), tail.estimate.lastRequest)
            assertFalse("所以标成没看全，交给查证", tail.complete)
            assertEquals("弹窗从头查后按原来 10:00 那次计时", java.time.Instant.parse("2026-12-15T10:00:00Z"),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file)!!.lastRequest)
            // 图标组继续读的情形：上次读到 10:00 那次、查到了 [checkedTo]，新增部分里只有它的重复上报
            val previous = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!.estimate!!
            val sinceDup = com.github.izerui.imux.session.readSince(agentCodex, file, 0L, previous)!!
            assertNull("去重后没有新请求，沿用上次的读数", sinceDup.estimate)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `弹窗的读法在最后一次用量被挤出尾部 1MB 时也能找到`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-popup", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100000, 100000)) + bigOutput)
                .joinToString("\n", postfix = "\n"))
            assertEquals(java.time.Instant.parse("2026-12-15T10:00:00Z"),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file)!!.lastRequest)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    private fun claudeRow(time: String, id: String, oneHour: Int, fiveMin: Int) =
        """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"cache_read_input_tokens":100000,"cache_creation_input_tokens":${oneHour + fiveMin},"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":$fiveMin}}}}"""
    private val claudeOutput = List(1300) { """{"type":"user","timestamp":"2026-12-15T10:05:00Z","message":{"role":"user","content":"${"x".repeat(1000)}"}}""" }

    @Test fun `上次写进 1 小时档、隔着大段工具输出的新请求只读不写时，查新写入部分和弹窗都按 1 小时`() {
        val agent = com.github.izerui.imux.model.AgentType.CLAUDE
        val file = java.nio.file.Files.createTempFile("imux-claude-tier", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, claudeRow("2026-12-15T10:00:00Z", "m1", 500, 0) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            assertEquals(Duration.ofHours(1), previous.ttl)
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file, (claudeOutput + claudeRow("2026-12-15T10:20:00Z", "m2", 0, 0)).joinToString("\n", postfix = "\n"),
                java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:20:00Z"), since.estimate!!.lastRequest)
            assertEquals("图标组沿用上次的 1 小时档", Duration.ofHours(1), since.estimate!!.ttl)
            assertEquals("弹窗从头查也是 1 小时，两边一致", Duration.ofHours(1),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agent, file)!!.ttl)
            assertEquals("不带上次的估算时只能按默认 5 分钟（说明沿用起了作用）", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readSince(agent, file, checkedTo)!!.estimate!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `Pi 换了厂商时不沿用上一家的档位`() {
        val agent = com.github.izerui.imux.model.AgentType.PI
        val file = java.nio.file.Files.createTempFile("imux-pi-tier", ".jsonl")
        try {
            fun row(time: String, id: String, provider: String, api: String, model: String, write: Int, write1h: Int) =
                """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"$api","model":"$model","usage":{"input":1,"cacheRead":100000,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
            java.nio.file.Files.writeString(file, row("2026-12-15T10:00:00Z", "a", "openai", "openai-responses", "gpt-5.6", 0, 0) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file, row("2026-12-15T10:10:00Z", "b", "anthropic", "anthropic-messages", "claude-opus-5-5", 0, 0) + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            assertEquals("接 Claude 的新请求看不出档位时按 Claude 默认 5 分钟，不沿用 OpenAI 的 30 分钟", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!.estimate!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `Pi 中间换过厂商又换回来时，不沿用换厂商之前的档位，小表和弹窗一致`() {
        val agent = com.github.izerui.imux.model.AgentType.PI
        val file = java.nio.file.Files.createTempFile("imux-pi-switch-back", ".jsonl")
        try {
            fun row(time: String, id: String, provider: String, api: String, model: String, write: Int, write1h: Int) =
                """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"$api","model":"$model","usage":{"input":1,"cacheRead":100000,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
            // 上次：Claude 写进 1 小时档
            java.nio.file.Files.writeString(file, row("2026-12-15T10:00:00Z", "a", "anthropic", "anthropic-messages", "claude-opus-5-5", 500, 500) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            assertEquals(Duration.ofHours(1), previous.ttl)
            val checkedTo = java.nio.file.Files.size(file)
            // 后台：切到 OpenAI，再切回 Claude 只读，然后大段工具输出
            val later = listOf(
                row("2026-12-15T10:05:00Z", "b", "openai", "openai-responses", "gpt-5.6", 0, 0),
                row("2026-12-15T10:10:00Z", "c", "anthropic", "anthropic-messages", "claude-opus-5-5", 0, 0),
            ) + List(1300) { """{"type":"message","id":"t","timestamp":"2026-12-15T10:11:00Z","message":{"role":"toolResult","content":"${"x".repeat(1000)}"}}""" }
            java.nio.file.Files.writeString(file, later.joinToString("\n", postfix = "\n"), java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:10:00Z"), since.estimate!!.lastRequest)
            assertEquals("中间换过厂商，按 Claude 默认 5 分钟，不沿用 1 小时", Duration.ofMinutes(5), since.estimate!!.ttl)
            assertEquals("弹窗从头查同样是 5 分钟", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agent, file)!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `没有新请求但做过 compact 时，占比用新算的或不显示，倒计时仍沿用`() {
        assertEquals("尾部算得出压缩后的占比就用它", fiveMin to 0.02, mergeRead(fiveMin, 0.51, null, 0.02, noNewRequest = true, contextChanged = true))
        assertEquals("算不出又做过压缩就不显示", fiveMin to null, mergeRead(fiveMin, 0.51, null, null, noNewRequest = true, contextChanged = true))
        assertEquals("没做过压缩才沿用上次的占比", fiveMin to 0.51, mergeRead(fiveMin, 0.51, null, null, noNewRequest = true, contextChanged = false))
    }

    @Test fun `新写入的部分里有压缩记录时，查证结果会标出来`() {
        val agent = com.github.izerui.imux.model.AgentType.CLAUDE
        val file = java.nio.file.Files.createTempFile("imux-claude-compact", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, claudeRow("2026-12-15T10:00:00Z", "m1", 0, 500) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file,
                """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:05:00Z","compactMetadata":{"preTokens":510000,"postTokens":20000}}""" + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!
            assertNull("压缩不是新请求", since.estimate)
            assertTrue(since.compacted)
            assertEquals("尾部算出的是压缩后的占比", 0.02, com.github.izerui.imux.session.readContextFraction(agent, file)!!, 1e-9)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `Pi 从 Claude 切到兼容 Claude 接口的第三方模型时，不沿用 Claude 的档位，小表和弹窗都按 5 分钟`() {
        val agent = com.github.izerui.imux.model.AgentType.PI
        val file = java.nio.file.Files.createTempFile("imux-pi-thirdparty", ".jsonl")
        try {
            fun row(time: String, id: String, provider: String, model: String, write: Int, write1h: Int) =
                """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"anthropic-messages","model":"$model","usage":{"input":1,"cacheRead":100000,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
            java.nio.file.Files.writeString(file, row("2026-12-15T10:00:00Z", "a", "anthropic", "claude-opus-5-5", 500, 500) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            assertEquals(Duration.ofHours(1), previous.ttl)
            val checkedTo = java.nio.file.Files.size(file)
            java.nio.file.Files.writeString(file, row("2026-12-15T10:10:00Z", "b", "kimi-coding", "kimi-k3", 0, 0) + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            assertEquals("只看尾部：碰到换厂商就停，按 5 分钟", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!.ttl)
            assertEquals("查新写入部分：不沿用 Claude 的 1 小时", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!.estimate!!.ttl)
            assertEquals("弹窗：同样 5 分钟", Duration.ofMinutes(5),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agent, file)!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `文件有新内容时马上读，不受读失败后的补读等待限制；没变化时等到补读时刻才读`() {
        val now = start
        val retryLater = now.plusSeconds(5)
        assertTrue("文件变大了：马上读，即使还没到补读时刻", shouldRead(2_000, 1_000, pathChanged = false, retryAt = retryLater, now = now))
        assertTrue("换了文件：马上读", shouldRead(1_000, 1_000, pathChanged = true, retryAt = retryLater, now = now))
        assertFalse("没变化、还没到补读时刻：不读", shouldRead(1_000, 1_000, pathChanged = false, retryAt = retryLater, now = now))
        assertTrue("没变化、到了补读时刻：读", shouldRead(1_000, 1_000, pathChanged = false, retryAt = retryLater, now = retryLater))
        assertFalse("没变化、也没有要补读的：不读", shouldRead(1_000, 1_000, pathChanged = false, retryAt = null, now = now))
    }

    // ---- 每次读文件后的决定（decideRead）----
    private val previousRead = PromptCacheEstimate(start, Duration.ofMinutes(30), requestKey = "100")
    private val duplicateTail = com.github.izerui.imux.session.EstimateScan(PromptCacheEstimate(start.plusSeconds(600), Duration.ofMinutes(30), requestKey = "100"), complete = false)

    @Test fun `尾部看全了就用尾部的结果，查过的位置推进到文件末尾`() {
        val scan = com.github.izerui.imux.session.EstimateScan(fiveMin, complete = true)
        assertEquals(ReadDecision(true, fiveMin, 0.2, retry = false, checkedTo = 5_000), decideRead(scan, 0.2, null, true, previousRead, 0.1, 5_000))
    }

    @Test fun `尾部没看全、查证又没做成时，不用尾部那条重复上报重新倒数，保持上次的样子并稍后补读`() {
        val decision = decideRead(duplicateTail, 0.3, since = null, continuing = true, previous = previousRead, previousContext = 0.1, size = 5_000)
        assertFalse("这次不改显示", decision.apply)
        assertTrue("稍后补读", decision.retry)
        assertNull("查过的位置不推进", decision.checkedTo)
    }

    @Test fun `尾部没看全、查证查到新请求就用它`() {
        val found = PromptCacheEstimate(start.plusSeconds(900), Duration.ofMinutes(30), requestKey = "200")
        val since = com.github.izerui.imux.session.SinceRead(found, 0.4, scannedTo = 5_000)
        assertEquals(ReadDecision(true, found, 0.4, retry = false, checkedTo = 5_000), decideRead(duplicateTail, 0.3, since, true, previousRead, 0.1, 5_000))
    }

    @Test fun `尾部没看全、查证确实没有新请求时沿用上次的倒计时，不按尾部的重复上报计时`() {
        val since = com.github.izerui.imux.session.SinceRead(null, null, scannedTo = 4_900)
        val decision = decideRead(duplicateTail, null, since, continuing = true, previous = previousRead, previousContext = 0.1, size = 5_000)
        assertEquals(previousRead, decision.estimate)
        assertEquals(0.1, decision.context!!, 0.0)
        assertEquals(4_900L, decision.checkedTo)
    }

    @Test fun `查证确实没有新请求时算查完，文件不变就不再定时重读`() {
        val since = com.github.izerui.imux.session.SinceRead(null, null, scannedTo = 5_000)
        val decision = decideRead(duplicateTail, null, since, continuing = true, previous = previousRead, previousContext = 0.1, size = 5_000)
        assertFalse("不安排补读", decision.retry)
        // 每秒循环：文件大小没变、没有补读时刻，就不读
        val now = start.plusSeconds(3_600)
        assertFalse(shouldRead(5_000, 5_000, pathChanged = false, retryAt = null, now = now))
        // 有新内容写进来（包括末尾那半行写完）就读
        assertTrue(shouldRead(5_100, 5_000, pathChanged = false, retryAt = null, now = now))
    }

    @Test fun `第一次读而整个文件都没有请求时什么都不显示`() {
        val since = com.github.izerui.imux.session.SinceRead(null, null, scannedTo = 300)
        val decision = decideRead(null, null, since, continuing = false, previous = null, previousContext = null, size = 300)
        assertTrue(decision.apply)
        assertNull(decision.estimate)
        assertNull(decision.context)
    }

    @Test fun `弹窗从头查失败时不显示缓存，不退回尾部那条重复上报`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-popup-fail", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)) + bigOutput +
                count("2026-12-15T10:10:00Z", 100, 100)).joinToString("\n", postfix = "\n"))
            assertNull("从头查失败：不显示", com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file) { _, _ -> null })
            assertEquals("从头查成功：按原来 10:00 那次", java.time.Instant.parse("2026-12-15T10:00:00Z"),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file)!!.lastRequest)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `Claude 写入 1 小时档后连续 400 多次只读请求，从头查仍按 1 小时`() {
        val agent = com.github.izerui.imux.model.AgentType.CLAUDE
        val file = java.nio.file.Files.createTempFile("imux-claude-many-reads", ".jsonl")
        try {
            val reads = (1..450).map { i -> claudeRow("2026-12-15T10:%02d:%02dZ".format(i / 60, i % 60), "r$i", 0, 0) }
            java.nio.file.Files.writeString(file, (listOf(claudeRow("2026-12-15T09:59:00Z", "w", 500, 0)) + reads).joinToString("\n", postfix = "\n"))
            assertEquals(Duration.ofHours(1), com.github.izerui.imux.session.readSince(agent, file, 0L)!!.estimate!!.ttl)
            assertEquals("弹窗的读法同样是 1 小时", Duration.ofHours(1), com.github.izerui.imux.session.readPromptCacheEstimateThorough(agent, file)!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `换厂商的记录被挤出留下的 400 条时，仍不沿用换厂商之前的档位`() {
        val agent = com.github.izerui.imux.model.AgentType.PI
        val file = java.nio.file.Files.createTempFile("imux-pi-switch-far", ".jsonl")
        try {
            fun row(i: Int, provider: String, api: String, model: String, write: Int, write1h: Int) =
                """{"type":"message","id":"p$i","timestamp":"2026-12-15T10:00:00Z","message":{"role":"assistant","provider":"$provider","api":"$api","model":"$model","usage":{"input":1,"cacheRead":100000,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
            java.nio.file.Files.writeString(file, row(0, "anthropic", "anthropic-messages", "claude-opus-5-5", 500, 500) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agent, file)!!
            val checkedTo = java.nio.file.Files.size(file)
            // 换到 OpenAI 一次，再换回 Claude 后连续 450 次只读：换厂商那条早被挤出留下的 400 条
            val later = listOf(row(1, "openai", "openai-responses", "gpt-5.6", 0, 0)) +
                (2..451).map { row(it, "anthropic", "anthropic-messages", "claude-opus-5-5", 0, 0) }
            java.nio.file.Files.writeString(file, later.joinToString("\n", postfix = "\n"), java.nio.file.StandardOpenOption.APPEND)
            assertEquals(Duration.ofMinutes(5), com.github.izerui.imux.session.readSince(agent, file, checkedTo, previous)!!.estimate!!.ttl)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `时间线读不到、模型记录又在尾部 1MB 之外时，从头查证仍认得出新型号`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-model-far", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z")) + bigOutput + count("2026-12-15T10:20:00Z", 100000, 100000))
                .joinToString("\n", postfix = "\n"))
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L, codexTimeline = { null })!!
            assertEquals("gpt-5.6 按 30 分钟，不误算成 5 分钟", Duration.ofMinutes(30), since.estimate!!.ttl)
            assertTrue(since.certain)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `先读到换模型、新请求后来才写入，时间线又读不到时，不沿用旧模型，标成不确定并从头再查`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-switch-before", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val previous = com.github.izerui.imux.session.readPromptCacheEstimate(agentCodex, file)!!
            assertEquals("gpt-5.6", com.github.izerui.imux.session.codexModelOf(previous))
            // 换成 GPT-5.5：换模型记录先写进来，并且被读过（已查的位置推进到这里）
            java.nio.file.Files.writeString(file, """{"timestamp":"2026-12-15T10:10:00Z","type":"turn_context","payload":{"model":"gpt-5.5"}}""" + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            val checkedTo = java.nio.file.Files.size(file)
            // 新请求的用量后来才写入
            java.nio.file.Files.writeString(file, count("2026-12-15T10:11:00Z", 200, 100) + "\n", java.nio.file.StandardOpenOption.APPEND)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo, previous, codexTimeline = { null })!!
            assertFalse("不沿用旧模型的 30 分钟，标成不确定", since.certain)
            val decision = decideRead(null, null, since, continuing = true, previous = previous, previousContext = null, size = java.nio.file.Files.size(file))
            assertEquals("下次从文件开头查", 0L, decision.checkedTo)
            assertTrue(decision.retry)
            // 从开头查：即使时间线仍读不到，也看得到换模型记录，认出是 GPT-5.5
            val rescan = com.github.izerui.imux.session.readSince(agentCodex, file, 0L, decision.estimate, codexTimeline = { null })!!
            assertEquals(Duration.ofMinutes(5), rescan.estimate!!.ttl)
            assertEquals("gpt-5.5", com.github.izerui.imux.session.codexModelOf(rescan.estimate))
            assertTrue(rescan.certain)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `从开头查完仍找不到模型时先按 5 分钟显示，当作查完，不再定时重扫`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-model-none", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, count("2026-12-15T10:20:00Z", 100, 100) + "\n")
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L, codexTimeline = { null })!!
            assertEquals(Duration.ofMinutes(5), since.estimate!!.ttl)
            assertFalse("不确定", since.certain)
            assertTrue("这次是从开头查的", since.fromStart)
            val decision = decideRead(null, null, since, continuing = false, previous = null, previousContext = null, size = 100)
            assertTrue("先按 5 分钟显示", decision.apply)
            assertFalse("从开头查过还不确定，再查也一样：不定时重扫整个文件", decision.retry)
            assertEquals("当作查完，位置推进到末尾", 100L, decision.checkedTo)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `模型一度不确定、请求又被挤出尾部时，时间线恢复后补读能改成正确的时长`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-model-recover", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val checkedTo = java.nio.file.Files.size(file)
            // 新请求写进来后又被约 1.3MB 工具输出挤出尾部
            java.nio.file.Files.writeString(file, (listOf(count("2026-12-15T10:20:00Z", 200, 100)) + bigOutput).joinToString("\n", postfix = "\n"),
                java.nio.file.StandardOpenOption.APPEND)
            // 第一次查证：时间线读不到，而且这一段里没有模型记录 → 不确定，先按 5 分钟
            val first = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo, previous = null, codexTimeline = { null })!!
            assertFalse(first.certain)
            val decision = decideRead(null, null, first, continuing = true, previous = null, previousContext = null, size = java.nio.file.Files.size(file))
            assertEquals(0L, decision.checkedTo)
            // 补读：时间线恢复，从开头重新查，拿不确定的那次去重也不会把它当重复
            val retry = com.github.izerui.imux.session.readSince(agentCodex, file, decision.checkedTo!!, previous = decision.estimate)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:20:00Z"), retry.estimate!!.lastRequest)
            assertEquals("改成 gpt-5.6 的 30 分钟", Duration.ofMinutes(30), retry.estimate!!.ttl)
            assertTrue(retry.certain)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `上一轮没记下模型、换了新型号的新一轮只重复上报时，仍是原来那次请求，不重新按 30 分钟起算`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-dup-unknown", ".jsonl")
        try {
            // 上一轮 10:00 有用量，但没有这一轮的模型记录：先按 5 分钟、标成不确定
            java.nio.file.Files.writeString(file, count("2026-12-15T10:00:00Z", 100, 100) + "\n")
            val previous = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!.estimate!!
            assertNull(com.github.izerui.imux.session.codexModelOf(previous))
            val checkedTo = java.nio.file.Files.size(file)
            // 十分钟后换到 GPT-5.6，新一轮只重复上报了同一份累计用量
            java.nio.file.Files.writeString(file, turn("2026-12-15T10:10:00Z") + "\n" + count("2026-12-15T10:10:30Z", 100, 100) + "\n",
                java.nio.file.StandardOpenOption.APPEND)
            val size = java.nio.file.Files.size(file)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, checkedTo, previous)!!
            assertEquals("按原来那次的时间", java.time.Instant.parse("2026-12-15T10:00:00Z"), since.estimate!!.lastRequest)
            assertEquals("不按新一轮的 GPT-5.6 算 30 分钟", Duration.ofMinutes(5), since.estimate!!.ttl)
            assertFalse("那次的模型仍不知道", since.certain)
            val decision = decideRead(null, null, since, continuing = true, previous = previous, previousContext = null, size = size)
            assertTrue("还会补读", decision.retry)
            assertEquals("补读从文件开头查", 0L, decision.checkedTo)
            // 从开头补读：仍是同一次请求，时间不变；查完当作结束，不再定时重扫
            val rescan = com.github.izerui.imux.session.readSince(agentCodex, file, 0L, decision.estimate)!!
            assertEquals(java.time.Instant.parse("2026-12-15T10:00:00Z"), rescan.estimate!!.lastRequest)
            assertEquals(Duration.ofMinutes(5), rescan.estimate!!.ttl)
            val settled = decideRead(null, null, rescan, continuing = true, previous = decision.estimate, previousContext = null, size = size)
            assertFalse(settled.retry)
            assertEquals(size, settled.checkedTo)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `最后一次用量之后有 400 多条没有用量的事件和大段工具输出时，小表从头查和弹窗都还找得到这次请求`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-null-info", ".jsonl")
        try {
            val empty = List(450) { """{"timestamp":"2026-12-15T10:00:30Z","type":"event_msg","payload":{"type":"token_count","info":null}}""" }
            java.nio.file.Files.writeString(file, (listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)) + empty + bigOutput)
                .joinToString("\n", postfix = "\n"))
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!
            assertEquals("小表从头查", java.time.Instant.parse("2026-12-15T10:00:00Z"), since.estimate!!.lastRequest)
            assertEquals(Duration.ofMinutes(30), since.estimate!!.ttl)
            assertEquals("弹窗", java.time.Instant.parse("2026-12-15T10:00:00Z"),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file)!!.lastRequest)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `唯一一次请求在最后一行且没有换行时，小表从头查和弹窗都找得到，补上换行后不当成新请求`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-no-newline", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100))
            val size = java.nio.file.Files.size(file)
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!
            assertEquals("小表从头查", java.time.Instant.parse("2026-12-15T10:00:00Z"), since.estimate!!.lastRequest)
            assertEquals("读到的位置推进到末尾", size, since.scannedTo)
            assertEquals("弹窗", java.time.Instant.parse("2026-12-15T10:00:00Z"),
                com.github.izerui.imux.session.readPromptCacheEstimateThorough(agentCodex, file)!!.lastRequest)
            // 之后补上换行：接着读时这条记录会再读到一遍，按同一次请求去重，不重新倒数
            java.nio.file.Files.writeString(file, "\n", java.nio.file.StandardOpenOption.APPEND)
            val next = com.github.izerui.imux.session.readSince(agentCodex, file, since.scannedTo, since.estimate)!!
            assertNull(next.estimate)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `最后一行没写完、还不是完整 JSON 时不交出去，留到下次`() {
        val file = java.nio.file.Files.createTempFile("imux-codex-half-line", ".jsonl")
        try {
            val whole = count("2026-12-15T10:00:00Z", 100, 100)
            java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + whole.dropLast(5))
            val since = com.github.izerui.imux.session.readSince(agentCodex, file, 0L)!!
            assertNull(since.estimate)
            assertEquals("停在半行开头", (turn("2026-12-15T09:59:00Z") + "\n").toByteArray().size.toLong(), since.scannedTo)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    @Test fun `只查了新增部分而不确定时，补读改从开头查`() {
        val uncertain = com.github.izerui.imux.session.SinceRead(PromptCacheEstimate(start, Duration.ofMinutes(5)), null, scannedTo = 900, certain = false, fromStart = false)
        val decision = decideRead(null, null, uncertain, continuing = true, previous = null, previousContext = null, size = 1_000)
        assertTrue(decision.retry)
        assertEquals(0L, decision.checkedTo)
    }
}
