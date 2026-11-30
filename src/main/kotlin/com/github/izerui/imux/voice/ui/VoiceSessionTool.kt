package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ToolState
import com.github.izerui.imux.terminal.ToolVisibility
import com.intellij.icons.AllIcons
import javax.swing.JComponent

/** 复用终端右上角按钮组，点击与 Keymap 动作走同一个听写入口。 */
internal class VoiceSessionTool(
    private val currentState: () -> VoiceState,
    private val enabled: () -> Boolean,
    private val toggle: () -> Unit,
    private val text: (String) -> String = { ImuxBundle.message(it) },
) : SessionTool, ToolVisibility {
    /** 功能关闭时不占位；录音相关状态下始终显示，保证用户能停止。 */
    override fun visible(): Boolean {
        val active =
            when (currentState()) {
                VoiceState.STARTING, VoiceState.RECORDING, VoiceState.STOPPING -> true
                else -> enabled()
            }
        return active
    }

    override fun state(): ToolState {
        val state = currentState()
        val active = state == VoiceState.STARTING || state == VoiceState.RECORDING
        val key = when (state) {
            VoiceState.STARTING -> "voice.notice.starting"
            VoiceState.STOPPING -> "voice.notice.recognizing"
            VoiceState.RECORDING -> "voice.action.stop"
            else -> "voice.action.start"
        }
        return ToolState(
            icon = if (active) AllIcons.Actions.Suspend else AllIcons.CodeWithMe.CwmMicOn,
            title = text(key),
            description = text(if (active) "voice.action.stop" else "voice.action.start.description"),
            // 状态文字放在底部与悬停说明中；按钮始终只占一个图标位置。
            enabled = state != VoiceState.STOPPING && (active || enabled()),
        )
    }

    override fun perform(anchor: JComponent) {
        if (state().enabled) toggle()
    }
}
