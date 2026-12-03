package com.github.izerui.imux.voice.ui

import com.intellij.terminal.frontend.view.TerminalAllowedActionsProvider

/** 按动作 ID 放行当前 Keymap 的听写快捷键，避免被终端的 Override IDE shortcuts 拦截。 */
class VoiceTerminalAllowedActionsProvider : TerminalAllowedActionsProvider {
    override fun getActionIds(): List<String> = listOf("imux.VoiceDictation")
}
