package com.github.izerui.imux.progress

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnProgressStoreStateTest {
    @Test
    fun `先订阅后上报时每次上报都写到同一个状态流上`() {
        val store = TurnProgressStore()
        val state = store.state("s")
        assertFalse(state.value.active)

        store.report("s", 20, "核对按钮与提示条")
        assertEquals(20, state.value.progress?.percent)
        // 原缺陷：20% 之后的上报插件照收，界面却停在 20%
        store.report("s", 100, "审查完成")
        assertEquals(100, state.value.progress?.percent)
        assertEquals("审查完成", state.value.progress?.message)
    }

    @Test
    fun `先上报后订阅时拿到的就是最新进度`() {
        val store = TurnProgressStore()
        store.report("s", 40, "排查")
        store.report("s", 60, "确认界面")
        assertEquals(60, runBlocking { store.state("s").first() }.progress?.percent)
    }

    @Test
    fun `结束信号把订阅中的进度改为未运行`() {
        val store = TurnProgressStore()
        val state = store.state("s")
        store.report("s", 20, "进行中")
        store.observe("s", active = true, waiting = false)
        store.observe("s", active = false, waiting = false, sampledAt = System.currentTimeMillis() + 1)
        assertFalse(state.value.active)
    }

    @Test
    fun `等待状态变化写到状态流上`() {
        val store = TurnProgressStore()
        val state = store.state("s")
        store.report("s", 30, "等确认")
        store.setWaiting("s", true, at = System.currentTimeMillis() + 1)
        assertTrue(state.value.waiting)
    }

    @Test
    fun `关闭会话时订阅中的流置空且再订阅换成新流`() {
        val store = TurnProgressStore()
        val old = store.state("s")
        store.report("s", 50, "进行中")

        store.forget("s")
        assertFalse(old.value.active)
        assertNull(old.value.progress)

        val fresh = store.state("s")
        assertNotSame(old, fresh)
        store.report("s", 10, "新一轮")
        assertEquals(10, fresh.value.progress?.percent)
        // 旧流不再收到已关闭会话之后的变化
        assertNull(old.value.progress)
    }

    @Test
    fun `各会话的状态流互不影响`() {
        val store = TurnProgressStore()
        val a = store.state("a")
        val b = store.state("b")
        store.report("a", 70, "a 的进度")
        assertEquals(70, a.value.progress?.percent)
        assertFalse(b.value.active)
    }

    /**
     * Claude 新会话发出第一句话后，会话编号从 `pending-…` 换成真实编号，而这一步发生在这一轮进行中。
     * 此前换编号时直接丢掉旧编号的进度，进度条和本轮的提醒计数突然清空，要等 AI 下一次上报才回来。
     */
    @Test
    fun `会话换编号时本轮进度跟着搬到新编号，旧编号的订阅收起`() {
        val store = TurnProgressStore()
        val old = store.state("pending-1")
        store.start("pending-1")
        store.report("pending-1", 40, "排查")

        store.migrate("pending-1", "real-1")

        assertEquals(40, store.snapshot("real-1").progress?.percent)
        assertTrue("新编号上仍在执行中", store.snapshot("real-1").active)
        assertEquals(40, store.state("real-1").value.progress?.percent)
        assertNull("旧编号不再有进度", store.snapshot("pending-1").progress)
        assertFalse("旧编号的订阅收起", old.value.active)
    }

    @Test
    fun `新编号已有进度时不被旧编号覆盖`() {
        val store = TurnProgressStore()
        store.report("pending-1", 40, "旧")
        store.report("real-1", 70, "新")
        store.migrate("pending-1", "real-1")
        assertEquals(70, store.snapshot("real-1").progress?.percent)
        assertNull(store.snapshot("pending-1").progress)
    }
}
