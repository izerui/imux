package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinuousDictationMenuTest {
    @Test
    fun `从关闭模式开启时先启用持续设置再启动所选会话`() {
        val settings = VoiceSettings()
        val started = mutableListOf<String>()
        val result = changeContinuousDictationFromMenu(
            settings, target = { "clicked-session" }, state = { VoiceState.IDLE },
            startRecording = {
                assertFalse("启动时已采用持续听写", settings.state.stopAfterSend)
                started += it
            },
        )
        assertEquals(ContinuousDictationMenuResult.ENABLED, result)
        assertEquals(listOf("clicked-session"), started)
        assertTrue("不改变自动发送", settings.state.autoSubmit)
    }

    @Test
    fun `总开关关闭时不解析会话不启动也不改持续设置`() {
        val settings = VoiceSettings().apply { update { it.copy(enabled = false) } }
        val before = settings.state
        val result = changeContinuousDictationFromMenu<String>(
            settings, target = { error("不应解析会话") }, state = { error("不应读取引擎") },
            startRecording = { error("不应启动录音") },
        )
        assertEquals(ContinuousDictationMenuResult.FEATURE_DISABLED, result)
        assertEquals(before, settings.state)
    }

    @Test
    fun `所点标签已关闭时不改变模式不启动其它会话`() {
        val settings = VoiceSettings()
        val before = settings.state
        val result = changeContinuousDictationFromMenu<String>(
            settings, target = { null }, state = { error("不应读取引擎") },
            startRecording = { error("不应启动其它会话") },
        )
        assertEquals(ContinuousDictationMenuResult.NO_SESSION, result)
        assertEquals(before, settings.state)
    }

    @Test
    fun `录音正在收尾时不转移目标也不开启模式`() {
        val settings = VoiceSettings()
        val before = settings.state
        val result = changeContinuousDictationFromMenu(
            settings, target = { "next-session" }, state = { VoiceState.STOPPING },
            startRecording = { error("不应抢走收尾录音") },
        )
        assertEquals(ContinuousDictationMenuResult.STOPPING, result)
        assertEquals(before, settings.state)
    }

    @Test
    fun `启动中和录音中各自进入只启不停的入口`() {
        for (state in listOf(VoiceState.STARTING, VoiceState.RECORDING)) {
            val settings = VoiceSettings()
            val started = mutableListOf<String>()
            assertEquals(state.name, ContinuousDictationMenuResult.ENABLED, changeContinuousDictationFromMenu(
                settings, target = { "clicked-session" }, state = { state }, startRecording = started::add,
            ))
            assertEquals(state.name, listOf("clicked-session"), started)
            assertFalse(state.name, settings.state.stopAfterSend)
        }
    }

    @Test
    fun `引擎不可用或失败后重新开启模式可再次尝试启动`() {
        for (state in listOf(VoiceState.UNAVAILABLE, VoiceState.ERROR)) {
            val settings = VoiceSettings()
            val started = mutableListOf<String>()
            assertEquals(state.name, ContinuousDictationMenuResult.ENABLED, changeContinuousDictationFromMenu(
                settings, target = { "retry-session" }, state = { state }, startRecording = started::add,
            ))
            assertEquals(state.name, listOf("retry-session"), started)
        }
    }

    @Test
    fun `关闭模式只恢复发送后停止且不会立即操作录音`() {
        val settings = VoiceSettings().apply { update { it.copy(stopAfterSend = false, autoSubmit = false) } }
        val result = changeContinuousDictationFromMenu<String>(
            settings, target = { error("关闭不依赖标签是否还在") }, state = { error("关闭模式不操作引擎") },
            startRecording = { error("关闭不能启动录音") },
        )
        assertEquals(ContinuousDictationMenuResult.DISABLED, result)
        assertTrue(settings.state.stopAfterSend)
        assertFalse(settings.state.autoSubmit)
    }

    @Test
    fun `总开关关闭后仍可取消已开启的持续模式`() {
        val settings = VoiceSettings().apply { update { it.copy(enabled = false, stopAfterSend = false) } }
        val result = changeContinuousDictationFromMenu<String>(
            settings, target = { error("关闭模式不解析目标") }, state = { error("关闭模式不操作引擎") },
            startRecording = { error("关闭不能启动录音") },
        )
        assertEquals(ContinuousDictationMenuResult.DISABLED, result)
        assertTrue(settings.state.stopAfterSend)
        assertFalse(settings.state.enabled)
    }
}
