package com.github.izerui.imux.fold

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.ToolFolding
import com.github.izerui.imux.settings.GuidanceCapability
import com.github.izerui.imux.settings.PluginLanguage
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class ToolFoldLaunchContributorTest {
    private val mod = Path.of("/plugins/imux/claude-mods/imux-tool-fold")
    private val found: (String) -> Path? = { name -> mod.takeIf { name == TOOL_FOLD_MOD } }

    @Test
    fun `开着时 Claude 会话带上折叠 mod 和文案`() {
        val launch = toolFoldLaunch(AgentType.CLAUDE.toolFolding, enabled = true, found) { "{}" }
        assertEquals(listOf(mod), launch.claudePluginDirs)
        assertEquals(mapOf(OWNER_ENV to "on", TEXTS_ENV to "{}"), launch.environment)
        assertEquals(setOf(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE), launch.guidance)
    }

    @Test
    fun `设置里关掉后 Claude 会话不带 mod，只告诉单独安装的那份别折叠`() {
        val launch = toolFoldLaunch(AgentType.CLAUDE.toolFolding, enabled = false, found) { "{}" }
        assertTrue(launch.claudePluginDirs.isEmpty())
        assertEquals(mapOf(OWNER_ENV to "off"), launch.environment)
        assertTrue(launch.guidance.isEmpty())
    }

    @Test
    fun `找不到打包的 mod 时什么都不加，单独安装的那份照常折叠`() {
        val launch = toolFoldLaunch(ToolFolding.CLAUDE_MOD, enabled = true, { null }) { "{}" }
        assertTrue(launch.claudePluginDirs.isEmpty())
        assertTrue(launch.environment.isEmpty())
        assertTrue(launch.guidance.isEmpty())
    }

    /** Codex、Pi 没法折叠，Freehand 自己会折叠：三家开着、关着各自断言，都不带 mod、变量，也不要求命令说明的语言。 */
    @Test
    fun `Codex、Pi、Freehand 不论开关都各自什么都不加`() {
        assertEquals(ToolFolding.NONE, AgentType.CODEX.toolFolding)
        assertEquals(ToolFolding.NONE, AgentType.PI.toolFolding)
        assertEquals(ToolFolding.BUILT_IN, AgentType.FREEHAND.toolFolding)
        for (agent in listOf(AgentType.CODEX, AgentType.PI, AgentType.FREEHAND)) {
            for (enabled in listOf(true, false)) {
                val launch = toolFoldLaunch(agent.toolFolding, enabled, found) { "{}" }
                assertTrue("${agent.name} $enabled", launch.claudePluginDirs.isEmpty())
                assertTrue("${agent.name} $enabled", launch.environment.isEmpty())
                assertTrue("${agent.name} $enabled", launch.guidance.isEmpty())
            }
        }
    }

    @Test
    fun `文案按界面语言给出，数字位置是 mod 认的 n`() {
        val zh = JsonParser.parseString(toolFoldTexts(PluginLanguage.SIMPLIFIED_CHINESE)).asJsonObject
        assertEquals("失败", zh["failed"].asString)
        assertEquals("退出码 {n}", zh["exitCode"].asString)
        val en = JsonParser.parseString(toolFoldTexts(PluginLanguage.ENGLISH)).asJsonObject
        assertEquals("exit {n}", en["exitCode"].asString)
    }

    /** 每种语言的五句都给齐、带数字的那句留着 `{n}`：漏一句 mod 就退回英文。 */
    @Test
    fun `各语言的文案都给齐五句`() {
        val keys = listOf("failed", "exitCode", "interrupted", "background", "timedOut")
        for (language in PluginLanguage.entries) {
            val texts = JsonParser.parseString(toolFoldTexts(language)).asJsonObject
            for (key in keys) assertTrue("${language.id} $key", texts[key]?.asString?.isNotBlank() == true)
            assertTrue("${language.id} exitCode 带 {n}", "{n}" in texts["exitCode"].asString)
        }
    }

    @Test
    fun `mod 读的文案键与 imux 给的一致`() {
        val fold = SourceCode("src/main/claude-mods/imux-tool-fold/hooks/fold.js").source
        val defaults = fold.substringAfter("export const DEFAULT_TEXTS = Object.freeze({").substringBefore("});")
        val modKeys = Regex("""(\w+):""").findAll(defaults).map { it.groupValues[1] }.toSet()
        val given = JsonParser.parseString(toolFoldTexts(PluginLanguage.ENGLISH)).asJsonObject.keySet()
        assertEquals(modKeys, given)
        assertTrue("mod 从这个变量读", "\"$TEXTS_ENV\"" in SourceCode("src/main/claude-mods/imux-tool-fold/hooks/register.ts").source)
    }
}
