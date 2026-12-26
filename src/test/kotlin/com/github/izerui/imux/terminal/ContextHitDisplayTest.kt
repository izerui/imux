package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.CacheHit
import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.time.Duration
import java.time.Instant
import javax.swing.JLabel
import javax.swing.SwingUtilities

/** 上下文轨按整个会话分「命中缓存 / 新算」两段（设计稿 .design/context-cache-hit v3）：画法、小表悬停、弹窗图例、每秒一帧的数据。 */
class ContextHitDisplayTest {
    private val session = CacheHit(read = 12_840_330, fresh = 1_269_920, output = 312_408)

    /** 在一条 100×8 的轨上画填充，取某一列中间那个像素的颜色。 */
    private fun fillPixel(agent: AgentType, fraction: Double, hit: CacheHit?, x: Int): Int {
        val image = BufferedImage(100, 8, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            paintContextFill(g, agent, fraction, hit, 0, 0, 100, 8)
        } finally {
            g.dispose()
        }
        return image.getRGB(x, 4) and 0xFFFFFF
    }

    private fun rgb(c: java.awt.Color) = c.rgb and 0xFFFFFF

    @Test fun `超限显示真实百分比，红色填充不越过轨道`() {
        val image = BufferedImage(125, 8, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            paintContextFill(graphics, AgentType.PI, 1.2, null, 0, 0, 100, 8)
        } finally {
            graphics.dispose()
        }
        assertEquals("120%", contextReadout(1.2).first)
        assertEquals(rgb(cacheLevelColor(CacheLevel.EXPIRING)), image.getRGB(97, 4) and 0xFFFFFF)
        assertEquals(0, image.getRGB(101, 4) and 0xFFFFFF)
    }

    @Test fun `不到一半时四家都是品牌色：左段实色是命中，右段同色的浅色是新算`() {
        val half = CacheHit(50, 50)
        AgentType.entries.forEach { agent ->
            val brand = AgentBrand.accent(agent)
            assertEquals("$agent 命中段是品牌实色", rgb(brand), fillPixel(agent, 0.4, half, 10))
            assertEquals("$agent 新算段是同色调淡", rgb(com.intellij.ui.ColorUtil.mix(brand, CONTEXT_TRACK, FRESH_FADE)), fillPixel(agent, 0.4, half, 30))
            assertEquals("$agent 占比以外是空的", 0, fillPixel(agent, 0.4, half, 60))
        }
    }

    @Test fun `越满越重：过半两段一起变橙，过 80% 两段一起变红`() {
        val half = CacheHit(50, 50)
        val orange = cacheLevelColor(CacheLevel.SOON)
        val red = cacheLevelColor(CacheLevel.EXPIRING)
        assertEquals(rgb(orange), fillPixel(AgentType.CODEX, 0.6, half, 10))
        assertEquals(rgb(com.intellij.ui.ColorUtil.mix(orange, CONTEXT_TRACK, FRESH_FADE)), fillPixel(AgentType.CODEX, 0.6, half, 50))
        assertEquals(rgb(red), fillPixel(AgentType.CODEX, 0.9, half, 20))
        assertEquals(rgb(com.intellij.ui.ColorUtil.mix(red, CONTEXT_TRACK, FRESH_FADE)), fillPixel(AgentType.CODEX, 0.9, half, 80))
        assertEquals("读数与轨道同档", red, contextLevelColor(AgentType.CODEX, 0.9))
    }

    @Test fun `没有拆分时整条是这一档的实色`() {
        assertEquals(rgb(AgentBrand.accent(AgentType.CLAUDE)), fillPixel(AgentType.CLAUDE, 0.3, null, 20))
        val red = rgb(cacheLevelColor(CacheLevel.EXPIRING))
        assertEquals(red, fillPixel(AgentType.CLAUDE, 0.9, null, 20))
        assertEquals(red, fillPixel(AgentType.CLAUDE, 0.9, null, 80))
    }

    @Test fun `小表上下文一行的悬停说明写出整个会话的命中缓存、命中率、新算、输出完整数字`() {
        SwingUtilities.invokeAndWait {
            val strip = StripMeter(AgentType.CLAUDE)
            strip.show(SessionMeter(0.09, null, session))
            strip.size = strip.preferredSize
            val tip = strip.getToolTipText(java.awt.event.MouseEvent(strip, 0, 0, 0, 5, 2, 0, false))!!
            assertTrue(tip, tip.startsWith(contextReadout(0.09).second))
            listOf("12,840,330", "91%", "1,269,920", "312,408").forEach { assertTrue("悬停缺「$it」：$tip", tip.contains(it)) }
        }
    }

    @Test fun `命中率读数只要两部分都不为零就在 1% 到 99% 之间，全命中与零命中照写`() {
        assertEquals("真实会话 231,588 命中、538 新算：不写成 100%", "99%", hitPercentText(CacheHit(231_588, 538).ratio!!))
        assertEquals("极少命中不写成 0%", "1%", hitPercentText(CacheHit(3, 997).ratio!!))
        assertEquals("100%", hitPercentText(CacheHit(10, 0).ratio!!))
        assertEquals("0%", hitPercentText(CacheHit(0, 10).ratio!!))
        assertEquals("94%", hitPercentText(CacheHit(84_600, 5_400).ratio!!))
    }

    @Test fun `Token 简写按 K M B 保留三位有效数字，不到一千照写`() {
        assertEquals("999", shortTokens(999))
        assertEquals("1K", shortTokens(1_000))
        assertEquals("312K", shortTokens(312_408))
        assertEquals("1.27M", shortTokens(1_269_920))
        assertEquals("12.8M", shortTokens(12_840_330))
        assertEquals("2.43B", shortTokens(2_430_106_734))
        assertEquals("末尾的 0 去掉", "1.5M", shortTokens(1_500_000))
    }

    @Test fun `没有累计时小表悬停只写占比`() {
        assertEquals(contextReadout(0.09).second, contextTooltip(0.09, null))
    }

    @Test fun `小表缺少容量时仍显示用量，补上估算后直接显示占比、不带约等号`() {
        SwingUtilities.invokeAndWait {
            val strip = StripMeter(AgentType.FREEHAND)
            val state = PromptCacheWatchState()
            val now = Instant.now()
            strip.show(state.frame("k", null, null, now, enabled = true, running = true, used = 128000).meter)
            strip.size = strip.preferredSize
            val hover = java.awt.event.MouseEvent(strip, 0, 0, 0, 5, 2, 0, false)
            assertTrue(strip.accessibleContext.accessibleName.contains("128K"))
            assertTrue(strip.getToolTipText(hover)!!.contains("128000 / ?"))
            strip.show(state.frame("k", null, 0.128, now, true, true, used = 128000, source = com.github.izerui.imux.session.WindowSource.PROVIDER).meter)
            assertTrue(strip.accessibleContext.accessibleName.endsWith(" 13%"))
            assertTrue(strip.getToolTipText(hover)!!.contains("Models.dev"))
            assertFalse(strip.getToolTipText(hover)!!.contains("≈"))
            strip.show(state.frame("k", null, 0.25, now, true, true, used = 128000).meter)
            assertTrue(strip.accessibleContext.accessibleName.endsWith(" 25%"))
            assertNull(state.frame("k", null, null, now, false, true, used = 128000).meter)
        }
    }

    @Test fun `每秒一帧把累计交给小表，没有上下文用量和占比时不带累计`() {
        val estimate = PromptCacheEstimate(Instant.parse("2026-12-17T10:00:00Z"), Duration.ofMinutes(5))
        val now = Instant.parse("2026-12-17T10:01:00Z")
        val shown = PromptCacheWatchState().frame("k", estimate, 0.4, now, enabled = true, running = false, sessionHit = session).meter!!
        assertEquals(session, shown.sessionHit)
        val noContext = PromptCacheWatchState().frame("k", estimate, null, now, enabled = true, running = false, sessionHit = session).meter!!
        assertNull(noContext.sessionHit)
    }

    private fun header(fraction: Double?, sessionHit: CacheHit?) =
        InfoHeader("/p", "main", "m", "1", fraction?.let { "${Math.round(it * 100)}%" } ?: "未上报", fraction, null, null, emptyList(),
            sessionHit = sessionHit)

    private fun ContextGauge.legendText(): String =
        hitLegend.components.filterIsInstance<JLabel>().joinToString(" ") { it.text.trim() }

    @Test fun `弹窗图例一行写出整个会话的命中缓存、新算、输出简写和命中率，悬停是完整数字`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CLAUDE)
            gauge.display(header(0.09, session))
            assertTrue(gauge.hitLegend.isVisible)
            val text = gauge.legendText()
            listOf(ImuxBundle.message("session.info.hit.read"), "12.8M", ImuxBundle.message("session.info.hit.fresh"), "1.27M",
                ImuxBundle.message("session.info.hit.output"), "312K", ImuxBundle.message("session.info.hit.rate"), "91%")
                .forEach { assertTrue("图例缺「$it」：$text", text.contains(it)) }
            assertEquals(sessionHitLine(session), gauge.hitLegend.toolTipText)
        }
    }

    @Test fun `弹窗没有累计或没有上下文占比时不显示图例`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.PI)
            gauge.display(header(0.12, null))
            assertFalse("没有任何用量记录时不显示", gauge.hitLegend.isVisible)
            gauge.display(header(null, session))
            assertFalse("没有上下文占比时上下文条是空的，图例也不显示", gauge.hitLegend.isVisible)
            gauge.display(header(0.12, session))
            assertTrue("两样都有时显示", gauge.hitLegend.isVisible)
        }
    }
}
