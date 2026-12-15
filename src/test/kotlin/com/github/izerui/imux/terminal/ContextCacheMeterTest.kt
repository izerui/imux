package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import javax.swing.SwingUtilities

class ContextCacheMeterTest {
    private fun header(fraction: Double?, cache: PromptCacheEstimate?) =
        InfoHeader("/p", "main", "m", "1", fraction?.let { "${Math.round(it * 100)}%" } ?: "未上报", fraction, null, null, emptyList(), cache = cache)

    /** 双轨表本身是自绘的，读屏念的就是框里两行的读数。 */
    private fun ContextGauge.meterSummary(): String =
        components.filterIsInstance<javax.swing.JComponent>().map { it.accessibleContext?.accessibleName.orEmpty() }
            .first { it.startsWith(ImuxBundle.message("session.info.meter.context")) }

    @Test fun `有缓存估算时框里两行都有读数，框下灰字显示`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CLAUDE)
            gauge.display(header(0.09, PromptCacheEstimate(Instant.now().minusSeconds(60), Duration.ofMinutes(5))))
            val summary = gauge.meterSummary()
            assertTrue(summary, summary.contains("9%"))
            assertTrue(summary, summary.contains(ImuxBundle.message("session.info.cache")))
            assertTrue("缓存行的读数", summary.contains("4:00") || summary.contains("3:59"))
            assertTrue(gauge.cacheLine.isVisible)
        }
    }

    @Test fun `估算到期后缓存一行读数是已到期`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CLAUDE)
            gauge.display(header(0.09, PromptCacheEstimate(Instant.now().minusSeconds(600), Duration.ofMinutes(5))))
            assertTrue(gauge.meterSummary().contains(ImuxBundle.message("cache.timer.expired")))
        }
    }

    @Test fun `没有缓存估算时只剩上下文一行，灰字不显示；没有占比时读数写横杠`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CODEX)
            gauge.display(header(null, null))
            assertEquals(ImuxBundle.message("session.info.meter.context") + " —", gauge.meterSummary())
            assertFalse(gauge.cacheLine.isVisible)
        }
    }
}
