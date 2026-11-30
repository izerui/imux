package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTerminalSinkTest {
    private class FakePutter : VoiceTerminalPutter {
        val calls = mutableListOf<Pair<String, Boolean>>()
        var nextResult: VoicePutResult = VoicePutResult.SENT

        override fun put(text: String, execute: Boolean): VoicePutResult {
            calls.add(text to execute)
            return nextResult
        }

        override fun hasActiveTerminal(): Boolean = nextResult != VoicePutResult.NO_TERMINAL
    }

    @Test
    fun `运行中终端默认只粘贴文字不按回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter = putter)
        val result = sink.deliver("你好", execute = false)
        assertEquals(VoiceDeliveryResult.SentToTerminal, result)
        assertEquals(listOf("你好" to false), putter.calls)
    }

    @Test
    fun `立即发送时粘贴文字并回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter = putter)
        val result = sink.deliver("帮我跑一下测试", execute = true)
        assertEquals(VoiceDeliveryResult.SentToTerminal, result)
        assertEquals(listOf("帮我跑一下测试" to true), putter.calls)
    }

    @Test
    fun `没有活动终端时如实报告失败且不写别处`() {
        val putter = FakePutter().apply { nextResult = VoicePutResult.NO_TERMINAL }
        val sink = VoiceTerminalSink(putter = putter)
        assertEquals(VoiceDeliveryResult.NoTerminal, sink.deliver("别丢字", execute = false))
        assertEquals(listOf("别丢字" to false), putter.calls)
    }

    @Test
    fun `括号粘贴未就绪时如实报告失败且不写别处`() {
        val putter = FakePutter().apply { nextResult = VoicePutResult.NOT_READY }
        val sink = VoiceTerminalSink(putter = putter)
        assertEquals(VoiceDeliveryResult.NotReady, sink.deliver("准备好了吗", execute = false))
        assertEquals(listOf("准备好了吗" to false), putter.calls)
    }
}
