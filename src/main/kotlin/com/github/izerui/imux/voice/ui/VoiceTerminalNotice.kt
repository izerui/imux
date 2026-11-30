package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeAction
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeTone
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceEventSink
import com.github.izerui.imux.voice.VoicePendingListener
import com.github.izerui.imux.voice.VoicePendingPreview
import com.github.izerui.imux.voice.VoiceState
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer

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
        controller.addPendingListener(this)
        project.messageBus.connect(parent).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.oldFile === file || event.newFile === file) render()
                }
            },
        )
        Disposer.register(parent) {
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

    override fun onTemp(text: String) =
        onEdt {
            tempText = text
            render()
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
                    actions = listOf(NoticeAction(ImuxBundle.message("voice.notice.retry")) { controller.toggle() }),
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
            return notice(
                countdownNoticeText(preview.text, ImuxBundle.message("voice.notice.countdown", preview.remainingSeconds)),
                actions = listOf(NoticeAction(ImuxBundle.message("voice.notice.send.now")) { controller.flushPending() }),
            )
        }
        return when (state) {
            VoiceState.STARTING -> notice(ImuxBundle.message("voice.notice.starting"))
            VoiceState.RECORDING -> notice(tempText.ifEmpty { ImuxBundle.message("voice.notice.listening") })
            VoiceState.STOPPING -> notice(ImuxBundle.message("voice.notice.recognizing"))
            VoiceState.IDLE, VoiceState.UNAVAILABLE, VoiceState.ERROR -> null
        }
    }

    private fun notice(
        text: String,
        actions: List<NoticeAction> = emptyList(),
    ) = Notice(
        key = NOTICE_KEY,
        tone = NoticeTone.INFO,
        text = text,
        icon = AllIcons.CodeWithMe.CwmMicOn,
        actions = actions,
        closable = false,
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
 * 待放入文字时的提示条文案：先显示待放入的文字预览，末尾接括号倒计时，例如「补充一句。（3 秒后发送）」。
 * 提示条只有一行，预览只留最近 [tailChars] 个字符、前面补省略号，避免长文字把末尾的倒计时挤出去；
 * 完整文字留在插件里，放进输入框时一字不少。
 */
internal fun countdownNoticeText(
    text: String,
    countdown: String,
    tailChars: Int = 30,
): String {
    val body = if (text.length > tailChars) "…" + text.takeLast(tailChars) else text
    return body + countdown
}
