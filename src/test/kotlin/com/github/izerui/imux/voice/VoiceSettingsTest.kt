package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSettingsTest {
    @Test
    fun `默认状态开启听写且不自动发送`() {
        val s = VoiceSettingsState()
        assertTrue(s.enabled)
        assertFalse(s.autoSubmit)
    }

    @Test
    fun `update 后开关与路径等字段被保留`() {
        val store = VoiceSettings()
        store.update {
            it.copy(
                enabled = false,
                nodePath = "/custom/node",
                sogouAppPath = "/custom/Sogou.app",
                autoSubmit = true,
                lastWorkingVersion = "1.0.12",
            )
        }
        val s = store.state
        assertFalse(s.enabled)
        assertEquals("/custom/node", s.nodePath)
        assertEquals("/custom/Sogou.app", s.sogouAppPath)
        assertTrue(s.autoSubmit)
        assertEquals("1.0.12", s.lastWorkingVersion)
    }

    @Test
    fun `多次 update 字段累积不回退`() {
        val store = VoiceSettings()
        store.update { it.copy(nodePath = "/a/node") }
        store.update { it.copy(autoSubmit = true) }
        assertEquals("/a/node", store.state.nodePath)
        assertTrue(store.state.autoSubmit)
    }
}
