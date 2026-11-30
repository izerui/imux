package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.SessionDecorations
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeFrame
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
 * - 开始录音时锁定当时选中的会话，这一轮说的话只进这个会话，中途切到别的会话也不跟着走。
 * - 离开这个会话（切到别的标签、关掉它、切到 IDE 之外）就自动停止录音，防止忘了关把无关的话发出去；
 *   这时还没放进去的文字只填进输入框、不回车，并提示用户录音已自动停止。
 * - 识别出的稳定句投递到锁定的会话；开启自动发送时先攒着，等「放进输入框前等待」这么久
 *   没有新内容，才把整段一次性放进输入框并回车。停顿后补充的话会合并，不会半句先发出去。
 * - 状态变化、开关切换时刷新所有终端右上角的麦克风按钮（只在这里刷一次，不按标签重复刷）。
 * - 错误：锁定的会话正被选中时由它的提示条显示（带重试）；看不到时才弹气泡，避免同一错误出现多次。
 *
 * 所有方法与回调都在 EDT 上执行。
 */
@Service(Service.Level.APP)
class VoiceDictationController(private val scope: CoroutineScope) : Disposable {
    private val service = VoiceDictationService.getInstance()
    private val settings = VoiceSettings.getInstance()
    private val sink = VoiceTerminalSink(ActiveTerminalPutter)
    private val edt = Dispatchers.EDT + ModalityState.any().asContextElement()

    private val pendingListeners = CopyOnWriteArrayList<VoicePendingListener>()
    private var countdownJob: Job? = null

    /** 本轮锁定的会话；保留到下一轮开始，停止后引擎吐出的最后一句仍投到这里。 */
    private var target: VoiceTarget? = null

    /** 本轮是否已离开锁定的会话；离开后放进输入框的文字一律不回车。 */
    private var leftTarget = false

    /** 本轮对锁定会话的监听（切换标签、工程关闭）；下一轮开始或控制器释放时一并解除。 */
    private var targetWatch: Disposable? = null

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
                        deliver(text, execute = shouldPressEnter(options.autoSubmit, leftTarget))
                    }
                }
            }

            override fun onError(message: String) =
                onEdt {
                    // 终端提示条（带重试）能显示时不再弹气泡，同一个错误只说一次。
                    if (!sink.isSelected(target)) notify(message, NotificationType.WARNING)
                }

            override fun onNotice(message: String) = onEdt { notify(message, NotificationType.INFORMATION) }
        }

    init {
        settings.addListener(settingsListener)
        service.addSink(serviceSink)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationDeactivated(ideFrame: IdeFrame) = leave(VoiceLeaveReason.IDE_DEACTIVATED)
            },
        )
    }

    override fun dispose() {
        target = null
        targetWatch?.let(Disposer::dispose)
        targetWatch = null
        settings.removeListener(settingsListener)
        service.removeSink(serviceSink)
        pendingListeners.clear()
    }

    /**
     * 开始或停止。开始时锁定当前选中的会话；没有选中会话就不开始，提示先切到一个会话。
     * 前置条件探测要跑 `node -v`，所以放到后台线程；失败原因经 onError 统一显示。
     */
    fun toggle() {
        if (service.state.inSession) {
            scope.launch(Dispatchers.IO) { service.stop() }
            return
        }
        if (!settings.state.enabled) return
        val current = sink.currentTarget()
        if (current == null) {
            notify(ImuxBundle.message("voice.error.no.session"), NotificationType.WARNING)
            return
        }
        lockTarget(current)
        scope.launch(Dispatchers.IO) { service.toggle() }
    }

    /** 本轮是否锁定在 [file] 所在的会话；会话提示条只在锁定的会话上显示。 */
    fun isTarget(file: AgentTerminalVirtualFile): Boolean {
        val t = target ?: return false
        return t.file === file || t.file.sessionKey == file.sessionKey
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

    private fun lockTarget(next: VoiceTarget) {
        // 先换目标再解除旧监听：旧监听解除时触发的回调看到的已是新目标，不会误判离开。
        target = next
        leftTarget = false
        targetWatch?.let(Disposer::dispose)
        // 挂在工程下：工程关闭时随之释放，并按离开处理。回调发生在工程拆除途中，
        // 推迟到拆完再处理，届时工程已是 disposed，投递会如实报告会话不在了而不去碰正在拆的服务。
        val watch = Disposer.newDisposable(next.project, "imux-voice-target")
        targetWatch = watch
        Disposer.register(watch) { onEdt { if (target === next) leave(VoiceLeaveReason.TAB_SWITCHED) } }
        next.project.messageBus.connect(watch).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (target === next && !sink.isSelected(next)) leave(VoiceLeaveReason.TAB_SWITCHED)
                }
            },
        )
    }

    /** 离开锁定的会话：停止录音；还没放进去的文字马上填进输入框、不回车，并告诉用户录音已自动停止。 */
    private fun leave(reason: VoiceLeaveReason) {
        if (target == null || leftTarget || !shouldStopOnLeave(service.state, reason)) return
        leftTarget = true
        pendingSend.flush()
        emitPending()
        scope.launch(Dispatchers.IO) { service.stop() }
        notify(ImuxBundle.message("voice.notice.left.session"), NotificationType.INFORMATION)
    }

    private fun discardPending() {
        pendingSend.drop()
        countdownJob?.cancel()
        emitPending()
    }

    private fun commitPending(text: String) {
        countdownJob?.cancel()
        emitPending()
        deliver(text, execute = shouldPressEnter(settings.state.autoSubmit, leftTarget))
    }

    private fun deliver(
        text: String,
        execute: Boolean,
    ) {
        when (sink.deliver(target, text, execute)) {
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
