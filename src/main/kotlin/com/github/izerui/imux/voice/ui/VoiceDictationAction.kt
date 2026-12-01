package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceSettings
import com.github.izerui.imux.voice.VoiceState
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware

/**
 * 语音听写的快捷键，是总开关：空闲时在当前选中的会话开启，录音中按下直接停止（不管当前在哪个标签）。
 * 识别文字只进开着语音的会话；自动发送开关在设置中。不挂终端右键菜单，会话上的开关是右上角麦克风按钮。
 *
 * 功能关闭后动作不可用；但本轮录音还没结束时仍可用来停止，开了一定关得掉。
 */
class VoiceDictationAction :
    AnAction(),
    DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        VoiceDictationController.getInstance().toggle()
    }

    override fun update(e: AnActionEvent) {
        val state = VoiceDictationService.getInstance().state
        val inSession = state.inSession
        e.presentation.isEnabled = inSession || VoiceSettings.getInstance().state.enabled
        e.presentation.icon =
            when {
                inSession -> com.github.izerui.imux.icons.AgentIcons.micActive
                state == VoiceState.UNAVAILABLE -> AllIcons.CodeWithMe.CwmMicOff
                else -> AllIcons.CodeWithMe.CwmMicOn
            }
        e.presentation.text = ImuxBundle.message(if (inSession) "voice.action.stop" else "voice.action.start")
    }
}
