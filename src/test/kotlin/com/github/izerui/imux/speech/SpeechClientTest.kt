package com.github.izerui.imux.speech

import com.github.izerui.imux.settings.parseSpeed
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechClientTest {
    @Test
    fun `服务地址的几种写法都补全到同一个接口`() {
        val expected = "https://tts.example.com/v1/audio/speech"
        for (input in listOf("https://tts.example.com", "https://tts.example.com/", "https://tts.example.com/v1", " https://tts.example.com/v1/ ", expected)) {
            assertEquals(input, expected, speechUrl(input))
        }
    }

    @Test
    fun `请求体是OpenAI的audio_speech字段`() {
        val body = JsonParser.parseString(speechBody("你好", "zh-CN-XiaoxiaoNeural", 1.2)).asJsonObject
        assertEquals("tts-1", body["model"].asString)
        assertEquals("你好", body["input"].asString)
        assertEquals("zh-CN-XiaoxiaoNeural", body["voice"].asString)
        assertEquals(1.2, body["speed"].asDouble, 0.0)
        assertEquals("mp3", body["response_format"].asString)
    }

    @Test
    fun `错误说明优先取服务端的message，取不到用状态码`() {
        assertEquals("HTTP 401: Invalid API key", errorMessageOf(401, """{"error":{"message":"Invalid API key"}}"""))
        assertEquals("HTTP 502", errorMessageOf(502, "<html>bad gateway</html>"))
    }

    @Test
    fun `插件不内置任何语音服务地址和Key`() {
        val state = SpeechSettingsState()
        assertEquals("默认服务地址必须为空，由用户自己填", "", state.endpoint)
        val sources =
            java.io.File("src/main/kotlin/com/github/izerui/imux/speech").walkTopDown().filter { it.extension == "kt" }
                .map { it.readText() }.toList()
        assertTrue("源码里不能写死 sk- 开头的 Key", sources.none { Regex("\"sk-[A-Za-z0-9]{8,}").containsMatchIn(it) })
    }

    @Test
    fun `语速限制在服务端接受的范围，写错按正常语速`() {
        assertEquals(1.5, parseSpeed("1.5"), 0.0)
        assertEquals(2.0, parseSpeed("9"), 0.0)
        assertEquals(0.5, parseSpeed("0.1"), 0.0)
        assertEquals(1.0, parseSpeed("快"), 0.0)
    }

    @Test
    fun `PCM样本按小端写出`() {
        val bytes = toLittleEndian(shortArrayOf(0x1234, -2), 2)
        assertEquals(listOf(0x34, 0x12, 0xFE, 0xFF), bytes.map { it.toInt() and 0xFF })
    }
}
