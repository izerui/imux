package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.progress.ProgressRecord
import org.jetbrains.plugins.terminal.view.TerminalSendTextBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** 结对意见、手机消息、听写、先聊再做共用的提交写法；调用顺序就是终端里实际发生的事。 */
class TerminalSubmitTest {
    private fun builder(
        calls: MutableList<String>,
        accept: Boolean,
    ): TerminalSendTextBuilder {
        lateinit var proxy: TerminalSendTextBuilder
        proxy =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSendTextBuilder::class.java)) { _, method, args ->
                calls += method.name + (args?.joinToString(prefix = "(", postfix = ")") ?: "")
                when (method.name) {
                    "trySend" -> accept
                    "send" -> null
                    else -> proxy
                }
            } as TerminalSendTextBuilder
        return proxy
    }

    @Test
    fun `等待确认时不发送正文或回车`() {
        val result = submitIfReady(AgentType.CLAUDE, { true }, { error("无需读取菜单") }, { error("误按了回车") })
        assertEquals(PromptSubmission.WAITING, result)
    }

    @Test
    fun `Codex 进度尚未开始时按当前审批和提问画面拦截，退出后历史提示不再阻塞`() {
        val approval = "› 1. Yes, proceed (y)\n  2. No, stop\nPress enter to confirm or esc to cancel"
        val calls = mutableListOf<String>()
        fun attempt(screen: String) = submitIfReady(AgentType.CODEX, { error("不应依赖进度") }, { codexInput(screen) }) {
            submitPromptText(builder(calls, true), "审查结果")
        }
        assertEquals(PromptSubmission.WAITING, attempt(approval))
        assertEquals(PromptSubmission.WAITING, attempt(approval + " \n".repeat(300)))
        assertEquals(PromptSubmission.WAITING, attempt(approval.replace("or esc", "or\nesc")))
        assertEquals(PromptSubmission.WAITING, attempt(approval.substringAfter('\n')))
        assertEquals(PromptSubmission.WAITING, attempt("Press enter to confirm or esc to cancel"))
        assertEquals(PromptSubmission.WAITING, attempt("Enter to submit\nall answers"))
        assertEquals(PromptSubmission.WAITING, attempt("↵ Submit answer ·\nEsc to cancel"))
        assertEquals(PromptSubmission.WAITING, attempt("Which approach?\n› 1. Keep\nEnter to submit answer"))
        assertEquals(PromptSubmission.WAITING, attempt("› 1. Keep\nEnter to submit answer · Tab to navigate"))
        assertEquals(PromptSubmission.WAITING, attempt("↑↓ Navigate | Enter to confirm | Esc to cancel"))
        assertTrue(calls.isEmpty())
        assertEquals(PromptSubmission.SENT, attempt("$approval\nWorking...\nesc to interrupt\n› "))
        assertEquals(listOf("requireBracketedPasteMode", "shouldExecute", "trySend(审查结果)"), calls)
    }

    @Test
    fun `登录选择和审批期间暂存，恢复执行后无输入行也按顺序提交`() {
        val queue = PromptQueue()
        var screen = "› 历史输入\nChoose how you want to use Codex.\n> 1. Sign in\nPress enter to continue"
        val writes = mutableListOf<String>()
        fun enqueue(text: String) = queue.offer(text, {
            submitIfReady(AgentType.CODEX, { false }, { codexInput(screen) }) { writes.add(text) }
        })
        enqueue("a")
        enqueue("b")
        assertEquals(PromptSubmission.WAITING, queue.retry())
        screen = "› 1. Yes\nPress enter to con\nfirm or esc to cancel"
        assertEquals(PromptSubmission.WAITING, queue.retry())
        screen = "› 1. Yes, proceed\n  2. No"
        assertEquals(PromptSubmission.WAITING, queue.retry())
        screen = "› 1. Yes, proceed\n  2. No\nPress enter to con"
        assertEquals(PromptSubmission.WAITING, queue.retry())
        screen = "  1. Yes\n› 2) No"
        assertEquals(PromptSubmission.WAITING, queue.retry())
        assertTrue(writes.isEmpty())
        screen = "Working...\nesc to interrupt"
        queue.retry()
        queue.retry()
        assertEquals(listOf("a", "b"), writes)
    }

    @Test
    fun `编号草稿和包含快捷键的草稿仍只提交一次`() {
        for (draft in listOf("› 1. 修复问题", "› 1) 先检查\n  2) 再修改", "› Please press Enter to confirm", "› Enter to submit answer", "› enter select · esc back")) {
            val screen = "Press enter to confirm or esc to cancel\n$draft"
            var writes = 0
            val result = submitIfReady(AgentType.CODEX, { false }, { codexInput(screen) }) {
                writes++
                true
            }
            assertEquals(draft, PromptSubmission.SENT, result)
            assertEquals(draft, 1, writes)
        }
    }

    @Test
    fun `Pi 轮次开始前收到提问事件就暂停，结束事件解除拦截`() {
        val progress = ProgressRecord()
        var writes = 0
        fun attempt() = submitIfReady(AgentType.PI, { progress.snapshot().waiting }, { error("不读屏") }) {
            writes++
            true
        }
        progress.setWaiting(true)
        assertFalse(progress.snapshot().active)
        assertEquals(PromptSubmission.WAITING, attempt())
        progress.start()
        progress.observe(true, waiting = null)
        assertEquals(PromptSubmission.WAITING, attempt())
        assertEquals(0, writes)
        progress.setWaiting(false)
        assertEquals(PromptSubmission.SENT, attempt())
        assertEquals(1, writes)
    }

    @Test
    fun `重试期间出现审查菜单时暂停，关闭后只提交一次`() {
        val calls = mutableListOf<String>()
        fun attempt(screen: String, accept: Boolean = true) = submitIfReady(AgentType.CODEX, { false }, { codexInput(screen) }) {
            submitPromptText(builder(calls, accept), "反馈")
        }
        assertEquals(PromptSubmission.NOT_READY, attempt("›", false))
        calls.clear()
        assertEquals(PromptSubmission.MENU_OPEN, attempt("Select a review preset\n  enter select · esc back\n"))
        assertEquals(PromptSubmission.MENU_OPEN, attempt("Custom review instructions\nenter submit · esc back"))
        assertEquals(PromptSubmission.MENU_OPEN, attempt("enter submit ·\nesc back"))
        assertTrue(calls.isEmpty())
        assertEquals(PromptSubmission.SENT, attempt("enter submit · esc back\n›"))
        assertEquals(listOf("requireBracketedPasteMode", "shouldExecute", "trySend(反馈)"), calls)
    }

    @Test
    fun `不支持审查菜单时跳过屏幕读取直接提交`() {
        val calls = mutableListOf<String>()
        val result = submitIfReady(AgentType.FREEHAND, { false }, { error("不应读屏") }) {
            submitPromptText(builder(calls, true), "方案")
        }
        assertEquals(PromptSubmission.SENT, result)
        assertEquals(listOf("requireBracketedPasteMode", "shouldExecute", "trySend(方案)"), calls)
    }

    @Test
    fun `一次发送正文并提交，要求括号粘贴模式`() {
        val calls = mutableListOf<String>()
        assertTrue(submitPromptText(builder(calls, accept = true), "修一下"))
        assertEquals(listOf("requireBracketedPasteMode", "shouldExecute", "trySend(修一下)"), calls)
    }

    @Test
    fun `不提交时只放进输入框，不带回车`() {
        val calls = mutableListOf<String>()
        assertTrue(submitPromptText(builder(calls, accept = true), "草稿", execute = false))
        assertEquals(listOf("requireBracketedPasteMode", "trySend(草稿)"), calls)
    }

    @Test
    fun `终端未开启括号粘贴时如实返回未送出`() {
        assertFalse(submitPromptText(builder(mutableListOf(), accept = false), "x"))
    }
}
