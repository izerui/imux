package com.github.izerui.imux.voice.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 待发送提示条的文案：文字预览在前，括号倒计时在末尾；长文字只留末尾、前面补省略号。 */
class VoiceCountdownNoticeTest {
    @Test
    fun `倒计时在文字后面`() {
        assertEquals("补充一句。（3 秒后发送）", countdownNoticeText("补充一句。", "（3 秒后发送）"))
    }

    @Test
    fun `超长文字只留末尾并补省略号`() {
        val text = "第一句。" + "很长的一句话".repeat(10)
        val notice = countdownNoticeText(text, "（2 秒后发送）", tailChars = 5)

        assertEquals("…长的一句话（2 秒后发送）", notice)
    }

    @Test
    fun `没有待放入文字时只显示倒计时`() {
        assertEquals("（1 秒后发送）", countdownNoticeText("", "（1 秒后发送）"))
    }
}
