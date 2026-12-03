package com.github.izerui.imux.progress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressNudgeStoreTest {
    private val store = TurnProgressStore()
    private val now = System.currentTimeMillis()

    private fun tool(at: Long, name: String = "Read") = store.toolCompleted("s", name, false, name, at)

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

    @Test fun `距上次上报超过四十五秒的工具动作写入快照`() {
        store.start("s", now - 1_000)
        store.report("s", 30, "读代码")
        val reportedAt = store.snapshot("s").reportedAt!!
        store.toolCompleted("s", "Read", false, "Read", reportedAt + 46_000)
        assertEquals("Read", store.state("s").value.recentAction)
    }

    @Test fun `四十五秒内的工具动作不写入快照`() {
        store.start("s", now - 1_000)
        store.report("s", 30, "读代码")
        val reportedAt = store.snapshot("s").reportedAt!!
        store.toolCompleted("s", "Read", false, "Read", reportedAt + 10_000)
        assertNull(store.snapshot("s").recentAction)
    }

    @Test fun `再次上报清掉刚才的动作`() {
        store.start("s", now - 100_000)
        store.toolCompleted("s", "Bash", false, "运行测试", now)
        assertEquals("运行测试", store.snapshot("s").recentAction)
        store.report("s", 50, "测试通过")
        assertNull(store.snapshot("s").recentAction)
    }

    @Test fun `动作标签优先用说明并且限长八十`() {
        assertEquals("运行测试", progressActionLabel("Bash", " 运行测试 "))
        assertEquals("lint_files", progressActionLabel("mcp__idea__lint_files", null))
        assertEquals("Read", progressActionLabel("Read", "  "))
        assertEquals(80, progressActionLabel("Bash", "说".repeat(201)).length)
    }

    @Test fun `只由会话记录判定开工的一轮在未上报时也显示刚才的动作`() {
        val transition = com.github.izerui.imux.turn.TurnTransition(
            com.github.izerui.imux.turn.TurnState.IDLE, com.github.izerui.imux.turn.TurnState.WORKING,
            com.github.izerui.imux.turn.TurnEvent.NONE, now,
        )
        store.observe("s", active = true, waiting = false, transitions = listOf(transition), sampledAt = now)
        store.toolCompleted("s", "shell", false, "shell", now + 46_000)
        assertEquals("shell", store.snapshot("s").recentAction)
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
        assertNull(store.toolCompleted("s", "Read", false, "Read", now + 1_000, allowNudge = false))
        assertNull(store.toolCompleted("s", "Read", false, "Read", now + 2_000, allowNudge = false))
        assertEquals(NudgeReason.START, tool(now + 3_000))
    }
}
