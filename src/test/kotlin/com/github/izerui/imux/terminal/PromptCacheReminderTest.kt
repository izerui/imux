package com.github.izerui.imux.terminal

import com.github.izerui.imux.session.CacheLedgers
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


    @Test fun `两行共用的分割线是 50% 和 80% 两条，颜色是过线后上下文的颜色，80% 与压缩按钮变色的门槛是同一个数`() {
        assertEquals(listOf(0.5, 0.8), SHARED_GRID)
        assertEquals(0.8, COMPACT_NEAR_LIMIT, 0.0)
        assertEquals("50% 线橙", cacheLevelColor(CacheLevel.SOON), sharedGridColor(0.5))
        assertEquals("80% 线红", cacheLevelColor(CacheLevel.EXPIRING), sharedGridColor(0.8))
        assertEquals(contextLevelColor(com.github.izerui.imux.model.AgentType.CLAUDE, 0.5), sharedGridColor(0.5))
        assertEquals(contextLevelColor(com.github.izerui.imux.model.AgentType.CLAUDE, 0.8), sharedGridColor(0.8))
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

    // ---- 会话账本（CacheLedgers）：小表和弹窗都从这里取 ----
    private val agentCodex = com.github.izerui.imux.model.AgentType.CODEX
    private val agentClaude = com.github.izerui.imux.model.AgentType.CLAUDE
    private val agentPi = com.github.izerui.imux.model.AgentType.PI
    private fun turn(time: String, model: String = "gpt-5.6") = """{"timestamp":"$time","type":"turn_context","payload":{"model":"$model"}}"""
    private fun count(time: String, total: Int, last: Int) =
        """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":$last},"model_context_window":272000}}}"""
    private val bigOutput = List(1300) { """{"timestamp":"2026-12-15T10:20:10Z","type":"response_item","payload":{"type":"function_call_output","output":"${"x".repeat(1000)}"}}""" }
    private fun claudeRow(time: String, id: String, oneHour: Int, fiveMin: Int, model: String = "claude-opus-5-5") =
        """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"$model","usage":{"input_tokens":2,"cache_read_input_tokens":100000,"cache_creation_input_tokens":${oneHour + fiveMin},"cache_creation":{"ephemeral_1h_input_tokens":$oneHour,"ephemeral_5m_input_tokens":$fiveMin}}}}"""
    private val claudeOutput = List(1300) { """{"type":"user","timestamp":"2026-12-15T10:05:00Z","message":{"role":"user","content":"${"x".repeat(1000)}"}}""" }
    private fun piRow(time: String, id: String, provider: String, api: String, model: String, write: Int, write1h: Int) =
        """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"$provider","api":"$api","model":"$model","usage":{"input":1,"cacheRead":100000,"cacheWrite":$write,"cacheWrite1h":$write1h}}}"""
    private fun at(text: String) = java.time.Instant.parse(text)

    private fun <T> withFile(block: (java.nio.file.Path) -> T): T {
        val file = java.nio.file.Files.createTempFile("imux-ledger", ".jsonl")
        try {
            return block(file)
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }
    private fun java.nio.file.Path.write(lines: List<String>) = java.nio.file.Files.writeString(this, lines.joinToString("\n", postfix = "\n"))
    private fun java.nio.file.Path.append(lines: List<String>) =
        java.nio.file.Files.writeString(this, lines.joinToString("\n", postfix = "\n"), java.nio.file.StandardOpenOption.APPEND)
    private fun read(agent: com.github.izerui.imux.model.AgentType, file: java.nio.file.Path) = CacheLedgers.read(agent, file)!!

    @Test fun `一次写完和分几次追加写，账本读出的倒计时和占比都相同`() {
        // Codex：GPT-5.5 一轮、重复上报、换到 GPT-5.6、大段工具输出、新一轮的真实请求、再一次重复上报
        val codex = listOf(turn("2026-12-15T09:59:00Z", "gpt-5.5"), count("2026-12-15T10:00:00Z", 100, 100), count("2026-12-15T10:03:00Z", 100, 100),
            turn("2026-12-15T10:10:00Z")) + bigOutput + listOf(count("2026-12-15T10:21:00Z", 300, 200), count("2026-12-15T10:25:00Z", 300, 200))
        // Claude：写入 1 小时档、大段工具输出、只读不写、换模型、压缩
        val claude = listOf(claudeRow("2026-12-15T10:00:00Z", "m1", 500, 0)) + claudeOutput +
            listOf(claudeRow("2026-12-15T10:20:00Z", "m2", 0, 0), claudeRow("2026-12-15T10:20:01Z", "m2", 0, 0),
                """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:30:00Z","compactMetadata":{"postTokens":20000}}""")
        for ((agent, lines) in listOf(agentCodex to codex, agentClaude to claude)) {
            val whole = withFile { file -> file.write(lines); read(agent, file) }
            val pieces = withFile { file ->
                java.nio.file.Files.writeString(file, "")
                lines.chunked(7).forEach { chunk -> file.append(chunk); read(agent, file) }
                read(agent, file)
            }
            assertNotNull("$agent 有倒计时", whole.estimate)
            assertEquals("$agent 倒计时", whole.estimate, pieces.estimate)
            assertNotNull("$agent 有占比", whole.context)
            assertEquals("$agent 占比", whole.context!!, pieces.context!!, 0.0)
        }
    }

    @Test fun `第一次打开时最后一次用量已在尾部 1MB 之外，也找得到倒计时和占比`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100000, 100000)) + bigOutput)
        val snapshot = read(agentCodex, file)
        assertEquals(at("2026-12-15T10:00:00Z"), snapshot.estimate!!.lastRequest)
        assertEquals(Duration.ofMinutes(30), snapshot.estimate.ttl)
        assertEquals(com.github.izerui.imux.session.contextFraction(agentCodex, 100000, 272000)!!, snapshot.context!!, 1e-12)
        assertEquals("弹窗读到的相同", snapshot.estimate, com.github.izerui.imux.session.readPromptCacheEstimate(agentCodex, file))
    }

    @Test fun `后台期间来了新请求、随后被大段工具输出挤出尾部时，接着读找得到它`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)))
        read(agentCodex, file)
        file.append(listOf(count("2026-12-15T10:20:00Z", 200000, 150000)) + bigOutput)
        val snapshot = read(agentCodex, file)
        assertEquals(at("2026-12-15T10:20:00Z"), snapshot.estimate!!.lastRequest)
        assertEquals(com.github.izerui.imux.session.contextFraction(agentCodex, 150000, 272000)!!, snapshot.context!!, 1e-12)
    }

    @Test fun `重复上报落在换了新型号的新一轮里时不算新请求，时间和模型都按原来那次`() = withFile { file ->
        // 上一轮 10:00 没有模型记录（按认不出的型号 5 分钟）；十分钟后换到 GPT-5.6，新一轮只重复上报，再跟大段工具输出
        file.write(listOf(count("2026-12-15T10:00:00Z", 100, 100)))
        read(agentCodex, file)
        file.append(listOf(turn("2026-12-15T10:10:00Z"), count("2026-12-15T10:10:30Z", 100, 100)) + bigOutput)
        val estimate = read(agentCodex, file).estimate!!
        assertEquals("按原来那次的时间", at("2026-12-15T10:00:00Z"), estimate.lastRequest)
        assertEquals("不按新一轮的 GPT-5.6 算 30 分钟", Duration.ofMinutes(5), estimate.ttl)
    }

    @Test fun `最后一次用量之后有 400 多条没有用量的事件时仍找得到这次请求`() = withFile { file ->
        val empty = List(450) { """{"timestamp":"2026-12-15T10:00:30Z","type":"event_msg","payload":{"type":"token_count","info":null}}""" }
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)) + empty + bigOutput)
        assertEquals(at("2026-12-15T10:00:00Z"), read(agentCodex, file).estimate!!.lastRequest)
    }

    @Test fun `一行还没写完时不算，写完后算`() = withFile { file ->
        val request = count("2026-12-15T10:20:00Z", 200, 150)
        java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100) + "\n" + request.substring(0, 40))
        assertEquals("半行不算", at("2026-12-15T10:00:00Z"), read(agentCodex, file).estimate!!.lastRequest)
        java.nio.file.Files.writeString(file, request.substring(40) + "\n", java.nio.file.StandardOpenOption.APPEND)
        assertEquals("写完后算", at("2026-12-15T10:20:00Z"), read(agentCodex, file).estimate!!.lastRequest)
    }

    @Test fun `最后一行没有换行但内容完整时这次就算进去，补上换行后只记一次`() = withFile { file ->
        java.nio.file.Files.writeString(file, turn("2026-12-15T09:59:00Z") + "\n" + count("2026-12-15T10:00:00Z", 100, 100))
        var handed = 0
        val counting: (java.nio.file.Path, Long, Long, (String) -> Unit) -> Long = { f, from, size, action ->
            com.github.izerui.imux.session.forEachCompleteLine(f, from, size) { line -> if ("token_count" in line) handed++; action(line) }
        }
        val first = CacheLedgers.read(agentCodex, file, counting)!!
        assertEquals("会话里唯一的请求在没有换行的最后一行：这次就显示", at("2026-12-15T10:00:00Z"), first.estimate!!.lastRequest)
        assertEquals("还没记进账里", 0, handed)
        java.nio.file.Files.writeString(file, "\n", java.nio.file.StandardOpenOption.APPEND)
        val second = CacheLedgers.read(agentCodex, file, counting)!!
        assertEquals(first.estimate, second.estimate)
        assertEquals("补上换行后作为完整的一行记一次", 1, handed)
    }

    @Test fun `读到一半出错时整次作废，账里不会只记一半`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)))
        val before = read(agentCodex, file).estimate
        file.append(listOf(count("2026-12-15T10:20:00Z", 200, 100), turn("2026-12-15T10:21:00Z")))
        val failing: (java.nio.file.Path, Long, Long, (String) -> Unit) -> Long = { f, from, size, action ->
            com.github.izerui.imux.session.forEachCompleteLine(f, from, size) { line ->
                action(line)
                if ("turn_context" in line) throw java.io.IOException("读到一半出错")
            }
        }
        assertNull("读失败返回不知道", CacheLedgers.read(agentCodex, file, failing))
        // 再读但不交出任何新行：显示的仍是出错之前的结果，说明出错那次交出的 10:20 没有记进账里
        assertEquals(before, CacheLedgers.read(agentCodex, file) { _, from, _, _ -> from }!!.estimate)
        assertEquals("正常读一次就补上", at("2026-12-15T10:20:00Z"), read(agentCodex, file).estimate!!.lastRequest)
    }

    @Test fun `文件变短时从头重记`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100), count("2026-12-15T10:20:00Z", 200, 100)))
        assertEquals(at("2026-12-15T10:20:00Z"), read(agentCodex, file).estimate!!.lastRequest)
        file.write(listOf(count("2026-12-15T11:00:00Z", 50, 50)))
        val estimate = read(agentCodex, file).estimate!!
        assertEquals(at("2026-12-15T11:00:00Z"), estimate.lastRequest)
        assertEquals("旧内容里的模型不留下", Duration.ofMinutes(5), estimate.ttl)
    }

    @Test fun `文件被改写成更长的内容时也从头重记，不接着旧账往下读`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100, 100)))
        read(agentCodex, file)
        file.write(listOf(turn("2026-12-15T10:59:00Z", "gpt-5.5"), count("2026-12-15T11:00:00Z", 555, 55), """{"timestamp":"2026-12-15T11:00:01Z","type":"response_item","payload":{"output":"${"y".repeat(500)}"}}"""))
        val estimate = read(agentCodex, file).estimate!!
        assertEquals(at("2026-12-15T11:00:00Z"), estimate.lastRequest)
        assertEquals("按改写后这一轮的 GPT-5.5", Duration.ofMinutes(5), estimate.ttl)
    }

    @Test fun `Claude 写进 1 小时档后，隔着大段工具输出和 400 多次只读请求仍按 1 小时`() = withFile { file ->
        val reads = (1..450).map { i -> claudeRow("2026-12-15T10:%02d:%02dZ".format(i / 60, i % 60), "r$i", 0, 0) }
        file.write(listOf(claudeRow("2026-12-15T09:59:00Z", "w", 500, 0)) + claudeOutput + reads)
        assertEquals(Duration.ofHours(1), read(agentClaude, file).estimate!!.ttl)
    }

    @Test fun `Claude 换了模型后只读不写时不沿用之前的 1 小时档`() = withFile { file ->
        file.write(listOf(claudeRow("2026-12-15T10:00:00Z", "m1", 500, 0), claudeRow("2026-12-15T10:10:00Z", "m2", 0, 0, model = "claude-sonnet-5-5")))
        assertEquals(Duration.ofMinutes(5), read(agentClaude, file).estimate!!.ttl)
    }

    @Test fun `Pi 中间换过厂商又换回来时不沿用换厂商之前的档位，兼容 Claude 接口的第三方也不沿用`() {
        withFile { file ->
            file.write(listOf(piRow("2026-12-15T10:00:00Z", "a", "anthropic", "anthropic-messages", "claude-opus-5-5", 500, 500),
                piRow("2026-12-15T10:05:00Z", "b", "openai", "openai-responses", "gpt-5.6", 0, 0),
                piRow("2026-12-15T10:10:00Z", "c", "anthropic", "anthropic-messages", "claude-opus-5-5", 0, 0)))
            val estimate = read(agentPi, file).estimate!!
            assertEquals(at("2026-12-15T10:10:00Z"), estimate.lastRequest)
            assertEquals("换回 Claude 只读：按默认 5 分钟", Duration.ofMinutes(5), estimate.ttl)
        }
        withFile { file ->
            file.write(listOf(piRow("2026-12-15T10:00:00Z", "a", "anthropic", "anthropic-messages", "claude-opus-5-5", 500, 500),
                piRow("2026-12-15T10:10:00Z", "b", "kimi-coding", "anthropic-messages", "kimi-k3", 0, 0)))
            assertEquals("第三方：5 分钟", Duration.ofMinutes(5), read(agentPi, file).estimate!!.ttl)
        }
        withFile { file ->
            file.write(listOf(piRow("2026-12-15T10:00:00Z", "a", "anthropic", "anthropic-messages", "claude-opus-5-5", 500, 500),
                piRow("2026-12-15T10:10:00Z", "b", "anthropic", "anthropic-messages", "claude-opus-5-5", 0, 0)))
            assertEquals("一直是同一家同一个模型才沿用 1 小时", Duration.ofHours(1), read(agentPi, file).estimate!!.ttl)
        }
    }

    @Test fun `Claude 压缩后占比按压缩后的大小，倒计时不变；下一次请求后按新请求算`() = withFile { file ->
        file.write(listOf(claudeRow("2026-12-15T10:00:00Z", "m1", 0, 500)))
        val before = read(agentClaude, file)
        assertEquals((2 + 100000 + 500) / 1_000_000.0, before.context!!, 1e-12)
        file.append(listOf("""{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:05:00Z","compactMetadata":{"preTokens":510000,"postTokens":20000}}"""))
        val compacted = read(agentClaude, file)
        assertEquals("压缩不是新请求", before.estimate, compacted.estimate)
        assertEquals(0.02, compacted.context!!, 1e-12)
        file.append(listOf(claudeRow("2026-12-15T10:06:00Z", "m2", 0, 0)))
        assertEquals((2 + 100000) / 1_000_000.0, read(agentClaude, file).context!!, 1e-12)
    }

    @Test fun `Claude 换成认不出窗口的模型后不显示占比，不沿用之前模型的`() = withFile { file ->
        file.write(listOf(claudeRow("2026-12-15T10:00:00Z", "m1", 0, 500), claudeRow("2026-12-15T10:05:00Z", "m2", 0, 0, model = "private-unknown")))
        val snapshot = read(agentClaude, file)
        assertEquals(at("2026-12-15T10:05:00Z"), snapshot.estimate!!.lastRequest)
        assertNull(snapshot.context)
    }

    @Test fun `Codex 新用量记录没写窗口时，小表不拿上一条的窗口去算占比`() = withFile { file ->
        file.write(listOf(turn("2026-12-15T09:59:00Z"), count("2026-12-15T10:00:00Z", 100000, 100000)))
        assertNotNull(read(agentCodex, file).context)
        file.append(listOf("""{"timestamp":"2026-12-15T10:05:00Z","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":200000},"last_token_usage":{"total_tokens":150000}}}}"""))
        val snapshot = read(agentCodex, file)
        assertEquals("倒计时按新请求", at("2026-12-15T10:05:00Z"), snapshot.estimate!!.lastRequest)
        assertEquals("本次按模型标称容量估算，不沿用上次的 272000", 1050000L, snapshot.reading.window)
        assertTrue(snapshot.reading.estimated)
        assertEquals(0.13, snapshot.context!!, 1e-9)
        file.append(listOf(turn("2026-12-15T10:06:00Z", "private-unknown"),
            """{"timestamp":"2026-12-15T10:07:00Z","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":32100}}}}"""))
        val unknown = read(agentCodex, file)
        assertNull(unknown.context)
        assertEquals(32100L, unknown.reading.used)
    }

    @Test fun `续上之后倒计时从续上的时刻重新开始，档位不变`() {
        val estimate = PromptCacheEstimate(start, Duration.ofMinutes(5), requestKey = "k", source = "anthropic/claude-opus-5-5")
        val warmed = start.plusSeconds(270)
        val next = estimate.withKeepalive(warmed)
        assertEquals(warmed, next.lastRequest)
        assertEquals(Duration.ofMinutes(5), next.ttl)
        assertEquals("k", next.requestKey)
    }

    @Test fun `续上的时间早于最后一次请求时不改`() {
        val estimate = PromptCacheEstimate(start, Duration.ofMinutes(5))
        assertEquals(estimate, estimate.withKeepalive(start.minusSeconds(1)))
        assertEquals(estimate, estimate.withKeepalive(null))
    }

    @Test fun `小表缓存行的悬停说明接上保温状态，没有状态时不变`() {
        val bar = promptCacheBar(fiveMin, start)
        val meter = SessionMeter(0.1, bar)
        assertEquals(bar.tooltip + "\n保温中，至 10:30", meter.withKeepaliveStatus("保温中，至 10:30").cache!!.tooltip)
        assertEquals(meter, meter.withKeepaliveStatus(null))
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
}
