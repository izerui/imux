package com.github.izerui.imux.settings

import com.github.izerui.imux.launch.sessionGuidanceOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具折叠后，终端命令那一行写的是模型现写的用途说明；要求它按 imux 界面语言写，中文界面里才不是满屏英文。
 * 这段走会话工作方式引导的通道（与「修问题先找根因」「回复说人话」拼在一起），不走跟工具绑定的那条。
 */
class ToolDescriptionLanguageGuidanceTest {
    private val capability = setOf(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE)

    /** 用户看到的是：界面选了哪种语言，折叠行的说明就是哪种语言。每种界面语言各断言一次点名的语言。 */
    @Test
    fun `各界面语言都点名要写成的那种语言`() {
        val expected = mapOf(
            PluginLanguage.ENGLISH to "in English,",
            PluginLanguage.SIMPLIFIED_CHINESE to "用简体中文写",
            PluginLanguage.TRADITIONAL_CHINESE to "用繁体中文写",
            PluginLanguage.JAPANESE to "in Japanese,",
            PluginLanguage.KOREAN to "in Korean,",
            PluginLanguage.GERMAN to "in German,",
            PluginLanguage.FRENCH to "in French,",
            PluginLanguage.SPANISH to "in Spanish,",
            PluginLanguage.PORTUGUESE_BRAZIL to "in Portuguese (Brazil),",
            PluginLanguage.RUSSIAN to "in Russian,",
        )
        assertEquals("新增界面语言时在这里补一条", PluginLanguage.entries.toSet(), expected.keys)
        for ((language, phrase) in expected) {
            val text = toolDescriptionLanguageGuidance(language)
            assertTrue("${language.id}：$text", text.contains(phrase))
            assertTrue("${language.id} 要点明是 description 参数", text.contains("description"))
        }
    }

    @Test
    fun `折叠声明了这项时，会话引导在根因与回复引导之间加上这一段`() {
        val settings = ImuxSettings().apply { setLanguage(PluginLanguage.SIMPLIFIED_CHINESE) }
        assertEquals(
            listOf(
                DEFAULT_ROOT_CAUSE_GUIDANCE_ZH,
                toolDescriptionLanguageGuidance(PluginLanguage.SIMPLIFIED_CHINESE),
                DEFAULT_PLAIN_REPLY_GUIDANCE_ZH,
            ).joinToString("\n\n"),
            sessionGuidanceOf(settings, capability),
        )
    }

    @Test
    fun `没声明这项时会话引导里没有这一段`() {
        val settings = ImuxSettings().apply { setLanguage(PluginLanguage.SIMPLIFIED_CHINESE) }
        val guidance = sessionGuidanceOf(settings, emptySet())
        assertFalse(guidance.orEmpty(), guidance.orEmpty().contains("## 命令说明"))
        assertEquals(sessionGuidanceOf(settings), guidance)
    }

    /** 根因、回复两项都关了也照样带上：它跟那两个开关无关，只跟折叠开关走。 */
    @Test
    fun `根因与回复引导都关时仍单独带上这一段`() {
        val settings = ImuxSettings().apply {
            setLanguage(PluginLanguage.JAPANESE)
            state.rootCauseFixEnabled = false
            state.plainReplyEnabled = false
        }
        assertEquals(toolDescriptionLanguageGuidance(PluginLanguage.JAPANESE), sessionGuidanceOf(settings, capability))
    }

    /** 跟工具绑定的那条通道在没挂 MCP 服务时整段丢掉，所以这项不能从那里出。 */
    @Test
    fun `工具引导那条通道不出这一段`() {
        val settings = ImuxSettings().apply { setLanguage(PluginLanguage.SIMPLIFIED_CHINESE) }
        assertNull(settings.agentGuidance(ideaMcp = false, capabilities = capability))
        val withIdea = settings.agentGuidance(ideaMcp = true, capabilities = capability).orEmpty()
        assertFalse(withIdea, withIdea.contains("## 命令说明"))
    }
}
