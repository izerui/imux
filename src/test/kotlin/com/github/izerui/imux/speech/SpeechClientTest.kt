package com.github.izerui.imux.speech

import com.github.izerui.imux.settings.ui.parseSpeed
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
    fun `默认服务地址与Key不写在源码和仓库里，只在打包时从本机忽略的文件注入`() {
        val sources =
            java.io.File("src").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "xml", "properties") }
                .map { it.path to it.readText() }.toList()
        val keyLike = Regex("sk-[A-Za-z0-9]{20,}")
        assertTrue("源码与资源里不能出现 Key：" + sources.filter { keyLike.containsMatchIn(it.second) }.map { it.first }, sources.none { keyLike.containsMatchIn(it.second) })
        assertEquals("设置的默认地址取自打包注入的值，不在源码里写死", SpeechDefaults.endpoint, SpeechSettingsState().endpoint)
        val ignore = java.io.File(".gitignore").readLines().map(String::trim)
        assertTrue("本机默认值文件必须被 Git 忽略", "speech-defaults.properties" in ignore)
        val build = java.io.File("build.gradle.kts").readText()
        assertTrue("注入产物写在 build/ 下，不落进 src", build.contains("layout.buildDirectory.dir(\"generated/speech-defaults\")"))
    }

    @Test
    fun `自己存的Key优先，没存时默认Key只发给默认服务`() {
        val default = "https://tts.example.com/v1"
        assertEquals("sk-mine", effectiveSpeechKey(" sk-mine ", "https://api.openai.com/v1", default, "sk-default"))
        assertEquals("同一个服务的不同写法都算默认服务", "sk-default", effectiveSpeechKey("", "https://tts.example.com/", default, "sk-default"))
        assertEquals("别家服务不带默认 Key", "", effectiveSpeechKey("", "https://api.openai.com/v1", default, "sk-default"))
        assertEquals("没有注入默认服务时什么都不带", "", effectiveSpeechKey("", "", "", ""))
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

    @Test
    fun `服务回的不是MP3时如实报解码失败而不是悄悄没声音`() {
        val html = "<html><body>gateway</body></html>".toByteArray()
        val failure =
            runCatching { Mp3AudioOut().play(html) { false } }.exceptionOrNull()
        org.junit.Assert.assertTrue("应抛 SpeechFailure，实际：$failure", failure is SpeechFailure)
    }

    @Test
    fun `空内容在已停止时不报错`() {
        Mp3AudioOut().play(ByteArray(0)) { true }
    }
}
