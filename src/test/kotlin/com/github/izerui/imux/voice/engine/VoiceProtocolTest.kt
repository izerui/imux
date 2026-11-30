package com.github.izerui.imux.voice.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceProtocolTest {
    @Test
    fun `解析 ready started complete 三种无字段事件`() {
        assertEquals(VoiceEvent.Ready, VoiceProtocol.parseEvent("""{"type":"ready"}"""))
        assertEquals(VoiceEvent.Started, VoiceProtocol.parseEvent("""{"type":"started"}"""))
        assertEquals(VoiceEvent.Complete, VoiceProtocol.parseEvent("""{"type":"complete"}"""))
    }

    @Test
    fun `旧版桥脚本的音量事件被忽略而不是报错`() {
        assertNull(VoiceProtocol.parseEvent("""{"type":"volume","value":0.42}"""))
    }

    @Test
    fun `解析临时结果与最终结果`() {
        assertEquals(VoiceEvent.Temp("今天"), VoiceProtocol.parseEvent("""{"type":"temp","text":"今天"}"""))
        assertEquals(VoiceEvent.Final("今天天气不错。"), VoiceProtocol.parseEvent("""{"type":"final","text":"今天天气不错。"}"""))
    }

    @Test
    fun `最终结果空文本返回 null 不产生事件`() {
        assertNull(VoiceProtocol.parseEvent("""{"type":"final","text":""}"""))
        assertNull(VoiceProtocol.parseEvent("""{"type":"temp","text":""}"""))
    }

    @Test
    fun `错误事件的码与消息都被保留且数字码转成字符串`() {
        val stringCode = VoiceProtocol.parseEvent("""{"type":"error","code":"MIC_PERMISSION_DENIED","message":"没有麦克风权限"}""")
        assertEquals(VoiceEvent.Error("MIC_PERMISSION_DENIED", "没有麦克风权限"), stringCode)
        val numericCode = VoiceProtocol.parseEvent("""{"type":"error","code":-1,"message":"bad"}""")
        assertEquals(VoiceEvent.Error("-1", "bad"), numericCode)
    }

    @Test
    fun `坏 JSON 与未知 type 都返回 null 而不是抛异常`() {
        assertNull(VoiceProtocol.parseEvent("not json"))
        assertNull(VoiceProtocol.parseEvent("""{"type":"something_else"}"""))
        assertNull(VoiceProtocol.parseEvent(""))
    }

    @Test
    fun `空值临时结果不会打断后续正常事件`() {
        assertNull(VoiceProtocol.parseEvent("""{"type":"temp","text":null}"""))
        assertEquals(VoiceEvent.Final("完整结果"), VoiceProtocol.parseEvent("""{"type":"final","text":"完整结果"}"""))
    }

    @Test
    fun `对象类型事件名称不会抛异常`() {
        assertNull(VoiceProtocol.parseEvent("""{"type":{}}"""))
    }

    @Test
    fun `命令序列化为桥脚本能识别的 JSON 行`() {
        assertEquals("""{"type":"start"}""", VoiceCommand.START.toLine())
        assertEquals("""{"type":"stop"}""", VoiceCommand.STOP.toLine())
        assertEquals("""{"type":"cancel"}""", VoiceCommand.CANCEL.toLine())
        assertEquals("""{"type":"shutdown"}""", VoiceCommand.SHUTDOWN.toLine())
    }

}
