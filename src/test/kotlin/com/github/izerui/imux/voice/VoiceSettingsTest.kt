package com.github.izerui.imux.voice

import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.SkipDefaultValuesSerializationFilters
import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceSettingsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `发送后停止听写写入配置后能由新实例读回`() {
        val original = VoiceSettings()
        original.update { it.copy(stopAfterSend = true) }
        val xml = XmlSerializer.serialize(original.state, SkipDefaultValuesSerializationFilters(VoiceSettingsState()))
        assertTrue(XmlSerializer.deserialize(xml, VoiceSettingsState::class.java).stopAfterSend)
        val restored = reload(original)

        assertTrue("重新加载配置必须保留发送后停止听写", restored.state.stopAfterSend)
        assertTrue(shouldStopAfterSend(restored.state, VoiceState.RECORDING))
    }

    @Test
    fun `非默认听写设置经配置文件往返后保持原值`() {
        val original = VoiceSettings()
        original.update {
            it.copy(
                enabled = false,
                nodePath = "/custom path/node",
                sogouAppPath = "/custom path/Sogou.app",
                autoSubmit = false,
                autoSubmitDelaySeconds = 0,
                stopAfterSend = false,
                language = "en-US",
                lastWorkingVersion = "1.0.12",
            )
        }
        val restored = reload(original).state

        assertFalse(restored.enabled)
        assertEquals("/custom path/node", restored.nodePath)
        assertEquals("/custom path/Sogou.app", restored.sogouAppPath)
        assertFalse(restored.autoSubmit)
        assertEquals(0, restored.autoSubmitDelaySeconds)
        assertFalse(restored.stopAfterSend)
        assertEquals("en-US", restored.language)
        assertEquals("1.0.12", restored.lastWorkingVersion)
    }

    @Test
    fun `重新关闭发送后停止后重载仍保持关闭`() {
        val original = VoiceSettings()
        original.update { it.copy(stopAfterSend = true) }
        val loaded = reload(original)
        assertTrue(loaded.state.stopAfterSend)

        loaded.update { it.copy(stopAfterSend = false) }
        val restored = reload(loaded)
        assertFalse(restored.state.stopAfterSend)
        assertFalse(shouldStopAfterSend(restored.state, VoiceState.RECORDING))
    }

    @Test
    fun `读取没有新增开关的旧配置保留已有设置并使用开关默认值`() {
        val xml = JDOMUtil.load(
            """<VoiceSettingsState>
                <option name="nodePath" value="/old/node" />
                <option name="autoSubmit" value="false" />
                <option name="autoSubmitDelaySeconds" value="7" />
            </VoiceSettingsState>""",
        )
        val restored = VoiceSettings()
        restored.loadState(XmlSerializer.deserialize(xml, VoiceSettingsState::class.java))

        assertEquals("/old/node", restored.state.nodePath)
        assertFalse(restored.state.autoSubmit)
        assertEquals(7, restored.state.autoSubmitDelaySeconds)
        assertTrue(restored.state.stopAfterSend)
        assertTrue(shouldStopAfterSend(restored.state, VoiceState.RECORDING))
    }

    @Test
    fun `旧配置明确选择继续听写时升级后仍继续`() {
        val xml = JDOMUtil.load("""<VoiceSettingsState><option name="stopAfterSend" value="false" /></VoiceSettingsState>""")
        val restored = VoiceSettings()
        restored.loadState(XmlSerializer.deserialize(xml, VoiceSettingsState::class.java))
        assertFalse(shouldStopAfterSend(reload(restored).state, VoiceState.RECORDING))
    }

    private fun reload(original: VoiceSettings): VoiceSettings {
        val file = temp.newFile()
        val xml = XmlSerializer.serialize(original.state, SkipDefaultValuesSerializationFilters(VoiceSettingsState()))
        file.writeText(JDOMUtil.write(xml))
        return VoiceSettings().apply {
            loadState(XmlSerializer.deserialize(JDOMUtil.load(file.toPath()), VoiceSettingsState::class.java))
        }
    }

    @Test
    fun `默认状态开启听写且每句自动发送`() {
        val s = VoiceSettingsState()
        assertTrue(s.enabled)
        assertTrue(s.autoSubmit)
        assertEquals(3, s.autoSubmitDelaySeconds)
        assertTrue("默认发送后结束听写", shouldStopAfterSend(s, VoiceState.RECORDING))
    }

    @Test
    fun 发送后停止听写更新后立即生效() {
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
