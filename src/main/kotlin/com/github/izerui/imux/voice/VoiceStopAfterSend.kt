package com.github.izerui.imux.voice

import java.awt.event.KeyEvent

/**
 * 「发送后停止听写」：消息发出之后要不要停止录音。自动发送与用户手动按回车发送都适用；
 * 只在勾了这一项、且录音仍在进行时才停（用户自己停止录音的收尾不再重复停）。
 */
internal fun shouldStopAfterSend(
    options: VoiceSettingsState,
    state: VoiceState,
): Boolean = options.stopAfterSend && state == VoiceState.RECORDING

/**
 * 记住「听写的文字已填进输入框、还没发出」。用户随后在这个会话里按回车，就是把它发出去了；
 * 输入框里没有听写的文字时按回车（自己打字发送）不算。按一次回车只算一次。
 * 只在 EDT 使用。
 */
internal class VoiceManualSend {
    private var waitingForEnter = false

    /** 听写文字已填进输入框，没有回车。 */
    fun delivered() {
        waitingForEnter = true
    }

    /** 已经自动发出、换了会话或新一轮开始：输入框里不再有等着发的听写文字。 */
    fun reset() {
        waitingForEnter = false
    }

    /** 用户按了回车；返回这一下是否把听写的文字发了出去。 */
    fun enterPressed(): Boolean {
        val sent = waitingForEnter
        waitingForEnter = false
        return sent
    }
}

/** 不带修饰键的回车按下：在各 CLI 里就是发送；Shift、Alt 等加回车是换行或别的操作，不算。 */
internal fun isPlainEnterPress(event: KeyEvent): Boolean =
    event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ENTER && event.modifiersEx == 0
