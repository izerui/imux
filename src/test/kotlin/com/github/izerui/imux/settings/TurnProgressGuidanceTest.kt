package com.github.izerui.imux.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnProgressGuidanceTest {
    private val zh = turnProgressGuidance(chinese = true)
    private val en = turnProgressGuidance(chinese = false)

    @Test fun `中英两套都让模型直接调用而不是先去搜索`() {
        // 旧文案「工具尚未加载时先搜索加载」让 Claude 在工具已在列表里时仍先搜一轮。
        assertFalse(zh.contains("尚未加载时先搜索加载"))
        assertTrue(zh.contains("直接调用"))
        assertFalse(en.contains("search for and load it first"))
        assertTrue(en.contains("call it directly"))
    }

    @Test fun `中英两套都不重复工具说明里的参数解释`() {
        // 参数含义写在 report_progress 的工具说明和参数约束里，引导词只讲何时报。
        assertFalse(zh.contains("percent"))
        assertFalse(zh.contains("message"))
        assertFalse(en.contains("percent"))
        assertFalse(en.contains("message for"))
    }

    @Test fun `设置按语言给干活的主会话这一段而只查不改的角色不给`() {
        val settings = ImuxSettings()
        val capabilities = setOf(GuidanceCapability.TURN_PROGRESS)

        settings.setLanguage(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals(zh, settings.agentGuidance(ideaMcp = false, capabilities = capabilities, role = GuidanceRole.WORKER))
        assertNull(settings.agentGuidance(ideaMcp = false, capabilities = capabilities, role = GuidanceRole.INVESTIGATOR))

        settings.setLanguage(PluginLanguage.ENGLISH)
        assertEquals(en, settings.agentGuidance(ideaMcp = false, capabilities = capabilities, role = GuidanceRole.WORKER))
        assertNull(settings.agentGuidance(ideaMcp = false, capabilities = capabilities, role = GuidanceRole.INVESTIGATOR))
    }
}
