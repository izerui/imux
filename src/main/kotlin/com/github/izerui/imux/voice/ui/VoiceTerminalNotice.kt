package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.speech.SpeechService
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeAction
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceEventSink
import com.github.izerui.imux.voice.VoicePendingListener
import com.github.izerui.imux.voice.VoicePendingPreview
import com.github.izerui.imux.voice.VoiceState
import com.github.izerui.imux.voice.isPlainEnterPress
import com.github.izerui.imux.voice.joinDictationText
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 一个会话标签底部的语音提示条：录音状态、临时识别文字、待放入文字的倒计时、错误与重试。
 *
 * 语音属于开启它的会话，所以只在本标签开着语音、且被选中时显示；切走时收起，切回来接着显示。
 * 语音转到别的会话时，由控制器发出的待放入通知触发重新渲染，这里随之收起。
 * 所有渲染都在 EDT 上进行，[render] 只读本类在 EDT 上维护的字段。
 */
internal class VoiceTerminalNotice(
    private val project: Project,
    private val file: AgentTerminalVirtualFile,
    parent: Disposable,
    private val notices: NoticeSink,
    private val controller: VoiceDictationController,
) : VoiceEventSink,
    VoicePendingListener {
    private val service = VoiceDictationService.getInstance()
    private var state = service.state
    private var tempText = ""
    private var pendingPreview: VoicePendingPreview? = null

    init {
        service.addSink(this)
        controller.addPendingListener(file, this)
        project.messageBus.connect(parent).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.oldFile === file || event.newFile === file) render()
                }
            },
        )
        // 「发送后停止听写」的手动发送：听写文字填进输入框后，在这个会话里按回车就是发出去了
        val view = file.terminalView
        val enterJob =
            view.coroutineScope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                view.keyEventsFlow.collect { if (isPlainEnterPress(it.awtEvent)) controller.userPressedEnter(file) }
            }
        // 朗读开始、停止出声、喊停时换提示文字，随标签释放
        SpeechService.getInstance().addListener(parent) { onEdt { render() } }
        Disposer.register(parent) {
            enterJob.cancel()
            service.removeSink(this)
            controller.removePendingListener(this)
            controller.sessionClosed(file)
        }
        render()
    }

    override fun onState(state: VoiceState) =
        onEdt {
            this.state = state
            if (!state.inSession) {
                tempText = ""
                pendingPreview = null
            }
            render()
        }

    override fun onTemp(text: String) {
        // 朗读时一个字也不显示（只听口令）；喊停后只显示口令之后用户说的，与发出去的一致
        val shown = controller.previewOf(text)
        onEdt {
            tempText = shown
            render()
        }
    }

    // 连续识别：出了一句后继续聆听，临时文字清空，条仍在。
    override fun onFinal(text: String) =
        onEdt {
            tempText = ""
            render()
        }

    override fun onPending(preview: VoicePendingPreview?) =
        onEdt {
            pendingPreview = preview
            render()
        }

    override fun onError(message: String) =
        onEdt {
            if (!isShowingTarget()) return@onEdt
            notices.flash(
                Notice(
                    key = "voice:error",
                    tone = NoticeTone.WARNING,
                    text = message,
                    icon = AllIcons.General.Warning,
                ),
            )
        }

    private fun render() {
        if (project.isDisposed) return
        notices.persistent(if (isShowingTarget()) currentNotice() else null)
    }

    private fun currentNotice(): Notice? {
        val preview = pendingPreview
        if (preview != null) {
            val speaking = tempText.isNotBlank()
            return notice(
                pendingNoticeText(preview, tempText),
                // 又开口时放入时间随说话往后推，倒数线没有意义，不画
                countdown = if (speaking) null else preview.remaining,
                // 攒着的文字说乱了：清空重说，录音不停
                actions = listOf(NoticeAction(ImuxBundle.message("voice.notice.start.over")) { controller.startOver() }),
            )
        }
        return when (state) {
            VoiceState.STARTING -> notice(ImuxBundle.message("voice.notice.starting"))
            VoiceState.RECORDING ->
                notice(
                    tempText.ifEmpty {
                        // 朗读时说明说哪些口令能打断；喊停后提示接着说新的要求
                        ImuxBundle.message(
                            when {
                                controller.isStoppedForUser() -> "voice.notice.listening.stopped"
                                controller.isSpeaking() -> "voice.notice.listening.speaking"
                                else -> "voice.notice.listening"
                            },
                        )
                    },
                    actions = if (controller.hasQueuedSpeech()) {
                        listOf(NoticeAction(ImuxBundle.message("voice.notice.start.over")) { controller.startOver() })
                    } else emptyList(),
                )
            VoiceState.STOPPING -> notice(ImuxBundle.message("voice.notice.recognizing"))
            VoiceState.IDLE, VoiceState.UNAVAILABLE, VoiceState.ERROR -> null
        }
    }

    private fun notice(
        text: String,
        countdown: Float? = null,
        actions: List<NoticeAction> = emptyList(),
    ) = Notice(
        key = NOTICE_KEY,
        tone = NoticeTone.INFO,
        text = text,
        icon = AllIcons.CodeWithMe.CwmMicOn,
        actions = actions,
        // × 是「关闭听写」：停止录音并丢掉攒着的文字，不放进输入框、不发送
        closable = true,
        onClose = { controller.cancel() },
        countdown = countdown,
        // 听写文字越说越长：一行放不下时保住末尾最新说的话，前面省略
        keepEnd = true,
    )

    private fun isShowingTarget(): Boolean =
        !project.isDisposed &&
            controller.isTarget(file) &&
            FileEditorManager.getInstance(project).selectedFiles.any { it === file }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) action() }, ModalityState.any())
    }

    private companion object {
        const val NOTICE_KEY = "voice:dictation"
    }
}

/**
 * 待放入期间提示条上的文字。又开口时（[speaking] 是正在识别、还没成句的文字）回到正常听写的样子：
 * 已攒下的文字接上正在说的内容；没在说话时就是攒下的整段。倒计时不写进文字，画成提示条底部缩短的线。
 * 一行放不下时由提示条按实际宽度从前面省略，不在这里按字数截。
 * 不提供「立即发送」：是否自动发送由设置决定，不想等可以停止录音，停止时立即放进。
 * 提示条上只有「重新说」，丢掉攒着的整段从头说。
 */
internal fun pendingNoticeText(
    preview: VoicePendingPreview,
    speaking: String,
): String = if (speaking.isNotBlank()) joinDictationText(preview.text, speaking) else preview.text
