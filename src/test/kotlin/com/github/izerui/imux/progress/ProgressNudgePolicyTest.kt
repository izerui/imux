package com.github.izerui.imux.progress

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressNudgePolicyTest {
    private val policy = ProgressNudgePolicy()
    private val sec = 1_000L

    /** 连续完成 [count] 次普通工具，第 i 次在 start + i*step；返回非 null 的结果。 */
    private fun run(count: Int, start: Long, step: Long, tool: String = "Read"): List<Pair<Int, NudgeReason>> =
        (1..count).mapNotNull { i -> policy.toolCompleted(tool, false, start + i * step)?.let { i to it } }

    @Test fun `开工第二次工具完成时提醒一次之后不再以开工提醒`() {
        policy.turnStarted(0)
        assertNull(policy.toolCompleted("Read", false, 1 * sec))
        assertEquals(NudgeReason.START, policy.toolCompleted("Read", false, 2 * sec))
        val later = run(20, 2 * sec, 30 * sec)
        assertEquals(emptyList<NudgeReason>(), later.map { it.second }.filter { it == NudgeReason.START })
    }

    @Test fun `本轮已上报过就不做开工提醒`() {
        policy.turnStarted(0)
        policy.reported(500)
        assertNull(policy.toolCompleted("Read", false, 1 * sec))
        assertNull(policy.toolCompleted("Read", false, 2 * sec))
    }

    @Test fun `满三分钟后下一次成功工具完成就提醒`() {
        policy.turnStarted(0)
        policy.reported(0)
        assertNull(policy.toolCompleted("Read", false, 179_999))
        assertEquals(NudgeReason.STALE, policy.toolCompleted("Read", false, 180_000))
    }

    @Test fun `长命令结束后不必凑够十五次工具调用`() {
        policy.turnStarted(0)
        policy.reported(0)
        assertEquals(NudgeReason.STALE, policy.toolCompleted("Bash", false, 600 * sec))
    }

    @Test fun `成功上报后恢复额度让长任务后半段继续收到提醒`() {
        policy.turnStarted(0)
        var at = 0L
        repeat(6) {
            policy.reported(at)
            assertEquals("第 ${it + 1} 段仍能提醒",
                listOf(15 to NudgeReason.STALE), run(15, at, 12 * sec))
            at += 180 * sec
            assertEquals(listOf(6 to NudgeReason.STALE), run(6, at, 20 * sec))
            at += 120 * sec
            assertEquals(emptyList<Pair<Int, NudgeReason>>(), run(20, at, 20 * sec))
            at += 400 * sec
        }
    }

    @Test fun `尚未收到开始信号时先上报也保留上报计时`() {
        policy.reported(0)
        assertNull(policy.toolCompleted("Read", false, 1 * sec))
        assertNull(policy.toolCompleted("Read", false, 2 * sec))
        assertEquals(NudgeReason.STALE, policy.toolCompleted("Read", false, 180 * sec))
    }

    @Test fun `连续未响应久未上报提醒最多两次`() {
        policy.turnStarted(0)
        policy.reported(0)
        val nudges = run(200, 0, 20 * sec)
        assertEquals(listOf(NudgeReason.STALE, NudgeReason.STALE), nudges.map { it.second })
    }

    @Test fun `连续未上报总共最多两次且后台返回不绕过上限`() {
        policy.turnStarted(0)
        val got = mutableListOf<NudgeReason>()
        var t = 0L
        fun tool() { t += 20 * sec; policy.toolCompleted("Read", false, t)?.let(got::add) }
        repeat(2) { tool() }                      // START
        repeat(6) { tool() }
        policy.backgroundReturned()
        tool()                                    // BACKGROUND
        repeat(300) { tool() }
        assertEquals(listOf(NudgeReason.START, NudgeReason.BACKGROUND), got)
        policy.backgroundReturned()
        tool()
        assertEquals(listOf(NudgeReason.START, NudgeReason.BACKGROUND), got)
    }

    @Test fun `两次提醒之间至少隔六次且九十秒`() {
        policy.turnStarted(0)
        repeat(1) { policy.toolCompleted("Read", false, 1 * sec) }
        assertEquals(NudgeReason.START, policy.toolCompleted("Read", false, 2 * sec))
        // 提醒后后台返回，第 5 次时已过 100 秒仍不足 6 次
        policy.backgroundReturned()
        (1..5).forEach { assertNull(policy.toolCompleted("Read", false, 2 * sec + it * 20 * sec)) }
        // 另一路：够 6 次但只过 60 秒
        val other = ProgressNudgePolicy().apply { turnStarted(0) }
        other.toolCompleted("Read", false, 1 * sec)
        assertEquals(NudgeReason.START, other.toolCompleted("Read", false, 2 * sec))
        other.backgroundReturned()
        (1..6).forEach { assertNull(other.toolCompleted("Read", false, 2 * sec + it * 10 * sec)) }
    }

    @Test fun `后台返回后再完成一次工具调用时提醒`() {
        policy.turnStarted(0)
        policy.reported(0)
        policy.backgroundReturned()
        assertEquals(NudgeReason.BACKGROUND, policy.toolCompleted("Read", false, 5 * sec))
    }

    @Test fun `上报清除待提醒的后台返回`() {
        policy.turnStarted(0)
        policy.reported(0)
        policy.backgroundReturned()
        policy.reported(1 * sec)
        assertNull(policy.toolCompleted("Read", false, 5 * sec))
    }

    @Test fun `出错的工具调用只计数不提醒`() {
        policy.turnStarted(0)
        assertNull(policy.toolCompleted("Bash", false, 1 * sec))
        assertNull(policy.toolCompleted("Bash", true, 2 * sec))
        assertEquals(NudgeReason.START, policy.toolCompleted("Bash", false, 3 * sec))
    }

    @Test fun `向用户提问和退出计划模式之后不提醒`() {
        policy.turnStarted(0)
        policy.toolCompleted("Read", false, 1 * sec)
        assertNull(policy.toolCompleted("AskUserQuestion", false, 2 * sec))
        val other = ProgressNudgePolicy().apply { turnStarted(0) }
        other.toolCompleted("Read", false, 1 * sec)
        assertNull(other.toolCompleted("ExitPlanMode", false, 2 * sec))
    }

    @Test fun `上报进度工具本身不计数`() {
        policy.turnStarted(0)
        assertNull(policy.toolCompleted("mcp__imux_session__report_progress", false, 1 * sec))
        assertNull(policy.toolCompleted("Read", false, 2 * sec))
    }

    @Test fun `没有开始信号时从第一次工具完成算起`() {
        assertNull(policy.toolCompleted("Read", false, 1 * sec))
        assertEquals(NudgeReason.START, policy.toolCompleted("Read", false, 2 * sec))
    }

    @Test fun `本轮结束后开工提醒额度清零`() {
        policy.turnStarted(0)
        policy.toolCompleted("Read", false, 1 * sec)
        assertEquals(NudgeReason.START, policy.toolCompleted("Read", false, 2 * sec))
        policy.turnEnded()
        // 不发开始信号，靠第一次工具完成自启动，确认清零来自 turnEnded 而不是 turnStarted
        assertNull(policy.toolCompleted("Read", false, 11 * sec))
        assertEquals(NudgeReason.START, policy.toolCompleted("Read", false, 12 * sec))
    }

    @Test fun `本轮结束后待提醒的后台返回不带入下一轮`() {
        policy.turnStarted(0)
        policy.reported(0)
        policy.backgroundReturned()
        policy.turnEnded()
        policy.turnStarted(10 * sec)
        policy.reported(10 * sec)
        assertNull(policy.toolCompleted("Read", false, 11 * sec))
    }

    @Test fun `子任务工具自身的完成不算处理过结果`() {
        policy.turnStarted(0)
        policy.reported(0)
        policy.backgroundReturned()
        assertNull(policy.toolCompleted("Agent", false, 5 * sec))
        assertEquals(NudgeReason.BACKGROUND, policy.toolCompleted("Read", false, 6 * sec))
        val task = ProgressNudgePolicy().apply { turnStarted(0); reported(0); backgroundReturned() }
        assertNull(task.toolCompleted("Task", false, 5 * sec))
    }
}
