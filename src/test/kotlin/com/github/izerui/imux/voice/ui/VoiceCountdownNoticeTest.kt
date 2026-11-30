package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.voice.VoicePendingPreview
import org.junit.Assert.assertEquals
import org.junit.Test

/** 待放入期间提示条上的文字：倒计时不写进文字（画成底部的线），又开口时接上正在说的内容。 */
class VoiceCountdownNoticeTest {
    @Test
    fun `没在说话时只显示攒下的整段且不带秒数`() {
        assertEquals("补充一句。", pendingNoticeText(VoicePendingPreview(1f, "补充一句。"), speaking = ""))
    }

    @Test
    fun `倒计时中又开口时显示已攒文字接上正在说的内容`() {
        assertEquals("第一句。再补充", pendingNoticeText(VoicePendingPreview(0.6f, "第一句。"), speaking = "再补充"))
    }

    @Test
    fun `正在说的英文与已攒英文之间补空格`() {
        assertEquals("hello world", pendingNoticeText(VoicePendingPreview(0.5f, "hello"), speaking = "world"))
    }

    @Test
    fun `很长的文字不按字数截短`() {
        val long = "很长的一句话".repeat(20)
        assertEquals(long, pendingNoticeText(VoicePendingPreview(1f, long), speaking = ""))
    }
}
