package com.github.izerui.imux.terminal

import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 一个终端一条队列。所有操作都在 EDT，只有队首可以尝试写终端。 */
internal class PromptQueue(private val reportError: (Exception) -> Unit = { logger<PromptQueue>().warn(it) }) {
    private val entries = ArrayDeque<Ticket>()
    private val state = MutableStateFlow<List<Ticket>>(emptyList())
    val pending: StateFlow<List<Ticket>> get() = state

    inner class Ticket(
        val source: String,
        private val write: () -> PromptSubmission,
        private val onFinished: (PromptSubmission) -> Unit,
        val senderTabId: String?,
    ) {
        val messageId by lazy { java.util.UUID.randomUUID().toString() }
        private val completion = CompletableDeferred<PromptSubmission>()
        var result: PromptSubmission? = null
            private set
        var blockedBy: PromptSubmission? = null
            private set

        fun attempt(): PromptSubmission = attemptOnce(write).also { blockedBy = it.takeIf { reason -> reason.blocked } }

        fun cancel() {
            if (entries.remove(this)) {
                state.value = entries.toList()
                finish(PromptSubmission.CANCELLED)
            }
        }

        /** 已经向发送方返回暂存编号后，只有投递失败才需要另行通知。 */
        fun onDeliveryFailure(notify: (String, PromptSubmission) -> Unit) {
            completion.invokeOnCompletion {
                val outcome = result
                if (outcome == PromptSubmission.OFFLINE || outcome == PromptSubmission.UNKNOWN) {
                    safely { notify(messageId, outcome) }
                }
            }
        }

        suspend fun await(stop: Deferred<Unit>? = null): PromptSubmission = try {
            if (stop == null) completion.await() else select {
                completion.onAwait { it }
                stop.onAwait { PromptSubmission.CANCELLED }
            }
        } finally {
            cancel()
        }

        internal fun finish(outcome: PromptSubmission) {
            result = outcome
            completion.complete(outcome)
            // 终端已接收时，标题或通知更新失败不能触发重发，也不能中止后续投递。
            safely { onFinished(outcome) }
        }
    }

    private fun <T> safely(action: () -> T): T? = try {
        action()
    } catch (error: Exception) {
        if (error is CancellationException || error is ControlFlowException) throw error
        reportError(error)
        null
    }

    private fun attemptOnce(write: () -> PromptSubmission) = safely(write) ?: PromptSubmission.UNKNOWN

    fun offer(
        source: String,
        attempt: () -> PromptSubmission,
        onFinished: (PromptSubmission) -> Unit = {},
        senderTabId: String? = null,
    ): Ticket {
        val ticket = Ticket(source, attempt, onFinished, senderTabId)
        if (entries.isEmpty()) {
            val outcome = ticket.attempt()
            if (!outcome.blocked) {
                ticket.finish(outcome)
                return ticket
            }
        }
        entries.addLast(ticket)
        state.value = entries.toList()
        return ticket
    }

    fun withdraw(senderTabId: String, messageId: String): Boolean {
        val ticket = entries.firstOrNull { it.senderTabId == senderTabId && it.messageId == messageId } ?: return false
        ticket.cancel()
        return true
    }

    /** 即时命令和手机的单次尝试不能抢在已暂存的消息之前。 */
    fun tryNow(attempt: () -> PromptSubmission): PromptSubmission =
        if (entries.isEmpty()) attemptOnce(attempt) else PromptSubmission.NOT_READY

    fun retry(): PromptSubmission? {
        while (entries.isNotEmpty()) {
            val ticket = entries.first()
            val outcome = ticket.attempt()
            if (outcome.blocked) return outcome
            entries.removeFirst()
            state.value = entries.toList()
            ticket.finish(outcome)
        }
        return null
    }

    suspend fun drain(awaitChange: suspend () -> Unit) {
        if (entries.firstOrNull()?.blockedBy == PromptSubmission.NOT_READY) delay(150)
        while (true) {
            when (retry()) {
                null -> return
                // 262 只有 trySend 的返回值能说明括号粘贴是否开启，没有对应的状态事件。
                PromptSubmission.NOT_READY -> delay(150)
                else -> awaitChange()
            }
        }
    }

    fun discard() {
        val old = entries.toList()
        entries.clear()
        state.value = emptyList()
        old.forEach { it.finish(PromptSubmission.OFFLINE) }
    }
}

internal enum class PromptSubmission(val blocked: Boolean = false) {
    SENT, WAITING(true), MENU_OPEN(true), NOT_READY(true), OFFLINE, CANCELLED,
    /** 写入异常时无法证明一个字节都没送出，不能自动重试。 */
    UNKNOWN
}
