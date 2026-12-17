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

    @Test fun `Freehand 中英两套都不说已在列表里，在列表就直接调、不在就用命令调`() {
        val zh = turnProgressGuidance(chinese = true, com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND)
        val en = turnProgressGuidance(chinese = false, com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND)
        assertFalse(zh, zh.contains("它已在你的工具列表里"))
        assertTrue(zh, zh.contains("工具列表里有 `mcp__imux_session__report_progress` 就直接调用，没有就在 bash 里用命令调用"))
        assertFalse(en, en.contains("It is already in your tool list"))
        assertTrue(en, en.contains("otherwise call it from bash with the command"))
        for (listing in listOf(com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, com.github.izerui.imux.model.McpToolListing.COMMON_THEN_SEARCH)) {
            assertTrue("$listing 一开始就加载，照原来的说法", turnProgressGuidance(chinese = true, listing).contains("它已在你的工具列表里，直接调用"))
        }
    }
}
