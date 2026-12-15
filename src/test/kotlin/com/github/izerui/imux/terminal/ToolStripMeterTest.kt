package com.github.izerui.imux.terminal

import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import javax.swing.JComponent

class ToolStripMeterTest {
    private fun tool(label: String? = null) = object : SessionTool {
        override fun state() = ToolState(com.intellij.icons.AllIcons.General.ShowInfos, "t", "d", label = label, tone = label?.let { NoticeTone.SUCCESS })
        override fun perform(anchor: JComponent) {}
    }

    /** 和截图一样的一组：审查结果、结对伙伴名、手机连接，再加双轨小表。返回 (结果文字, 每个按钮是否带字, 小表是否显示)。 */
    private fun layout(width: Int, withMeter: Boolean): Triple<String, List<Boolean>, Boolean> {
        val chip = ResultChip {}.apply { setResult(true, "已审查，无新反馈 · 17:36", "已审查") }
        val pills = listOf(ToolPill(tool()), ToolPill(tool("Codex"), pinned = true), ToolPill(tool()), ToolPill(tool("企微 · 西门吹雪")), ToolPill(tool()))
        val strip = TerminalToolStrip(chip, pills, AgentType.CLAUDE)
        strip.refresh()
        val now = Instant.now()
        if (withMeter) strip.showMeter(SessionMeter(0.08, promptCacheBar(PromptCacheEstimate(now.minusSeconds(60), Duration.ofMinutes(5)), now)))
        strip.fit(width)
        val readouts = strip.component.components.filterIsInstance<StripMeter>().single().isVisible
        return Triple(chip.text, pills.map { it.labelledNow() }, readouts)
    }

    /** 按钮自己画字，没有子组件：带字时首选宽度就是带字宽度。 */
    private fun ToolPill.labelledNow() = labelledWidth()?.let { preferredSize.width >= it } ?: false

    @Test fun `宽度够时双轨小表和完整审查结果都显示`() {
        val (chip, labels, readouts) = layout(2000, withMeter = true)
        assertTrue(readouts)
        assertEquals("已审查，无新反馈 · 17:36", chip)
        assertEquals(layout(2000, withMeter = false).second, labels)
    }

    @Test fun `读数不会挤掉按钮上的字，挤不下就先藏读数`() {
        // 从宽到窄逐档：有读数时按钮带字的情况必须和没读数时一模一样，审查结果最多缩到短文案
        var hidden = false
        for (width in 900 downTo 250 step 10) {
            val without = layout(width, withMeter = false)
            val with = layout(width, withMeter = true)
            assertEquals("宽度 $width 时按钮文字被读数挤掉", without.second, with.second)
            if (with.third) assertTrue("宽度 $width 时结果缩得比短文案还小", with.first.isNotEmpty() || without.first.isEmpty())
            else hidden = true
        }
        assertTrue("窄到一定程度应当藏起读数", hidden)
    }

    @Test fun `没有读数数据时不占位`() {
        val (_, _, readouts) = layout(2000, withMeter = false)
        assertFalse(readouts)
    }

    @Test fun `审查结果永远在最左边，双轨小表排在它后面、按钮前面`() {
        val chip = ResultChip {}.apply { setResult(true, "已审查，无新反馈 · 17:36", "已审查") }
        val pill = ToolPill(tool())
        val strip = TerminalToolStrip(chip, listOf(pill), AgentType.CLAUDE)
        val order = strip.component.components.toList()
        val meter = order.filterIsInstance<StripMeter>().single()
        assertTrue("审查结果在小表前面", order.indexOf(chip) < order.indexOf(meter))
        assertTrue("小表在按钮前面", order.indexOf(meter) < order.indexOf(pill))
    }
}
