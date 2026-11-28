package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTerminalSinkTest {
    private class FakePutter : VoiceTerminalPutter {
        val calls = mutableListOf<Pair<String, Boolean>>()
        var nextResult: VoicePutResult = VoicePutResult.SENT

        override fun put(text: String, execute: Boolean): VoicePutResult {
            calls.add(text to execute)
            return nextResult
        }
    }

    @Test
    fun `运行中终端默认只粘贴文字不按回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter = putter, toClipboard = { throw AssertionError("不应写剪贴板") })
        val result = sink.deliver("你好", autoSubmit = false, clipboardMode = false)
        assertEquals(VoiceDeliveryResult.SentToTerminal, result)
        assertEquals(listOf("你好" to false), putter.calls)
    }

    @Test
    fun `开启自动发送时粘贴文字并回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter = putter, toClipboard = {})
        val result = sink.deliver("帮我跑一下测试", autoSubmit = true, clipboardMode = false)
        assertEquals(VoiceDeliveryResult.SentToTerminal, result)
        assertEquals(listOf("帮我跑一下测试" to true), putter.calls)
    }

    @Test
    fun `剪贴板模式直接写剪贴板不碰终端`() {
        val putter = FakePutter()
        val copied = mutableListOf<String>()
        val sink = VoiceTerminalSink(putter = putter, toClipboard = { copied.add(it) })
        val result = sink.deliver("外面用", autoSubmit = false, clipboardMode = true)
        assertTrue(result is VoiceDeliveryResult.CopiedToClipboard)
        assertEquals(listOf("外面用"), copied)
        assertTrue(putter.calls.isEmpty())
    }

    @Test
    fun `没有活动终端时文字进剪贴板且不丢失`() {
        val putter = FakePutter().apply { nextResult = VoicePutResult.NO_TERMINAL }
        val copied = mutableListOf<String>()
        val sink = VoiceTerminalSink(putter = putter, toClipboard = { copied.add(it) })
        val result = sink.deliver("别丢字", autoSubmit = false, clipboardMode = false)
        assertTrue(result is VoiceDeliveryResult.CopiedToClipboard)
        assertTrue((result as VoiceDeliveryResult.CopiedToClipboard).reason.contains("终端"))
        assertEquals(listOf("别丢字"), copied)
    }

    @Test
    fun `括号粘贴未就绪导致发送失败时文字进剪贴板`() {
        val putter = FakePutter().apply { nextResult = VoicePutResult.NOT_READY }
        val copied = mutableListOf<String>()
        val sink = VoiceTerminalSink(putter = putter, toClipboard = { copied.add(it) })
        val result = sink.deliver("准备好了吗", autoSubmit = false, clipboardMode = false)
        assertTrue(result is VoiceDeliveryResult.CopiedToClipboard)
        assertEquals(listOf("准备好了吗"), copied)
    }
}
