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
}
