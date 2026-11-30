package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTerminalSinkTest {
    /** 会话用字符串名字代替；记下每次写入落到了哪个会话。 */
    private class FakePutter : VoiceTerminalPutter<String> {
        var selected: String? = "A"
        val results = mutableMapOf<String, VoicePutResult>()
        val calls = mutableListOf<Triple<String, String, Boolean>>()

        override fun currentTarget(): String? = selected

        val closed = mutableSetOf<String>()

        override fun isOpen(target: String): Boolean = target !in closed

        override fun isSelected(target: String): Boolean = target == selected

        override fun put(
            target: String,
            text: String,
            execute: Boolean,
        ): VoicePutResult {
            calls.add(Triple(target, text, execute))
            return results[target] ?: VoicePutResult.SENT
        }
    }

    @Test
    fun `只粘贴文字不按回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter)
        assertEquals(VoiceDeliveryResult.SentToTerminal, sink.deliver("A", "你好", execute = false))
        assertEquals(listOf(Triple("A", "你好", false)), putter.calls)
    }

    @Test
    fun `立即发送时粘贴文字并回车`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter)
        assertEquals(VoiceDeliveryResult.SentToTerminal, sink.deliver("A", "帮我跑一下测试", execute = true))
        assertEquals(listOf(Triple("A", "帮我跑一下测试", true)), putter.calls)
    }

    @Test
    fun `中途切到别的会话后文字仍进开始录音时锁定的会话`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter)
        val locked = sink.currentTarget()
        putter.selected = "B"
        sink.deliver(locked, "这句属于 A", execute = false)
        assertEquals(listOf(Triple("A", "这句属于 A", false)), putter.calls)
        assertFalse("切走后锁定的会话不再算选中", sink.isSelected(locked))
        assertTrue(sink.isSelected("B"))
    }

    @Test
    fun `锁定的会话已关闭时如实报告失败且不改投当前会话`() {
        val putter = FakePutter().apply { results["A"] = VoicePutResult.NO_TERMINAL }
        val sink = VoiceTerminalSink(putter)
        putter.selected = "B"
        assertEquals(VoiceDeliveryResult.NoTerminal, sink.deliver("A", "别丢字", execute = false))
        assertEquals(listOf(Triple("A", "别丢字", false)), putter.calls)
    }

    @Test
    fun `没有锁定会话时不写任何终端`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter)
        assertEquals(VoiceDeliveryResult.NoTerminal, sink.deliver(null, "无处可去", execute = true))
        assertTrue(putter.calls.isEmpty())
        assertFalse(sink.isSelected(null))
    }

    @Test
    fun `括号粘贴未就绪时如实报告失败`() {
        val putter = FakePutter().apply { results["A"] = VoicePutResult.NOT_READY }
        val sink = VoiceTerminalSink(putter)
        assertEquals(VoiceDeliveryResult.NotReady, sink.deliver("A", "准备好了吗", execute = false))
    }

    @Test
    fun `会话关掉后判定为不在且没有会话时也判定为不在`() {
        val putter = FakePutter()
        val sink = VoiceTerminalSink(putter)
        assertTrue(sink.isOpen("A"))
        putter.closed += "A"
        assertFalse(sink.isOpen("A"))
        assertFalse(sink.isOpen(null))
    }
}
