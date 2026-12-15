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
}
