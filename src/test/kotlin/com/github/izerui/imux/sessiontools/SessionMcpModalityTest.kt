package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话工具在 EDT 上执行时必须带 `ModalityState.any()`：服务协程里没有模态上下文，裸的 `Dispatchers.EDT`
 * 只在没有模态窗口时才执行。设置页、提交对话框开着时，AI 上报进度、用户说「别念了」、开关结对都会卡到
 * 对话框关闭——工具调用一直挂着，超过 180 秒报超时，对话框一关又照样生效。
 */
class SessionMcpModalityTest {
    private val service = SourceCode("src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt").normalized

    private fun body(method: String): String {
        val start = service.indexOf("override suspend fun $method(")
        assertTrue("找不到 $method，下面的断言会恒真", start >= 0)
        val next = service.indexOf("override suspend fun ", start + 1).let { if (it < 0) service.length else it }
        return service.substring(start, next)
    }

    private fun assertAnyModality(method: String) {
        assertTrue(
            "$method 切到 EDT 时没带 ModalityState.any()，模态窗口开着会被卡住",
            body(method).contains("withContext(Dispatchers.EDT + ModalityState.any().asContextElement())"),
        )
    }

    @Test fun `轮次开始与结束的信号在模态窗口开着时也立即落地`() = assertAnyModality("lifecycle")
    @Test fun `工具完成计数在模态窗口开着时也立即执行`() = assertAnyModality("toolCompleted")
    @Test fun `开始上报在模态窗口开着时也立即执行`() = assertAnyModality("reportStarting")
    @Test fun `后台任务返回在模态窗口开着时也立即执行`() = assertAnyModality("backgroundReturned")
    @Test fun `进度上报在模态窗口开着时也立即执行`() = assertAnyModality("progress")
    @Test fun `朗读开关在模态窗口开着时也立即执行`() = assertAnyModality("speech")
    @Test fun `持续听写开关在模态窗口开着时也立即执行`() = assertAnyModality("continuousDictation")
    @Test fun `查结对状态在模态窗口开着时也立即执行`() = assertAnyModality("status")
    @Test fun `开启结对在模态窗口开着时也立即执行`() = assertAnyModality("enable")
    @Test fun `关闭结对在模态窗口开着时也立即执行`() = assertAnyModality("disable")
    @Test fun `审查一次在模态窗口开着时也立即执行`() = assertAnyModality("reviewOnce")

    @Test
    fun `服务里不再有不带模态的 EDT 切换`() {
        assertEquals(0, Regex("""withContext\(Dispatchers\.EDT\)""").findAll(service).count())
    }
}
