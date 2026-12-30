package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptQueueTest {
    @Test
    fun `普通消息就绪时同步送达且不显示等待`() {
        val queue = PromptQueue()
        val delivered = mutableListOf<PromptSubmission>()
        val ticket = queue.offer("A", { PromptSubmission.SENT }, delivered::add)
        assertEquals(PromptSubmission.SENT, ticket.result)
        assertEquals(listOf(PromptSubmission.SENT), delivered)
        assertTrue(queue.pending.value.isEmpty())
    }

    @Test
    fun `确认关闭时又打开菜单，退出后按顺序送达，不允许即时命令插队`() = runBlocking {
        val queue = PromptQueue()
        val writes = mutableListOf<String>()
        var screen = "Which?\n› 1. Keep\nEnter to submit answer"
        fun enqueue(source: String) = queue.offer(source, {
            submitIfReady(AgentType.CODEX, { false }, { codexInput(screen) }) { writes.add(source) }
        })
        val first = enqueue("回信")
        val next = enqueue("听写")
        assertEquals(listOf(first, next), queue.pending.value)
        assertEquals(PromptSubmission.NOT_READY, queue.tryNow { error("压缩命令插队") })
        assertEquals(PromptSubmission.WAITING, queue.retry())
        screen = "Select a review preset\nenter select · esc back"
        assertEquals(PromptSubmission.MENU_OPEN, queue.retry())
        assertTrue(writes.isEmpty())
        screen = "›"
        assertNull(queue.retry())
        assertNull(queue.retry())
        assertEquals(listOf("回信", "听写"), writes)
        assertEquals(PromptSubmission.SENT, first.await())
        assertEquals(PromptSubmission.SENT, next.await())
        assertTrue(queue.pending.value.isEmpty())
    }

    @Test
    fun `暂时无法粘贴时重试，确认期间等通知再发`() = runBlocking {
        val queue = PromptQueue()
        var attempts = 0
        val ticket = queue.offer("A", {
            when (++attempts) {
                1 -> PromptSubmission.NOT_READY
                2 -> PromptSubmission.WAITING
                else -> PromptSubmission.SENT
            }
        })
        var changes = 0
        withTimeout(3_000) { queue.drain { changes++ } }
        assertEquals(1, changes)
        assertEquals(3, attempts)
        assertEquals(PromptSubmission.SENT, ticket.result)
    }

    @Test
    fun `取消队首后下条可发，过期的取消操作不影响它`() {
        val queue = PromptQueue()
        val head = queue.offer("A", { PromptSubmission.MENU_OPEN })
        val next = queue.offer("B", { PromptSubmission.SENT })
        head.cancel()
        head.cancel()
        assertEquals(PromptSubmission.CANCELLED, head.result)
        assertEquals(listOf(next), queue.pending.value)
        queue.retry()
        assertEquals(PromptSubmission.SENT, next.result)
    }

    @Test
    fun `取消讨论成果和听写分别撤回待发文字`() = runBlocking {
        val queue = PromptQueue()
        val plan = queue.offer("讨论成果", { PromptSubmission.WAITING })
        val voice = queue.offer("语音", { error("取消后仍在发送") })
        val sending = async(start = CoroutineStart.UNDISPATCHED) { plan.await() }
        val dictation = async(start = CoroutineStart.UNDISPATCHED) { voice.await() }
        dictation.cancelAndJoin()
        assertEquals(PromptSubmission.CANCELLED, voice.result)
        sending.cancelAndJoin()
        assertEquals(PromptSubmission.CANCELLED, plan.result)
        assertTrue(queue.pending.value.isEmpty())
    }

    @Test
    fun `写入异常不重发，回调异常不改变已送达结果，后续仍能发出`() {
        val errors = mutableListOf<String?>()
        val queue = PromptQueue { errors += it.message }
        var attempts = 0
        val first = queue.offer("A", {
            if (++attempts == 1) PromptSubmission.WAITING else error("write")
        })
        val second = queue.offer("B", { PromptSubmission.SENT }, { error("notify") })
        val last = queue.offer("C", { PromptSubmission.SENT })
        queue.retry()
        queue.retry()
        assertEquals(2, attempts)
        assertEquals(PromptSubmission.UNKNOWN, first.result)
        assertEquals(PromptSubmission.SENT, second.result)
        assertEquals(PromptSubmission.SENT, last.result)
        assertEquals(listOf("write", "notify"), errors)
    }

    @Test
    fun `终端关闭时逐条通知且不影响另一标签`() {
        val queue = PromptQueue()
        val other = PromptQueue()
        val results = mutableListOf<PromptSubmission>()
        queue.offer("A", { PromptSubmission.WAITING }, results::add)
        queue.offer("B", { error("关闭后仍写入") }, results::add)
        val independent = other.offer("C", { PromptSubmission.SENT })
        queue.discard()
        queue.discard()
        assertEquals(listOf(PromptSubmission.OFFLINE, PromptSubmission.OFFLINE), results)
        assertTrue(queue.pending.value.isEmpty())
        assertEquals(PromptSubmission.SENT, independent.result)
    }
}
