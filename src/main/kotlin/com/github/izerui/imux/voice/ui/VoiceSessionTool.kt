package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.terminal.HoverShortcut
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ShortcutPosition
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
    /** 设置里「在终端里显示大麦克风按钮」（已含「这个系统支不支持听写」）。 */
    private val hoverButton: () -> Boolean = { true },
    /** 大麦克风按钮的位置（设置里存的，所有终端共用）与保存它的地方。 */
    private val hoverPosition: () -> ShortcutPosition? = { null },
    private val moveHoverButton: (ShortcutPosition?) -> Unit = {},
) : SessionTool, ToolVisibility, HoverShortcut {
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

    override fun shortcutEnabled(): Boolean = hoverButton()

    /** 这个会话正在录音（含启动中、收尾中）时大按钮一直显示，随时点得到「停止」。 */
    override fun shortcutPinned(): Boolean = currentState().inSession

    override fun shortcutPosition(): ShortcutPosition? = hoverPosition()

    override fun moveShortcut(position: ShortcutPosition?) = moveHoverButton(position)

    override fun perform(anchor: JComponent) {
        if (state().enabled) toggle()
    }
}
