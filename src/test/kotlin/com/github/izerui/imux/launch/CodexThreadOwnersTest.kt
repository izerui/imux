package com.github.izerui.imux.launch

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class CodexThreadOwnersTest {
    @Test fun `恢复失败保留主会话和活动轮次，最后一个请求撤销后解除预占`() {
        val owners = CodexThreadOwners()
        val a = owners.Tab()
        val b = owners.Tab()
        assertTrue(a.begin("start", null))
        assertTrue(a.finish("start", "main"))
        assertTrue(a.updateTurn("main", "active", true))
        assertTrue(a.begin("one", "target"))
        assertTrue(a.begin("two", "target"))
        assertTrue(a.finish("one", null))
        assertFalse(b.begin("blocked", "target"))
        assertTrue(a.finish("two", null))
        assertTrue(b.begin("ok", "target"))
        assertFalse(b.begin("conflict", "main"))
        assertEquals(CodexThreadOwners.Session("main", "active"), a.current)
    }

    @Test fun `切换后旧轮次通知不覆盖新任务，关闭后迟到的恢复结果不能重新占用`() {
        val owners = CodexThreadOwners()
        val a = owners.Tab()
        val b = owners.Tab()
        a.begin("start", null)
        a.finish("start", "old")
        a.updateTurn("old", "first", true)
        a.begin("next", "new")
        assertTrue(a.finish("next", "new"))
        assertTrue(b.begin("reuse", "old"))
        assertNull(a.current?.turn)
        a.updateTurn("new", "second", true)
        assertFalse(a.updateTurn("old", "late", true))
        a.updateTurn("new", "first", false)
        assertEquals("second", a.current?.turn)
        assertTrue(a.begin("pending", "third"))
        assertTrue(a.close())
        assertFalse(a.finish("pending", "third"))
        assertTrue(b.begin("open", "new"))
        assertTrue(b.begin("released", "third"))
    }

    @Test fun `目标关闭才唤醒，通知到达后再查一次确认卸载`() = runBlocking {
        val unload = CodexUnload()
        var checks = 0
        val ready = async(start = CoroutineStart.UNDISPATCHED) {
            unload.await("old") { ++checks == 1 }
        }
        unload.onClosed("other")
        assertFalse(ready.isCompleted)
        unload.onClosed("old")
        assertTrue(withTimeout(1000) { ready.await() })
        assertEquals(2, checks)
    }

    @Test fun `首次查询期间收到通知仍核实服务状态，仍在加载不放行`() = runBlocking {
        val unload = CodexUnload()
        var checks = 0
        val ready = withTimeout(1000) {
            unload.await("old") {
                if (++checks == 1) unload.onClosed("old")
                true
            }
        }
        assertFalse(ready)
        assertEquals(2, checks)
    }

    @Test fun `漏通知时只复查一次，服务查询失败时拒绝恢复`() = runBlocking {
        val unload = CodexUnload(waitMillis = 10)
        var checks = 0
        assertTrue(unload.await("old") { ++checks == 1 })
        assertEquals(2, checks)
        assertFalse(unload.await("unknown") { null })
        assertFalse(unload.await("busy") { true })
    }
}
