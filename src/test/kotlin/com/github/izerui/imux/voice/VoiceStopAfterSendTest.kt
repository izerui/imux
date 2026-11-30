package com.github.izerui.imux.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.JPanel

/** 「发送后停止听写」：自动发送与手动按回车发送都适用。 */
class VoiceStopAfterSendTest {
    private val stopAfterSend = VoiceSettingsState(stopAfterSend = true)

    @Test
    fun `勾了发送后停止且录音中发出时停止录音`() {
        assertTrue(shouldStopAfterSend(stopAfterSend, VoiceState.RECORDING))
    }

    @Test
    fun `关掉自动发送时手动发送同样按这一项停止`() {
        assertTrue(shouldStopAfterSend(stopAfterSend.copy(autoSubmit = false), VoiceState.RECORDING))
    }

    @Test
    fun `没勾发送后停止时发出后继续聆听`() {
        assertFalse(shouldStopAfterSend(stopAfterSend.copy(stopAfterSend = false), VoiceState.RECORDING))
    }

    @Test
    fun `用户自己停止录音时不再重复停`() {
        assertFalse(shouldStopAfterSend(stopAfterSend, VoiceState.STOPPING))
        assertFalse(shouldStopAfterSend(stopAfterSend, VoiceState.IDLE))
    }

    @Test
    fun `听写文字填进输入框后按回车算发送且只算一次`() {
        val watch = VoiceManualSend()
        watch.delivered()
        assertTrue(watch.enterPressed())
        assertFalse("同一段文字的第二次回车不再算", watch.enterPressed())
    }

    @Test
    fun `输入框里没有听写文字时按回车不算发送`() {
        assertFalse(VoiceManualSend().enterPressed())
    }

    @Test
    fun `自动发出或换会话后按回车不算发送`() {
        val watch = VoiceManualSend()
        watch.delivered()
        watch.reset()
        assertFalse(watch.enterPressed())
    }

    private fun key(id: Int, code: Int, modifiers: Int = 0) =
        KeyEvent(JPanel(), id, 0L, modifiers, code, KeyEvent.CHAR_UNDEFINED)

    @Test
    fun `只有不带修饰键的回车按下才算发送`() {
        assertTrue(isPlainEnterPress(key(KeyEvent.KEY_PRESSED, KeyEvent.VK_ENTER)))
        assertFalse("Shift+回车是换行", isPlainEnterPress(key(KeyEvent.KEY_PRESSED, KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK)))
        assertFalse("松开不算", isPlainEnterPress(key(KeyEvent.KEY_RELEASED, KeyEvent.VK_ENTER)))
        assertFalse("别的键不算", isPlainEnterPress(key(KeyEvent.KEY_PRESSED, KeyEvent.VK_A)))
    }
}
