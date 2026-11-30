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
 * 语音听写：空闲点一下开始说话，录音中点一下停止。识别文字进当前活动终端输入行；
 * 自动发送开关在设置中。入口与具体终端标签无关，故不挂终端右键菜单。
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
                inSession -> AllIcons.Actions.Suspend
                state == VoiceState.UNAVAILABLE -> AllIcons.CodeWithMe.CwmMicOff
                else -> AllIcons.CodeWithMe.CwmMicOn
            }
        e.presentation.text = ImuxBundle.message(if (inSession) "voice.action.stop" else "voice.action.start")
    }
}
