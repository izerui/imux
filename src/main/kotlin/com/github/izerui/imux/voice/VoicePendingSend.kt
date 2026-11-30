package com.github.izerui.imux.voice

import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 等待放进输入框时的倒计时视图数据；[text] 是这段时间攒下的整段文字。 */
data class VoicePendingPreview(
    val remainingSeconds: Int,
    val text: String,
)

/** 提示条订阅倒计时；[preview] 为 null 表示已经放进输入框或本轮已取消。 */
fun interface VoicePendingListener {
    fun onPending(preview: VoicePendingPreview?)
}

/** 在 EDT 上延迟执行一次；返回取消函数。抽成接口是为了在测试里注入假时钟。 */
internal fun interface VoiceDelayScheduler {
    fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): () -> Unit
}

/**
 * 用服务的协程作用域在 EDT 上计时：随服务（插件卸载、IDE 退出）一起取消，不必另管生命周期。
 * 带 [ModalityState.any]：设置对话框开着时倒计时也照常走，不会被模态框卡住。
 */
internal class CoroutineVoiceDelayScheduler(private val scope: CoroutineScope) : VoiceDelayScheduler {
    override fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): () -> Unit {
        val job =
            scope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                delay(delayMillis.coerceAtLeast(0L))
                action()
            }
        return { job.cancel() }
    }
}

/**
 * 放入输入框前的等待窗口：识别出的句子先攒在插件里，不碰终端；
 * 连续 [delayMillis] 没有新句子才把整段一次性放进输入框，需要自动发送时同一次操作带回车。
 *
 * 中途停顿后可以继续补充，所有句子合在一起再放进去；等待期间可以读出剩余秒数供提示条倒计时。
 *
 * 所有方法都在 EDT 调用（与投递和计时回调同一条线程）。
 */
internal class VoicePendingSend(
    private val delayMillis: () -> Long,
    private val scheduler: VoiceDelayScheduler,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val onCommit: (String) -> Unit,
) {
    private var cancel: (() -> Unit)? = null
    private var deadlineMillis = 0L
    private var waiting = false
    private val text = StringBuilder()

    fun append(text: String) {
        appendJoined(text)
        deadlineMillis = nowMillis() + delayMillis()
        waiting = true
        reschedule()
    }

    /** 用户停止录音或页面收尾时立即放进输入框，不再等满等待窗口。 */
    fun flush() {
        if (!waiting) return
        cancelPending()
        commitNow()
    }

    /**
     * 等待期间又检测到新的说话（还没出整句）：把倒计时整体往后推 [delayMillis]，
     * 给「一句话拆成几段说」留足缓冲，不会在补充的半句话说完前先发出去。
     * 没有在等待时什么都不做，避免空文字也开始倒计时。
     */
    fun postpone() {
        if (!waiting) return
        deadlineMillis = nowMillis() + delayMillis()
        reschedule()
    }

    /** 取消本轮（主动取消、出错、关闭功能）：整段丢掉，一个字也不放进输入框。 */
    fun drop() {
        cancelPending()
        waiting = false
        deadlineMillis = 0L
        text.clear()
    }

    /** 等待中则返回距放进输入框的整秒数（向下取整到秒，最小 1）；否则返回 0。 */
    fun remainingSeconds(): Int {
        if (!waiting) return 0
        val left = deadlineMillis - nowMillis()
        return ((left + 999L) / 1000L).toInt().coerceAtLeast(0)
    }

    /** 正在等待放进输入框的整段文字，供提示条预览。 */
    fun preview(): String = text.toString()

    val isWaiting: Boolean get() = waiting

    private fun appendJoined(next: String) {
        if (text.isEmpty()) {
            text.append(next)
            return
        }
        // 中文按句号自然衔接，不留空格；两侧都是拉丁字母或数字时才补一个空格。
        val left = text.last()
        val right = next.firstOrNull()
        val needSpace =
            right != null &&
                !left.isWhitespace() &&
                left.code < 128 &&
                right.code < 128 &&
                left.isLetterOrDigit() &&
                right.isLetterOrDigit()
        if (needSpace) text.append(' ')
        text.append(next)
    }

    private fun reschedule() {
        cancelPending()
        cancel = scheduler.schedule(delayMillis()) { commitNow() }
    }

    private fun cancelPending() {
        cancel?.invoke()
        cancel = null
    }

    private fun commitNow() {
        cancel = null
        waiting = false
        deadlineMillis = 0L
        val content = text.toString()
        text.clear()
        if (content.isNotEmpty()) onCommit(content)
    }
}
