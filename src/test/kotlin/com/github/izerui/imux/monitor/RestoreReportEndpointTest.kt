package com.github.izerui.imux.monitor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** IDE 重启后恢复标签时，只有带状态上报通道的智能体（Pi）要先把上报端点准备好，否则它的状态上报接不回来。 */
class RestoreReportEndpointTest {
    @Test
    fun `保存的标签里有 Pi 才恢复上报端点`() {
        assertTrue(restoreNeedsReportEndpoint(listOf("claude", "pi"), isWindows = false))
        assertFalse(restoreNeedsReportEndpoint(listOf("claude", "codex"), isWindows = false))
        assertFalse(restoreNeedsReportEndpoint(emptyList(), isWindows = false))
    }
}
