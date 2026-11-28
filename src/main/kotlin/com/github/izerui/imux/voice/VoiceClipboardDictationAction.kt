package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/**
 * 剪贴板听写：本轮识别结果不进终端，改写入剪贴板，用于 Claude 桌面 App 等
 * imux 管不到的输入框；停止与错误处理与普通听写共用同一服务。
 */
class VoiceClipboardDictationAction : AnAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        VoiceDictationController.getInstance().toggle(clipboardMode = true)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = VoiceSettings.getInstance().state.enabled
        e.presentation.icon = AllIcons.Actions.MenuPaste
        e.presentation.text = ImuxBundle.message("voice.action.clipboard")
    }
}
