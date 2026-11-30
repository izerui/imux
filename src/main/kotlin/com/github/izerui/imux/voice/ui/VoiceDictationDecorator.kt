package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeSource
import com.github.izerui.imux.terminal.SessionDecorator
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceSettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project

/**
 * 语音听写接入会话标签：右上角图标组最前面的麦克风按钮，加终端底部独立的语音提示条。
 *
 * 按钮的刷新由 [VoiceDictationController] 统一触发（状态变化、开关切换），这里不按标签各自监听。
 */
class VoiceDictationDecorator : SessionDecorator {
    override val noticeSource = NoticeSource.VOICE

    override val leading = true

    override fun isPhoneConnected(
        project: Project,
        tabId: String,
    ): Boolean = false

    override fun createTool(
        project: Project,
        file: AgentTerminalVirtualFile,
        parent: Disposable,
        notices: NoticeSink,
    ): SessionTool {
        val controller = VoiceDictationController.getInstance()
        VoiceTerminalNotice(project, file, parent, notices, controller)
        return VoiceSessionTool(
            currentState = { VoiceDictationService.getInstance().state },
            enabled = { VoiceSettings.getInstance().state.enabled },
            toggle = controller::toggle,
        )
    }
}
