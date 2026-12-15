package com.github.izerui.imux.terminal

import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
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

    @Test fun `收起的倒数只管这一次，下一轮的提醒 key 不同`() {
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
}
