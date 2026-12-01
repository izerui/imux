package com.github.izerui.imux.speech

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置里的「启用朗读」决定喇叭显不显示。改了之后必须立刻让图标组刷新，
 * 不能只靠「正在朗读的会话被关掉」那一次发布——没在朗读时那条路不发布任何东西，喇叭会一直留着。
 */
class SpeechSettingsRefreshSourceTest {
    @Test
    fun `总开关一变就刷新所有会话的图标组，无论有没有会话在朗读`() {
        val code = SourceCode("src/main/kotlin/com/github/izerui/imux/speech/SpeechService.kt").normalized
        val listener = code.substringAfter("private val settingsListener").substringBefore("init {")
        assertTrue("总开关变化时要比较前后值", listener.contains("state.enabled != featureWasEnabled"))
        assertTrue("关掉时停止朗读", listener.contains("if (!state.enabled) disable()"))
        assertTrue("开、关都要刷新图标组", listener.contains("SessionDecorations.changed()"))
    }
}
