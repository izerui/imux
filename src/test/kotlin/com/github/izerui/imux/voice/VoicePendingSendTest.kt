package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePendingSendTest {
    /** 只保留最近一次请求，模拟平台 Alarm 的「重新计时」。 */
    private class FakeScheduler : VoiceDelayScheduler {
        var delayMillis = 0L
        var scheduledCount = 0
        private var pending: (() -> Unit)? = null

        override fun schedule(
            delayMillis: Long,
            action: () -> Unit,
        ): () -> Unit {
            this.delayMillis = delayMillis
            scheduledCount++
            pending = action
            return { if (pending === action) pending = null }
        }

        fun fire() {
            val action = pending
            pending = null
            action?.invoke()
        }

        val hasPending: Boolean get() = pending != null
    }

    private class FakeClock(var now: Long = 0L)

    private class Fixture {
        val scheduler = FakeScheduler()
        val clock = FakeClock()
        val commits = mutableListOf<String>()
        val pending: VoicePendingSend =
            VoicePendingSend(
                delayMillis = { 3000L },
                scheduler = scheduler,
                nowMillis = { clock.now },
                onCommit = { commits.add(it) },
            )
    }

    @Test
    fun `连续两句只在静默窗口结束后整段放进输入框一次`() {
        val f = Fixture()
        f.pending.append("第一句。")
        f.clock.now = 1000
        f.pending.append("补充一句。")

        assertTrue("等待期间不能提前放进输入框", f.commits.isEmpty())
        assertEquals("每来一句都要重新计时", 2, f.scheduler.scheduledCount)

        f.scheduler.fire()
        assertEquals(1, f.commits.size)
        assertEquals("第一句。补充一句。", f.commits.single())
    }

    @Test
    fun `英文句子之间补一个空格`() {
        val f = Fixture()
        f.pending.append("hello")
        f.clock.now = 1000
        f.pending.append("world")
        f.scheduler.fire()
        assertEquals("hello world", f.commits.single())
    }

    @Test
    fun `等待期间可以读出剩余比例供倒数线从满格缩到零`() {
        val f = Fixture()
        f.pending.append("倒计时")
        assertEquals(1f, f.pending.remainingFraction(), 0.001f)

        f.clock.now = 1500
        assertEquals(0.5f, f.pending.remainingFraction(), 0.001f)

        f.clock.now = 3000
        assertEquals(0f, f.pending.remainingFraction(), 0.001f)

        f.clock.now = 4000
        assertEquals("到点后不会变成负数", 0f, f.pending.remainingFraction(), 0.001f)
    }

    @Test
    fun `等待期间再次检测到说话会把倒计时整体往后推`() {
        val f = Fixture()
        f.pending.append("一句话")
        f.clock.now = 2000
        f.pending.postpone()

        assertEquals("倒数线重新回到满格", 1f, f.pending.remainingFraction(), 0.001f)
        f.scheduler.fire()
        assertEquals(listOf("一句话"), f.commits)
    }

    @Test
    fun `没有在等待时推迟倒计时不会凭空开始计时`() {
        val f = Fixture()
        f.pending.postpone()

        assertFalse(f.pending.isWaiting)
        assertEquals(0f, f.pending.remainingFraction(), 0.001f)
        assertEquals(0, f.scheduler.scheduledCount)
    }

    @Test
    fun `flush 立即放进输入框`() {
        val f = Fixture()
        f.pending.append("停止时也要进去")
        f.pending.flush()

        assertEquals("停止时也要进去", f.commits.single())
        assertFalse("提交后不应再留着计时", f.scheduler.hasPending)
        assertFalse(f.pending.isWaiting)
        assertEquals("", f.pending.preview())
    }

    @Test
    fun `drop 取消后一个字也不放进输入框`() {
        val f = Fixture()
        f.pending.append("取消的话")
        f.pending.drop()

        f.scheduler.fire()
        assertTrue(f.commits.isEmpty())
        assertFalse(f.pending.isWaiting)
        assertEquals("", f.pending.preview())
    }

    @Test
    fun `重新说之后只放进新说的那段`() {
        val f = Fixture()
        f.pending.append("说乱了的话。")
        f.pending.drop()
        assertFalse(f.pending.isWaiting)

        f.pending.append("重新说的话。")
        assertEquals("重新说的话。", f.pending.preview())
        f.scheduler.fire()
        assertEquals(listOf("重新说的话。"), f.commits)
    }
}
