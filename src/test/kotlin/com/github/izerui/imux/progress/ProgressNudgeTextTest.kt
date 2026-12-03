package com.github.izerui.imux.progress

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressNudgeTextTest {
    @Test fun `提醒文字中英文各是固定一句`() {
        assertEquals("[imux] 上报一下当前工作进度（report_progress）。", progressNudgeText(chinese = true))
        assertEquals("[imux] Report your current work progress (report_progress).", progressNudgeText(chinese = false))
    }
}
