package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.SessionDecorations
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 把听写服务和「文字去哪」接起来，是语音功能唯一的全局接线点：
 *
 * - 识别出的稳定句投递到活动终端；开启自动发送时先攒着，等「放进输入框前等待」这么久
 *   没有新内容，才把整段一次性放进输入框并回车。停顿后补充的话会合并，不会半句先发出去。
 * - 状态变化、开关切换时刷新所有终端右上角的麦克风按钮（只在这里刷一次，不按标签重复刷）。
 * - 错误：有选中的会话终端时由终端里的提示条显示（带重试）；没有终端可显示时才弹气泡，避免同一错误出现多次。
 *
 * 除 [toggle] 外，所有方法与回调都在 EDT 上执行。
 */
@Service(Service.Level.APP)
class VoiceDictationController(private val scope: CoroutineScope) : Disposable {
    private val service = VoiceDictationService.getInstance()
    private val settings = VoiceSettings.getInstance()
    private val sink = VoiceTerminalSink()
    private val edt = Dispatchers.EDT + ModalityState.any().asContextElement()

    private val pendingListeners = CopyOnWriteArrayList<VoicePendingListener>()
    private var countdownJob: Job? = null

    private val pendingSend =
        VoicePendingSend(
            delayMillis = { settings.state.autoSubmitDelaySeconds * 1000L },
            scheduler = CoroutineVoiceDelayScheduler(scope),
            onCommit = ::commitPending,
        )

    private val settingsListener: (VoiceSettingsState) -> Unit = { state ->
        onEdt {
            // 关闭功能时用户明确不要这轮听写了，攒下的文字直接丢弃。
            if (!state.enabled) discardPending()
            SessionDecorations.changed()
        }
    }

    private val serviceSink =
        object : VoiceEventSink {
            override fun onState(state: VoiceState) =
                onEdt {
                    when (state) {
                        // 停止后引擎可能还吐出一句；回到 IDLE 说明本轮的句子都到齐了，立即放进去。
                        VoiceState.IDLE -> flushPending()
                        VoiceState.ERROR, VoiceState.UNAVAILABLE -> discardPending()
                        else -> Unit
                    }
                    SessionDecorations.changed()
                }

            // 等待期间又开口（哪怕还没出整句）：倒计时整体往后推，一句话拆成几段说时不会先发出去半句。
            override fun onTemp(text: String) {
                if (text.isBlank()) return
                onEdt {
                    if (pendingSend.isWaiting) {
                        pendingSend.postpone()
                        restartCountdown()
                    }
                }
            }

            override fun onFinal(text: String) {
                val options = settings.state
                onEdt {
                    if (options.autoSubmit && options.autoSubmitDelaySeconds > 0) {
                        pendingSend.append(text)
                        restartCountdown()
                    } else {
                        deliver(text, execute = options.autoSubmit)
                    }
                }
            }

            override fun onError(message: String) =
                onEdt {
                    // 终端提示条（带重试）能显示时不再弹气泡，同一个错误只说一次。
                    if (!sink.hasActiveTerminal()) notify(message, NotificationType.WARNING)
                }

            override fun onNotice(message: String) = onEdt { notify(message, NotificationType.INFORMATION) }
        }

    init {
        settings.addListener(settingsListener)
        service.addSink(serviceSink)
    }

    override fun dispose() {
        settings.removeListener(settingsListener)
        service.removeSink(serviceSink)
        pendingListeners.clear()
    }

    /** 开始或停止。前置条件探测要跑 `node -v`，所以放到后台线程；失败原因经 onError 统一显示。 */
    fun toggle() {
        if (!settings.state.enabled && !service.state.inSession) return
        scope.launch(Dispatchers.IO) { service.toggle() }
    }

    /** 提示条上的「立即发送」：不等满等待窗口，把攒下的整段马上放进输入框。 */
    fun flushPending() {
        pendingSend.flush()
        emitPending()
    }

    fun addPendingListener(listener: VoicePendingListener) {
        pendingListeners.add(listener)
        listener.onPending(currentPreview())
    }

    fun removePendingListener(listener: VoicePendingListener) {
        pendingListeners.remove(listener)
    }

    val state: VoiceState get() = service.state

    private fun discardPending() {
        pendingSend.drop()
        countdownJob?.cancel()
        emitPending()
    }

    private fun commitPending(text: String) {
        countdownJob?.cancel()
        emitPending()
        deliver(text, execute = settings.state.autoSubmit)
    }

    private fun deliver(
        text: String,
        execute: Boolean,
    ) {
        when (sink.deliver(text, execute)) {
            VoiceDeliveryResult.SentToTerminal -> Unit
            VoiceDeliveryResult.NoTerminal -> notify(ImuxBundle.message("voice.delivery.no.terminal", text), NotificationType.WARNING)
            VoiceDeliveryResult.NotReady -> notify(ImuxBundle.message("voice.delivery.not.ready", text), NotificationType.WARNING)
        }
    }

    /** 每秒刷新一次提示条上的剩余秒数；真正的放入由 [pendingSend] 自己的计时决定。 */
    private fun restartCountdown() {
        countdownJob?.cancel()
        emitPending()
        countdownJob =
            scope.launch(edt) {
                while (isActive && pendingSend.isWaiting) {
                    delay(1000)
                    emitPending()
                }
            }
    }

    private fun emitPending() {
        val preview = currentPreview()
        pendingListeners.forEach { it.onPending(preview) }
    }

    private fun currentPreview(): VoicePendingPreview? {
        if (!pendingSend.isWaiting) return null
        val seconds = pendingSend.remainingSeconds().takeIf { it > 0 } ?: return null
        return VoicePendingPreview(seconds, pendingSend.preview())
    }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(action, ModalityState.any())
    }

    private fun notify(
        message: String,
        type: NotificationType,
    ) {
        NotificationGroupManager
            .getInstance()
            .getNotificationGroup("imux.voice")
            .createNotification(ImuxBundle.message("voice.notification.title"), message, type)
            .notify(null)
    }

    companion object {
        fun getInstance(): VoiceDictationController =
            ApplicationManager.getApplication().getService(VoiceDictationController::class.java)
    }
}
