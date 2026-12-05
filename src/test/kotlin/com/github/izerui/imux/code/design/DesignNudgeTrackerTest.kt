package com.github.izerui.imux.code.design

import com.github.izerui.imux.code.CodeQuery
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后台识别跑在 runBlocking 的单线程事件循环上：测试不挂起时识别不会运行，[settle] 等全部识别跑完，
 * 于是「当次」与「识别完成后」可以确定地区分开。（项目没有引入 kotlinx-coroutines-test，用这个代替 StandardTestDispatcher。）
 */
class DesignNudgeTrackerTest {
    private val hit = DesignHit("contract:app.Handler", "Handler", 3, "src/app/OrderHandler.kt")

    private class Fixture(scope: CoroutineScope) {
        var enabled = true
        var hits: suspend (String) -> List<DesignHit> = { emptyList() }
        var keys: List<String> = emptyList()
        val files = mutableListOf<String>()
        val briefs = mutableListOf<CodeQuery>()
        val backgroundScope = CoroutineScope(scope.coroutineContext.minusKey(Job) + Job())
        val tracker = DesignNudgeTracker(
            backgroundScope,
            enabled = { enabled },
            chinese = { true },
            resolveFile = { files += it; hits(it) },
            resolveBrief = { briefs += it; keys },
        )

        suspend fun settle() {
            yield()
            backgroundScope.coroutineContext[Job]!!.children.toList().joinAll()
        }
    }

    private fun edit(path: String) = JsonObject().apply { addProperty("file_path", path) }
    private fun brief(file: String, line: Int) = JsonObject().apply { addProperty("file", file); addProperty("line", line) }

    @Test fun `改完文件当次不提醒而在识别完成后的下一次工具完成时提醒`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) } }
        assertNull("当次不等识别", f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/OrderHandler.kt"), false))
        f.settle()
        assertEquals(listOf("/p/OrderHandler.kt"), f.files)
        val text = f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false)
        assertNotNull(text)
        assertTrue(text!!.contains("Handler"))
        assertNull("只提醒一次", f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `编辑后识别无结果时不提醒`() = runBlocking {
        val f = Fixture(this)
        f.tracker.toolCompleted(MAIN_AGENT, "Write", edit("/p/README.md"), false)
        f.settle()
        assertEquals("走了识别", listOf("/p/README.md"), f.files)
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `识别失败时不挂起提醒也不抛出`() = runBlocking {
        val f = Fixture(this).apply { hits = { error("boom") } }
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false))
        f.settle()
        assertEquals(listOf("/p/A.kt"), f.files)
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `开关关闭后挂起的提醒不送出`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) } }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        f.settle()
        f.enabled = false
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `未挂代码工具的会话不提醒`() = runBlocking {
        val f = Fixture(this).apply { enabled = false; hits = { listOf(hit) } }
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false))
        f.settle()
        assertTrue("没走识别", f.files.isEmpty())
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `领交底后同设计的文件不再提醒`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) }; keys = listOf("contract:app.Handler") }
        f.tracker.toolCompleted(MAIN_AGENT, "mcp__imux_code__design_brief", brief("src/app/Handler.kt", 5), false)
        f.settle()
        assertEquals(listOf(CodeQuery("src/app/Handler.kt", 5)), f.briefs)
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/OrderHandler.kt"), false)
        f.settle()
        assertEquals("走了识别", listOf("/p/OrderHandler.kt"), f.files)
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `轮次结束后才完成的识别不挂起提醒`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        // 识别不响应取消（如正在读锁里），只能靠作废结果挡住。
        val f = Fixture(this).apply { hits = { withContext(NonCancellable) { gate.await() }; listOf(hit) } }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        yield()
        assertEquals("识别已开始", listOf("/p/A.kt"), f.files)
        f.tracker.turnEnded()
        gate.complete(Unit)
        f.settle()
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `代理结束后才完成的识别不挂起提醒`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(this).apply { hits = { withContext(NonCancellable) { gate.await() }; listOf(hit) } }
        f.tracker.toolCompleted("child", "Edit", edit("/p/A.kt"), false)
        yield()
        assertEquals("识别已开始", listOf("/p/A.kt"), f.files)
        f.tracker.agentEnded("child")
        gate.complete(Unit)
        f.settle()
        assertNull(f.tracker.toolCompleted("child", "Read", null, false))
    }

    @Test fun `出错的编辑不识别也不送出挂起的提醒`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) } }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        f.settle()
        assertNull("出错时不插话", f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/B.kt"), true))
        f.settle()
        assertEquals("出错的编辑不识别", listOf("/p/A.kt"), f.files)
        assertNotNull("挂起的提醒留到下一次", f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `刚领完交底的那次回复不送出挂起的提醒而留到下一次`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) }; keys = listOf("contract:other.Design") }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/OrderHandler.kt"), false)
        f.settle()
        assertNull("领单那次不催", f.tracker.toolCompleted(MAIN_AGENT, "mcp__imux_code__design_brief", brief("src/other/X.kt", 3), false))
        f.settle()
        assertEquals("领单照常识别", listOf(CodeQuery("src/other/X.kt", 3)), f.briefs)
        val text = f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false)
        assertNotNull("没领的那套留到下一次", text)
        assertTrue(text!!.contains("Handler"))
    }

    @Test fun `领的正是挂起的那套设计时之后也不再提醒`() = runBlocking {
        val f = Fixture(this).apply { hits = { listOf(hit) }; keys = listOf(hit.key) }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/OrderHandler.kt"), false)
        f.settle()
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "mcp__imux_code__design_brief", brief("src/app/Handler.kt", 5), false))
        f.settle()
        assertEquals("领单走了识别", listOf(CodeQuery("src/app/Handler.kt", 5)), f.briefs)
        assertNull(f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `一个文件属于两套设计时合成一条只提醒一次`() = runBlocking {
        val base = DesignHit("contract:app.AbstractHandler", "AbstractHandler", 2, hit.file)
        val f = Fixture(this).apply { hits = { listOf(hit, base) } }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/OrderHandler.kt"), false)
        f.settle()
        val text = f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false)
        assertNotNull(text)
        assertTrue("第一套", text!!.contains("「Handler」"))
        assertTrue("第二套", text.contains("「AbstractHandler」"))
        assertNull("两套都已提醒，不再分次送出", f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
    }

    @Test fun `同一代理同一文件识别未完成时不再起新的识别`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val f = Fixture(this).apply { hits = { gate.await(); listOf(hit) } }
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        yield()
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        yield()
        assertEquals("同一文件只识别一次", listOf("/p/A.kt"), f.files)
        f.tracker.toolCompleted("child", "Edit", edit("/p/A.kt"), false)
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/B.kt"), false)
        yield()
        assertEquals("别的代理、别的文件照常识别", listOf("/p/A.kt", "/p/A.kt", "/p/B.kt"), f.files)
        gate.complete(Unit)
        f.settle()
        assertNotNull("合并后的识别结果照常挂起", f.tracker.toolCompleted(MAIN_AGENT, "Read", null, false))
        f.tracker.toolCompleted(MAIN_AGENT, "Edit", edit("/p/A.kt"), false)
        f.settle()
        assertEquals("识别完成后再改同一文件重新识别", listOf("/p/A.kt", "/p/A.kt", "/p/B.kt", "/p/A.kt"), f.files)
    }
}
