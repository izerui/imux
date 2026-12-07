package com.github.izerui.imux.progress

import com.github.izerui.imux.session.ClaudeRuntimeSession
import com.github.izerui.imux.turn.RunningSessions
import org.junit.Assert.*
import org.junit.Test

class ProgressIdleFallbackTest {
    private var now = 1_000L

    private fun observeClaude(record: ProgressRecord, status: String, sampledAt: Long = now) {
        val runtime = mapOf("s" to ClaudeRuntimeSession("s", 1, "interactive", status, "/project"))
        record.observe(
            active = "s" in RunningSessions.workingOf(runtime, emptySet()) || runtime.getValue("s").isWaiting,
            waiting = runtime.getValue("s").isWaiting,
            sampledAt = sampledAt,
            sessionRunning = "s" in RunningSessions.of(runtime, emptySet()),
        )
    }

    @Test
    fun `Claude开始检查被取消后由标签空闲状态收起进度`() {
        val record = ProgressRecord { now }
        record.start()
        now += 1_000
        observeClaude(record, "idle")
        assertFalse(record.snapshot().active)
    }

    @Test
    fun `漏掉停止通知且未采到忙碌时仍由空闲状态收起最后上报`() {
        val record = ProgressRecord { now }
        record.report(100, "完成")
        now += 1_000
        observeClaude(record, "idle")
        assertFalse(record.snapshot().active)
        assertEquals(TurnProgress(100, "完成"), record.snapshot().progress)
    }

    @Test
    fun `旧空闲采样不能收起读取期间的新上报`() {
        val record = ProgressRecord { now }
        val sampledAt = now
        now += 100
        record.report(30, "新一轮")
        observeClaude(record, "idle", sampledAt)
        assertTrue(record.snapshot().active)
        assertEquals(30, record.snapshot().progress?.percent)
    }

    @Test
    fun `旧空闲采样不能收起读取期间的新开始`() {
        val record = ProgressRecord { now }
        val sampledAt = now
        now += 100
        record.start()
        observeClaude(record, "idle", sampledAt)
        assertTrue(record.snapshot().active)
    }

    @Test
    fun `Claude等待确认时图标不转但进度仍保留`() {
        val record = ProgressRecord { now }
        record.report(40, "等待确认")
        now += 1_000
        observeClaude(record, "waiting")
        assertTrue(record.snapshot().active)
        assertTrue(record.snapshot().waiting)
        assertEquals(40, record.snapshot().progress?.percent)
    }

    @Test
    fun `外部等待信号不会被空闲兜底收起且作答后可收起`() {
        val record = ProgressRecord { now }
        record.report(40, "等待")
        record.setWaiting(true)
        now += 1_000
        record.observe(false, waiting = null, sessionRunning = false)
        assertTrue(record.snapshot().active)
        assertTrue(record.snapshot().waiting)
        record.setWaiting(false)
        now += 1_000
        record.observe(false, waiting = null, sessionRunning = false)
        assertFalse(record.snapshot().active)
    }

    @Test
    fun `后台命令仍在运行时不触发空闲兜底`() {
        val record = ProgressRecord { now }
        record.report(100, "完成")
        now += 1_000
        observeClaude(record, "shell")
        assertTrue(record.snapshot().active)
        now += 1_000
        observeClaude(record, "idle")
        assertFalse(record.snapshot().active)
    }

    @Test
    fun `停止钩子后只剩后台命令在跑时保留上报直到空闲`() {
        val record = ProgressRecord { now }
        record.start()
        now += 100
        record.report(40, "补下载还在跑")
        record.requestFinish()
        repeat(3) {
            now += 3_000
            observeClaude(record, "shell")
            assertTrue("后台命令还在跑、标签图标还在转，第${it + 1}拍进度条不能收起", record.snapshot().active)
            assertEquals("第${it + 1}拍不能丢掉上次上报", TurnProgress(40, "补下载还在跑"), record.snapshot().progress)
        }
        now += 3_000
        observeClaude(record, "idle")
        assertFalse("后台命令结束、回到空闲后收起", record.snapshot().active)
    }

    @Test
    fun `前台轮次结束信号到达时若后台命令仍在跑不收起进度`() {
        val record = ProgressRecord { now }
        record.start()
        now += 100
        record.report(55, "等后台命令")
        now += 3_000
        record.observe(
            active = false,
            waiting = false,
            endReason = ProgressEndReason.NORMAL,
            transitions = listOf(
                com.github.izerui.imux.turn.TurnTransition(
                    com.github.izerui.imux.turn.TurnState.WORKING,
                    com.github.izerui.imux.turn.TurnState.IDLE,
                    com.github.izerui.imux.turn.TurnEvent.COMPLETED,
                    now,
                ),
            ),
            sampledAt = now,
            sessionRunning = true,
        )
        assertTrue(record.snapshot().active)
        assertEquals(TurnProgress(55, "等后台命令"), record.snapshot().progress)
    }

    @Test
    fun `没有进行中的轮次时后台命令不凭空打开进度条`() {
        val record = ProgressRecord { now }
        record.report(100, "上一轮完成")
        now += 1_000
        observeClaude(record, "idle")
        assertFalse(record.snapshot().active)
        now += 1_000
        observeClaude(record, "shell")
        assertFalse(record.snapshot().active)
    }
}
