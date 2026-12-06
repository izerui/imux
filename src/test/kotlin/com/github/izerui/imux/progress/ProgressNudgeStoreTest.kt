package com.github.izerui.imux.progress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressNudgeStoreTest {
    private val store = TurnProgressStore()
    private val now = System.currentTimeMillis()

    private fun tool(at: Long, name: String = "Read") = store.toolCompleted("s", name, false, at)

    @Test fun `迟到的开始信号不丢掉已收到的上报计时`() {
        store.report("s", 20, "已经开始检查")
        val reportedAt = store.snapshot("s").reportedAt!!
        store.start("s", reportedAt - 1_000)
        assertNull(tool(reportedAt + 11_000))
        assertNull(tool(reportedAt + 12_000))
        assertEquals(NudgeReason.STALE, tool(reportedAt + 180_000))
        assertEquals(20, store.snapshot("s").progress!!.percent)
    }

    @Test fun `恢复额度后等待确认与关闭开关仍不消耗提醒`() {
        store.start("s", now - 600_000)
        tool(now - 599_000)
        assertEquals(NudgeReason.START, tool(now - 598_000))
        repeat(5) { tool(now - 597_000 + it) }
        assertEquals(NudgeReason.STALE, tool(now - 400_000))
        store.report("s", 40, "完成第一段")
        val at = store.snapshot("s").reportedAt!!
        store.setWaiting("s", true, at + 1)
        assertNull(tool(at + 180_000))
        store.setWaiting("s", false, at + 180_001)
        assertNull(store.toolCompleted("s", "Read", false, at + 180_002, allowNudge = false))
        assertNull(store.toolCompleted("s", "Read", true, at + 180_003))
        assertEquals(NudgeReason.STALE, tool(at + 180_004))
        repeat(5) { tool(at + 180_005 + it) }
        assertEquals(NudgeReason.STALE, tool(at + 280_000))
    }

    @Test fun `一个会话用尽额度不影响另一个会话`() {
        store.start("s", now)
        tool(now + 1_000)
        assertEquals(NudgeReason.START, tool(now + 2_000))
        repeat(5) { tool(now + 3_000 + it) }
        assertEquals(NudgeReason.STALE, tool(now + 180_000))
        assertNull(tool(now + 600_000))
        store.start("other", now + 600_000)
        assertNull(store.toolCompleted("other", "Read", false, now + 601_000))
        assertEquals(NudgeReason.START, store.toolCompleted("other", "Read", false, now + 602_000))
        assertNull(tool(now + 603_000))
    }

    @Test fun `开工后的第二次工具完成由store返回开工提醒`() {
        store.start("s", now)
        assertNull(tool(now + 1_000))
        assertEquals(NudgeReason.START, tool(now + 2_000))
    }

    @Test fun `上报后store不再返回开工提醒`() {
        store.start("s", now - 10_000)
        store.report("s", 10, "读代码")
        assertNull(tool(now + 1_000))
        assertNull(tool(now + 2_000))
    }

    @Test fun `一轮结束再开新一轮时上一轮的提醒次数不带入`() {
        store.start("s", now)
        tool(now + 1_000)
        assertEquals(NudgeReason.START, tool(now + 2_000))
        store.observe("s", active = false, waiting = false, endReason = ProgressEndReason.NORMAL, sampledAt = now + 3_000)
        store.start("s", now + 4_000)
        assertNull(tool(now + 5_000))
        assertEquals(NudgeReason.START, tool(now + 6_000))
    }

    @Test fun `forget后同一会话从头计数`() {
        store.start("s", now)
        tool(now + 1_000)
        assertEquals(NudgeReason.START, tool(now + 2_000))
        store.forget("s")
        store.start("s", now + 4_000)
        assertNull(tool(now + 5_000))
        assertEquals(NudgeReason.START, tool(now + 6_000))
    }

    @Test fun `等待用户确认期间工具完成不提醒且不占额度`() {
        store.start("s", now)
        store.setWaiting("s", true, now + 500)
        assertNull(tool(now + 1_000))
        assertNull(tool(now + 2_000))
        store.setWaiting("s", false, now + 2_500)
        assertEquals(NudgeReason.START, tool(now + 3_000))
    }

    @Test fun `开关关闭期间不消耗提醒额度`() {
        store.start("s", now)
        assertNull(store.toolCompleted("s", "Read", false, now + 1_000, allowNudge = false))
        assertNull(store.toolCompleted("s", "Read", false, now + 2_000, allowNudge = false))
        assertEquals(NudgeReason.START, tool(now + 3_000))
    }

    @Test fun `刚上报过十秒内不提醒且之后照常提醒`() {
        store.start("s", now - 60_000)
        store.report("s", 30, "读代码")
        val reportedAt = store.snapshot("s").reportedAt!!
        store.backgroundReturned("s")
        assertNull(tool(reportedAt + 2_000))
        assertEquals(NudgeReason.BACKGROUND, tool(reportedAt + 11_000))
    }

    @Test fun `正在上报时同批先完成的工具拿不到提醒`() {
        store.start("s", now)
        tool(now + 1_000)
        store.reportStarting("s", now + 1_500)
        assertNull(tool(now + 2_000))
    }
}
