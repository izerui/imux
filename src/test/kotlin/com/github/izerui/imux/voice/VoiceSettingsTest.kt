package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSettingsTest {
    @Test
    fun `默认状态开启听写且每句自动发送`() {
        val s = VoiceSettingsState()
        assertTrue(s.enabled)
        assertTrue(s.autoSubmit)
        assertEquals(3, s.autoSubmitDelaySeconds)
        assertFalse("默认发送后继续聆听", s.stopAfterSend)
    }

    @Test
    fun `发送后停止听写的设置能保存`() {
        val store = VoiceSettings()
        store.update { it.copy(stopAfterSend = true) }
        assertTrue(store.state.stopAfterSend)
    }

    @Test
    fun `update 后开关与路径等字段被保留`() {
        val store = VoiceSettings()
        store.update {
            it.copy(
                enabled = false,
                nodePath = "/custom/node",
                sogouAppPath = "/custom/Sogou.app",
                autoSubmit = false,
                lastWorkingVersion = "1.0.12",
            )
        }
        val s = store.state
        assertFalse(s.enabled)
        assertEquals("/custom/node", s.nodePath)
        assertEquals("/custom/Sogou.app", s.sogouAppPath)
        assertFalse(s.autoSubmit)
        assertEquals("1.0.12", s.lastWorkingVersion)
    }

    @Test
    fun `多次 update 字段累积不回退`() {
        val store = VoiceSettings()
        store.update { it.copy(nodePath = "/a/node") }
        store.update { it.copy(autoSubmit = false) }
        assertEquals("/a/node", store.state.nodePath)
        assertFalse(store.state.autoSubmit)
    }
}
