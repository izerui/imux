package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import kotlinx.coroutines.CompletableDeferred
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
    fun `停止审查和取消听写分别撤回待发文字`() = runBlocking {
        val queue = PromptQueue()
        val stop = CompletableDeferred<Unit>()
        val peer = queue.offer("审查", { PromptSubmission.WAITING })
        val voice = queue.offer("语音", { error("取消后仍在发送") })
        val review = async(start = CoroutineStart.UNDISPATCHED) { peer.await(stop) }
        val dictation = async(start = CoroutineStart.UNDISPATCHED) { voice.await() }
        dictation.cancelAndJoin()
        assertEquals(PromptSubmission.CANCELLED, voice.result)
        stop.complete(Unit)
        assertEquals(PromptSubmission.CANCELLED, review.await())
        assertEquals(PromptSubmission.CANCELLED, peer.result)
        assertTrue(queue.pending.value.isEmpty())
    }

    @Test
    fun `撤回只作用于发送方自己的指定待发消息`() {
        val queue = PromptQueue()
        val first = queue.offer("A", { PromptSubmission.WAITING }, senderTabId = "a")
        val second = queue.offer("A", { PromptSubmission.SENT }, senderTabId = "a")
        assertEquals(false, queue.withdraw("b", first.messageId))
        assertEquals(true, queue.withdraw("a", first.messageId))
        assertEquals(PromptSubmission.CANCELLED, first.result)
        queue.retry()
        assertEquals(PromptSubmission.SENT, second.result)
        assertEquals(false, queue.withdraw("a", second.messageId))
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
    fun `发送方撤回和接收方取消均不发失败回执，终端关闭只通知一次`() {
        val queue = PromptQueue()
        val reports = mutableListOf<Pair<String, PromptSubmission>>()
        fun pending() = queue.offer("A", { PromptSubmission.WAITING }, senderTabId = "a").also {
            it.onDeliveryFailure { id, outcome -> reports += id to outcome }
        }
        val first = pending()
        assertTrue(queue.withdraw("a", first.messageId))
        assertTrue(reports.isEmpty())
        pending().cancel()
        assertTrue(reports.isEmpty())
        val last = pending()
        queue.discard()
        queue.discard()
        assertEquals(listOf(last.messageId to PromptSubmission.OFFLINE), reports)
    }

    @Test
    fun `暂存后写入异常通知原编号，随后的成功消息无回执`() {
        val queue = PromptQueue { }
        val reports = mutableListOf<Pair<String, PromptSubmission>>()
        queue.offer("挡住队首", { PromptSubmission.WAITING }).also { head ->
            val failed = queue.offer("A", { error("写入异常") })
            failed.onDeliveryFailure { id, outcome -> reports += id to outcome }
            queue.offer("B", { PromptSubmission.SENT }).onDeliveryFailure { id, outcome -> reports += id to outcome }
            head.cancel()
            queue.retry()
            assertEquals(listOf(failed.messageId to PromptSubmission.UNKNOWN), reports)
        }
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
