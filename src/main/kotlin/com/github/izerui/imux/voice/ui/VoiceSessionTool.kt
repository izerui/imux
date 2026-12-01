package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.terminal.NoticeTone
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ToolState
import com.github.izerui.imux.terminal.ToolVisibility
import com.github.izerui.imux.voice.VoiceState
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
    override fun visible(): Boolean = currentState().inSession || enabled()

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
            // 录音中把麦克风染红，不换成停止方块：朗读的喇叭开着时也是同样的红，两个并排也认得出
            icon = if (active) AgentIcons.micActive else AllIcons.CodeWithMe.CwmMicOn,
            // 录音中加红框，与结对等按钮「开着就有框」一致
            tone = if (active) NoticeTone.LIVE else null,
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
