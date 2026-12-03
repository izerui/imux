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

    /**
     * 读取协程是协作式取消：停止的一刻它可能还在读，之后它的入队必须作废，否则关掉后还念一段、换会话时先念原会话。
     * 关掉的一方先作废代次再清队列，入队在队列锁里核对代次。
     */
    @Test
    fun `停止读取先作废代次再清队列，入队在锁里核对代次`() {
        val code = SourceCode("src/main/kotlin/com/github/izerui/imux/speech/SpeechService.kt").normalized
        val stop = code.substringAfter("private fun stopReading()").substringBefore("private suspend fun read(")
        assertTrue("先作废代次", stop.indexOf("readerToken++") in 0 until stop.indexOf("player.clear(forget = true)"))
        val run = code.substringAfter("private fun run(").substringBefore("private fun placeholders()")
        assertTrue("过期的读取不执行任何命令", run.contains("if (token != readerToken) return"))
        assertTrue("入队在锁里再核对", run.contains("player.enqueue(SpeechChunker.split(clean)) { token == readerToken && !heldForUser }"))
        val dispose = code.substringAfter("override fun dispose()").substringBefore("companion object")
        assertTrue("释放时停掉读取并释放订阅", dispose.contains("stopReading()"))
    }
}
