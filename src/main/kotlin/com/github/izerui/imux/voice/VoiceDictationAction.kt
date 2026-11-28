package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/**
 * 语音听写：空闲点一下开始说话，录音中点一下停止。识别文字进当前活动终端输入行；
 * 自动发送开关在设置中。入口与具体终端标签无关，故不挂终端右键菜单。
 */
class VoiceDictationAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        VoiceDictationController.getInstance().toggle(clipboardMode = false)
    }

    override fun update(e: AnActionEvent) {
        val controller = runCatching { VoiceDictationController.getInstance() }.getOrNull()
        val state = controller?.state
        val recording =
            state == VoiceState.RECORDING ||
                state == VoiceState.STARTING ||
                state == VoiceState.STOPPING
        e.presentation.isEnabled = VoiceSettings.getInstance().state.enabled
        e.presentation.icon =
            when {
                state == VoiceState.UNAVAILABLE -> AllIcons.CodeWithMe.CwmMicOff
                recording -> AllIcons.Actions.Suspend
                else -> AllIcons.CodeWithMe.CwmMicOn
            }
        e.presentation.text =
            ImuxBundle.message(if (recording) "voice.action.stop" else "voice.action.start")
    }
}
