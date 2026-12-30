package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.speech.SpeechService
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.SessionDecorations
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.serviceIfCreated
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 把听写服务和「文字去哪」接起来，是语音功能唯一的全局接线点：
 *
 * - 语音属于开启它的会话，同一时刻只有一个会话开着语音：只要不关就一直收音、文字只进这个会话，
 *   切到别的标签或别的软件都不影响。在另一个会话的麦克风按钮上开启，就把语音转过去，原会话随之关闭。
 * - 识别出的稳定句投递到开着语音的会话；开启自动发送时先攒着，等「放进输入框前等待」这么久
 *   没有新内容，才把整段一次性放进输入框并回车。停顿后补充的话会合并，不会半句先发出去。
 * - 状态变化、开关切换时刷新所有终端右上角的麦克风按钮（只在这里刷一次，不按标签重复刷）。
 * - 错误：开着语音的会话正被选中时由它的提示条显示（带重试）；看不到时才弹气泡，避免同一错误出现多次。
 * - 朗读同时开着：念的时候归朗读，听写只听停止口令（[VoiceStopWords]），识别的字不显示、不投递、不推迟发送；
 *   听到口令立刻停声，口令之后说的照常投递。用户的话发出去，朗读接着念新的回复。
 *
 * 所有方法与回调都在 EDT 上执行。
 */
@Service(Service.Level.APP)
class VoiceDictationController(private val scope: CoroutineScope) : Disposable {
    private val service = VoiceDictationService.getInstance()
    private val settings = VoiceSettings.getInstance()
    private val sink = VoiceTerminalSink(ActiveTerminalPutter)
    private val edt = Dispatchers.EDT + ModalityState.any().asContextElement()

    /** 各会话标签的听写条，连同它所属的会话：倒计时每帧只通知开着语音的那个会话。 */
    private val pendingListeners = java.util.concurrent.ConcurrentHashMap<VoicePendingListener, AgentTerminalVirtualFile>()

    /** 一句识别结果里朗读期间、喊停之前的字不归用户，见 [VoiceReadingCut]。 */
    private val readingCut = VoiceReadingCut()

    /** 最近一条临时结果与听写条上该显示的样子，见 [previewOf]。 */
    @Volatile
    private var previewSource: String? = null

    @Volatile
    private var preview = ""

    /** 用户按了听写条上的 ×：本轮剩下的识别结果一律丢掉，直到下一轮开始。 */
    private var cancelled = false

    /** 听写的文字已填进输入框、等用户自己按回车发出。 */
    private val manualSend = VoiceManualSend()
    private var countdownJob: Job? = null
    private val deliveries = mutableMapOf<Job, VoiceTarget?>()
    internal fun hasQueuedSpeech(): Boolean = deliveries.values.any { it === target }

    /** 开着语音的会话；保留到下一轮开始，停止后引擎吐出的最后一句仍投到这里。 */
    private var target: VoiceTarget? = null

    /** 正在把语音换到别的会话：这期间发出原会话攒着的话，不触发「发送后停止听写」。只在 EDT 读写。 */
    private var switchingTarget = false

    private val pendingSend =
        VoicePendingSend(
            delayMillis = { settings.state.autoSubmitDelaySeconds * 1000L },
            scheduler = CoroutineVoiceDelayScheduler(scope),
            onCommit = ::commitPending,
        )

    private val settingsListener: (VoiceSettingsState) -> Unit = { state ->
        onEdt {
            // 关闭功能时用户明确不要这轮听写了，攒下的文字直接丢弃。
            if (!state.enabled) {
                deliveries.keys.toList().forEach { it.cancel() }
                discardPending()
            } else if (!state.autoSubmit && pendingSend.isWaiting) {
                // 倒计时中关掉自动发送：不再需要倒计时，攒下的文字立即放进输入框（不回车）。
                flushPending()
            } else if (state.autoSubmit && state.autoSubmitDelaySeconds <= 0 && pendingSend.isWaiting) {
                // 倒计时中把停顿改成 0 秒：不再等，攒下的整段立即放进并回车；
                // 否则下一句会直接发出，跑到还在等的前文前面。
                flushPending()
            }
            SessionDecorations.changed()
        }
    }

    private val serviceSink =
        object : VoiceEventSink {
            override fun onState(state: VoiceState) =
                onEdt {
                    // 新一轮开始：上一轮留在输入框里的文字与这一轮无关
                    if (state == VoiceState.STARTING) {
                        readingCut.sentenceEnded()
                        manualSend.reset()
                        cancelled = false
                    }
                    when (state) {
                        // 停止后引擎可能还吐出一句；回到 IDLE 说明本轮的句子都到齐了，立即放进去。
                        // 例外：在设置里关掉功能时，服务的设置监听先注册、先收到通知，会先把状态打回 IDLE，
                        // 这条排在本类设置监听的「丢弃」前面；这里按此刻的设置判断，关掉了就丢弃，不放进、不发送。
                        VoiceState.IDLE -> if (settings.state.enabled) flushPending() else discardPending()
                        VoiceState.ERROR, VoiceState.UNAVAILABLE -> discardPending()
                        else -> Unit
                    }
                    // 喊停后用户自己关了麦克风（或出错停了）：不会再说新的要求了，朗读不用再等，之后的回复照常念
                    if (!state.inSession) speech()?.userSent()
                    SessionDecorations.changed()
                }

            // 等待期间又开口（哪怕还没出整句）：倒计时整体往后推，一句话拆成几段说时不会先发出去半句。
            override fun onTemp(text: String) {
                if (text.isBlank()) return
                // 朗读期间只听停止口令，听到了立刻停声，不等这句说完
                val shown = userPart(text)
                rememberPreview(text, shown)
                if (shown.isBlank()) return
                onEdt {
                    if (pendingSend.isWaiting) {
                        pendingSend.postpone()
                        restartCountdown()
                    }
                }
            }

            override fun onFinal(text: String) {
                val options = settings.state
                // 朗读期间没喊停的整句（喇叭声）、只说了口令的整句：没有要发的
                val heard = userPart(text)
                readingCut.sentenceEnded()
                if (heard.isBlank()) return
                onEdt {
                    // 已按 × 关闭：停止过程中吐出的最后一句不再放进去
                    if (cancelled) return@onEdt
                    if (options.autoSubmit && options.autoSubmitDelaySeconds > 0) {
                        pendingSend.append(heard)
                        restartCountdown()
                    } else {
                        deliver(heard, execute = options.autoSubmit)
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
    }

    override fun dispose() {
        target = null
        settings.removeListener(settingsListener)
        service.removeSink(serviceSink)
        pendingListeners.clear()
    }

    /**
     * 快捷键：总开关。正在录音就停（不管当前在哪个标签）；没在录音就在当前选中的会话开启，
     * 没有选中会话时提示先切到一个会话。
     */
    fun toggle() {
        if (service.state.inSession) {
            stop()
            return
        }
        val current = sink.currentTarget()
        if (current == null) {
            if (settings.state.enabled) notify(ImuxBundle.message("voice.error.no.session"), NotificationType.WARNING)
            return
        }
        toggle(current)
    }

    /**
     * 会话右上角麦克风按钮：在 [session] 上开或关语音。语音开在别的会话时，转到 [session]：
     * 原会话还没放进去的文字先照常放进原会话，之后的话进 [session]，识别引擎不用重启。
     */
    fun toggle(session: VoiceTarget) {
        if (service.state.inSession && isTarget(session.file)) {
            stop()
        } else {
            start(session)
        }
    }

    /** 明确的开始动作只启不停；状态在菜单判断与调用之间变化，也不能关闭刚开始的录音。 */
    fun start(session: VoiceTarget) {
        val state = service.state
        when {
            // 原会话正在收尾最后一句，此时转走会把它的最后一句抢过来；等收尾完再开。
            state == VoiceState.STOPPING -> Unit
            state.inSession && isTarget(session.file) -> Unit
            state.inSession -> {
                // 换会话不是「发完就停」：原会话攒着的话照常发出，录音不停，接着在新会话听写。
                switchingTarget = true
                try {
                    pendingSend.flush()
                } finally {
                    switchingTarget = false
                }
                // 原会话输入框里没发出的文字留在原会话，在新会话按回车与它无关
                manualSend.reset()
                target = session
                emitPending()
                SessionDecorations.changed()
            }
            settings.state.enabled -> {
                target = session
                // 前置条件探测要跑 `node -v`，放到后台线程；失败原因经 onError 统一显示。
                val begin = service.prepareStart() ?: return
                scope.launch(Dispatchers.IO) { begin() }
            }
        }
    }

    private fun stop() {
        scope.launch(Dispatchers.IO) { service.stop() }
    }

    /**
     * 听写条上的 ×：直接关闭听写。与麦克风按钮、快捷键的「停止」不同，攒着的文字整段丢掉，
     * 不放进输入框、不发送；停止过程中引擎吐出的最后一句也丢掉，直到下一轮开始。
     */
    fun cancel() {
        cancelled = true
        discardPending()
        manualSend.reset()
        if (service.state.inSession) stop()
    }

    /**
     * 某个会话标签的界面被释放（关标签、关工程，或拖动标签时先拆后建）。语音开在这个会话上、且会话确实不在了，
     * 就停止录音：会话一关，它的按钮和提示条也没了，别处的按钮都显示「开始」，不停的话麦克风会在看不见的地方一直开着。
     * 推迟一拍再判断：标签界面先于 TerminalHost.closeSession 释放，等记账落定；拖动标签重建时会话仍在账上，不会误停。
     */
    fun sessionClosed(file: AgentTerminalVirtualFile) {
        onEdt {
            if (isTarget(file) && service.state.inSession && !sink.isOpen(target)) stop()
        }
    }

    /** 语音是否开在 [file] 这个会话上；提示条和录音中的按钮只在这个会话上显示。 */
    fun isTarget(file: AgentTerminalVirtualFile): Boolean {
        val t = target ?: return false
        return t.file === file || t.file.sessionKey == file.sessionKey
    }

    /**
     * 提示条上的「重新说」：攒着还没放进输入框的文字整段丢掉、倒计时收起，录音不停，接着说就是新的一段。
     * 只清插件里攒着的；已经放进输入框的文字不动。
     */
    fun startOver() = discardPending()

    /** 朗读服务还没创建就肯定没在念；不为分辨回声去创建它。 */
    private fun speech(): SpeechService? = ApplicationManager.getApplication().serviceIfCreated<SpeechService>()

    /**
     * 这一句（从开头累加的识别结果）里归用户的部分。朗读期间（[SpeechService.isReadingAloud]）只听停止口令：
     * 没有口令，整句都不要；有口令就停下朗读，只要口令之后的。朗读停下以后，这一句里先前不要的字仍然切掉。
     * 显示在听写条上的与发出去的都走这里。
     */
    private fun userPart(text: String): String {
        val speech = speech()
        if (speech != null && speech.isReadingAloud()) {
            val stop = VoiceStopWords.find(text, speech.spokenText())
            if (stop < 0) {
                readingCut.skip(VoiceStopWords.countChars(text))
                return ""
            }
            speech.stopForUser()
            readingCut.skip(stop)
        }
        return readingCut.apply(text)
    }

    private fun rememberPreview(
        source: String,
        shown: String,
    ) {
        previewSource = source
        preview = shown
    }

    /**
     * 听写条上该显示的文字：朗读期间一个字也不显示，喊停后只显示口令之后用户说的。
     * 由本类先收到同一条临时结果并算好，听写条随后来取；不是同一条时按已记下的切口现切（不再判断口令）。
     */
    fun previewOf(text: String): String = if (text == previewSource) preview else readingCut.apply(text)

    /** 朗读正在出声：听写条提示说哪些口令可以打断。按出声与否而不按回声余量，余量结束时没有事件来刷新听写条。 */
    fun isSpeaking(): Boolean = speech()?.snapshot?.speaking == true

    /** 用户喊停了、还没发出新的要求：听写条提示「已停下，请说新的要求」。 */
    fun isStoppedForUser(): Boolean = speech()?.snapshot?.heldForUser == true

    /** 录音结束时不等满等待窗口，把攒下的整段马上放进输入框。 */
    private fun flushPending() {
        pendingSend.flush()
        emitPending()
    }

    fun addPendingListener(
        file: AgentTerminalVirtualFile,
        listener: VoicePendingListener,
    ) {
        pendingListeners[listener] = file
        listener.onPending(currentPreview())
    }

    fun removePendingListener(listener: VoicePendingListener) {
        pendingListeners.remove(listener)
    }

    val state: VoiceState get() = service.state

    private fun discardPending() {
        // 攒着的话不发了（取消、重新说、关掉功能）：朗读不用再等
        speech()?.userSent()
        pendingSend.drop()
        deliveries.filterValues { it === target }.keys.forEach { it.cancel() }
        countdownJob?.cancel()
        emitPending()
    }

    private fun commitPending(text: String) {
        countdownJob?.cancel()
        emitPending()
        deliver(text, execute = settings.state.autoSubmit)
    }

    /**
     * 文字已进输入框。自动发送（[executed]）时就是「发送了」；没有回车时等用户自己在这个会话里按回车，
     * 那一下才算发送，见 [userPressedEnter]。没勾「持续听写」时，两种发送之后都停止录音。
     */
    private fun afterDelivered(executed: Boolean) {
        if (executed) {
            // 话发出去了：朗读接着念 AI 之后的回复
            speech()?.userSent()
            manualSend.reset()
            if (!switchingTarget && shouldStopAfterSend(settings.state, service.state)) stop()
        } else {
            manualSend.delivered()
        }
    }

    /**
     * 终端里按下了不带修饰键的回车。听写填进输入框、还没发出的文字被这一下发出去时，按设置停止录音；
     * 输入框里没有听写的文字（用户自己打字回车）不算，不会把听写关掉。
     */
    fun userPressedEnter(file: AgentTerminalVirtualFile) {
        if (!isTarget(file)) return
        if (!manualSend.enterPressed()) return
        speech()?.userSent()
        if (shouldStopAfterSend(settings.state, service.state)) stop()
    }

    private fun deliver(
        text: String,
        execute: Boolean,
    ) {
        val owner = target
        scope.launch(edt, start = CoroutineStart.UNDISPATCHED) {
            val job = checkNotNull(coroutineContext[Job])
            deliveries[job] = owner
            try {
                emitPending(targetOnly = true)
                when (sink.deliver(owner, text, execute)) {
                    VoiceDeliveryResult.SentToTerminal -> if (target === owner) afterDelivered(execute && settings.state.autoSubmit)
                    VoiceDeliveryResult.NoTerminal -> {
                        notify(ImuxBundle.message("voice.delivery.no.terminal", text), NotificationType.WARNING)
                        if (target === owner && service.state.inSession) stop()
                    }
                    VoiceDeliveryResult.Unknown -> {
                        notify(ImuxBundle.message("delivery.check") + "\n" + text, NotificationType.WARNING)
                        if (target === owner) speech()?.userSent()
                    }
                    VoiceDeliveryResult.Cancelled -> if (target === owner) speech()?.userSent()
                }
            } finally {
                deliveries.remove(job)
                emitPending(targetOnly = true)
            }
        }
    }

    /**
     * 等待期间每 [COUNTDOWN_FRAME_MILLIS] 刷新一次提示条底部的倒数线，让它平滑缩短；
     * 真正的放入由 [pendingSend] 自己的计时决定，这里只管显示。只在等待时跑，放入或丢弃后即停。
     */
    private fun restartCountdown() {
        countdownJob?.cancel()
        emitPending()
        countdownJob =
            scope.launch(edt) {
                while (isActive && pendingSend.isWaiting) {
                    delay(COUNTDOWN_FRAME_MILLIS)
                    // 每帧只刷开着语音的那个会话；其他会话不显示倒计时，不必每秒被通知十次
                    emitPending(targetOnly = true)
                }
            }
    }

    /** 开始、放入、丢弃、换会话时通知全部会话（换走的会话要收起提示条）；倒计时逐帧刷新只通知 [target]。 */
    private fun emitPending(targetOnly: Boolean = false) {
        val preview = currentPreview()
        pendingListeners.forEach { (listener, file) -> if (!targetOnly || isTarget(file)) listener.onPending(preview) }
    }

    private fun currentPreview(): VoicePendingPreview? {
        if (!pendingSend.isWaiting) return null
        return VoicePendingPreview(pendingSend.remainingFraction(), pendingSend.preview())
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
        /** 倒数线的刷新间隔：足够平滑，又不至于频繁重绘。 */
        private const val COUNTDOWN_FRAME_MILLIS = 100L

        fun getInstance(): VoiceDictationController =
            ApplicationManager.getApplication().getService(VoiceDictationController::class.java)
    }
}
