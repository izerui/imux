package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeAction
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeSource
import com.github.izerui.imux.terminal.NoticeTone
import com.github.izerui.imux.terminal.SessionDecorations
import com.github.izerui.imux.terminal.SessionDecorator
import com.github.izerui.imux.terminal.SessionTool
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer

/**
 * 语音听写在终端顶部提示条上的状态显示。不新建浮层：录音状态、临时识别文字、
 * 错误重试都走终端既有的 NoticeSink，天然继承「原生查找框打开时隐藏」的约定。
 *
 * 听写是全局的、只作用于当前活动终端：每个终端标签订阅一次，只在自己被选中时显示。
 */
class VoiceDictationDecorator : SessionDecorator {
    override val noticeSource = NoticeSource.VOICE

    override fun isPhoneConnected(
        project: Project,
        tabId: String,
    ): Boolean = false

    override fun createTool(
        project: Project,
        file: AgentTerminalVirtualFile,
        parent: Disposable,
        notices: NoticeSink,
    ): SessionTool? {
        // 总开关切换后让所有终端的图标组重新计算可见性，按钮在关闭时不占位。
        val settings = VoiceSettings.getInstance()
        val settingsListener: (VoiceSettingsState) -> Unit = { SessionDecorations.changed() }
        settings.addListener(settingsListener)
        Disposer.register(parent) { settings.removeListener(settingsListener) }

        VoiceTerminalNotice(project, file, parent, notices)
        return VoiceSessionTool(
            currentState = { VoiceDictationService.getInstance().state },
            enabled = { settings.state.enabled },
            toggle = { VoiceDictationController.getInstance().toggle(clipboardMode = false) },
        )
    }
}

private class VoiceTerminalNotice(
    private val project: Project,
    private val file: AgentTerminalVirtualFile,
    parent: Disposable,
    private val notices: NoticeSink,
) : VoiceEventSink {
    private val service = VoiceDictationService.getInstance()
    private var tempText = ""

    init {
        service.addSink(this)
        Disposer.register(parent) { service.removeSink(this) }
        render(service.state)
    }

    override fun onState(state: VoiceState) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            if (state == VoiceState.IDLE) tempText = ""
            render(state)
        }
    }

    override fun onTemp(text: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            tempText = text
            if (service.state == VoiceState.RECORDING) render(VoiceState.RECORDING)
        }
    }

    override fun onVolume(value: Double) = Unit

    override fun onFinal(text: String) {
        // 连续识别：出了一句后继续聆听，临时文字清空，条仍在。
        ApplicationManager.getApplication().invokeLater {
            tempText = ""
            if (!project.isDisposed && service.state == VoiceState.RECORDING) render(VoiceState.RECORDING)
        }
    }

    override fun onError(message: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !isSelected()) return@invokeLater
            notices.flash(
                Notice(
                    key = "voice:error",
                    tone = NoticeTone.WARNING,
                    text = message,
                    icon = AllIcons.General.Warning,
                    actions = listOf(
                        NoticeAction(ImuxBundle.message("voice.notice.retry")) {
                            VoiceDictationController.getInstance().toggle(clipboardMode = false)
                        },
                    ),
                ),
            )
        }
    }

    private fun render(state: VoiceState) {
        if (!isSelected()) {
            notices.persistent(null)
            return
        }
        notices.persistent(
            when (state) {
                VoiceState.STARTING -> listeningNotice("voice.notice.starting")
                VoiceState.RECORDING ->
                    Notice(
                        key = NOTICE_KEY,
                        tone = NoticeTone.INFO,
                        text = tempText.ifEmpty { ImuxBundle.message("voice.notice.listening") },
                        icon = AllIcons.CodeWithMe.CwmMicOn,
                        closable = false,
                    )
                VoiceState.STOPPING -> listeningNotice("voice.notice.recognizing")
                VoiceState.IDLE, VoiceState.UNAVAILABLE, VoiceState.ERROR -> null
            },
        )
    }

    private fun listeningNotice(textKey: String) =
        Notice(
            key = NOTICE_KEY,
            tone = NoticeTone.INFO,
            text = ImuxBundle.message(textKey),
            icon = AllIcons.CodeWithMe.CwmMicOn,
            closable = false,
        )

    private fun isSelected(): Boolean =
        !project.isDisposed &&
            FileEditorManager.getInstance(project).selectedFiles.any { it === file }

    companion object {
        private const val NOTICE_KEY = "voice:dictation"
    }
}
