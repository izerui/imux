package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeSource
import com.github.izerui.imux.terminal.SessionDecorator
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceSettings
import com.github.izerui.imux.voice.VoiceState
import com.github.izerui.imux.voice.VoiceTarget
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.github.izerui.imux.voice.dictationSupportedOnThisPlatform

/**
 * 语音听写接入会话标签：右上角图标组最前面的麦克风按钮、终端底部正中鼠标进来才出现的大麦克风按钮（两者同一个开关），
 * 加终端底部独立的语音提示条。
 *
 * 同一时刻只有一个会话开着语音：录音状态只显示在那个会话的按钮上，别的会话的按钮显示「开始」，
 * 点它就把语音转过来。按钮的刷新由 [VoiceDictationController] 统一触发（状态变化、开关切换），这里不按标签各自监听。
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
            currentState = { sessionState(VoiceDictationService.getInstance().state, controller.isTarget(file)) },
            enabled = { VoiceSettings.getInstance().state.enabled },
            toggle = { controller.toggle(VoiceTarget(project, file)) },
            // 这个系统不支持听写（Linux）时不放一个点了也用不了的大按钮；右上角的小麦克风照旧，点了会说明原因
            hoverButton = { dictationSupportedOnThisPlatform && VoiceSettings.getInstance().state.hoverButton },
            hoverPosition = { VoiceSettings.getInstance().state.hoverButtonPosition() },
            moveHoverButton = { position -> VoiceSettings.getInstance().update { it.withHoverButtonPosition(position) } },
        )
    }
}

/**
 * 某个会话的按钮该显示的状态：语音开在别的会话上时，这里按空闲显示（点了就转过来）；
 * 原会话正在收尾最后一句时如实显示收尾中（不可点），等它收完再开；
 * 没有会话在录音时，各会话如实显示全局状态（如不可用、出错）。
 */
internal fun sessionState(
    global: VoiceState,
    ownsVoice: Boolean,
): VoiceState = if (global.inSession && global != VoiceState.STOPPING && !ownsVoice) VoiceState.IDLE else global
