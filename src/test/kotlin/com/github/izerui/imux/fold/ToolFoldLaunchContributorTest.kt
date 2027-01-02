package com.github.izerui.imux.fold

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.ToolFolding
import com.github.izerui.imux.settings.GuidanceCapability
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.ToolCallDisplay
import com.google.gson.JsonParser
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.SkipDefaultValuesSerializationFilters
import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class ToolFoldLaunchContributorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val mod = Path.of("/plugins/imux/claude-mods/imux-tool-fold")
    private val found: (String) -> Path? = { name -> mod.takeIf { name == TOOL_FOLD_MOD } }

    @Test
    fun `开着时 Claude 会话带上折叠 mod 和文案`() {
        val launch = toolFoldLaunch(AgentType.CLAUDE.toolFolding, ToolCallDisplay.FOLD, found) { "{}" }
        assertEquals(listOf(mod), launch.claudePluginDirs)
        assertEquals(mapOf(OWNER_ENV to "on", HIDE_ENV to "off", TEXTS_ENV to "{}"), launch.environment)
        assertEquals(setOf(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE), launch.guidance)
    }

    @Test
    fun `隐藏模式启动时给内置插件传入隐藏选项`() {
        val launch = toolFoldLaunch(AgentType.CLAUDE.toolFolding, ToolCallDisplay.HIDE, found) { "{}" }
        assertEquals(listOf(mod), launch.claudePluginDirs)
        assertEquals("on", launch.environment["IMUX_TOOL_HIDE"])
        assertTrue(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE in launch.guidance)
    }

    @Test
    fun `旧版关闭折叠后保留原样显示，改选隐藏再切回折叠能从配置文件读回`() {
        val file = temp.newFile("imux.xml")
        fun load() = ImuxSettings().apply {
            loadState(XmlSerializer.deserialize(JDOMUtil.load(file.toPath()), ImuxSettings.State::class.java))
        }
        fun reload(settings: ImuxSettings): ImuxSettings {
            val xml = XmlSerializer.serialize(settings.state, SkipDefaultValuesSerializationFilters(ImuxSettings.State()))
            file.writeText(JDOMUtil.write(xml))
            return load()
        }
        file.writeText("""<State><option name="foldToolCalls" value="false" /></State>""")
        val settings = load()
        assertEquals(ToolCallDisplay.ORIGINAL, settings.state.toolCallDisplay)
        val original = reload(settings)
        assertEquals(ToolCallDisplay.ORIGINAL, original.state.toolCallDisplay)
        original.state.toolCallDisplay = ToolCallDisplay.HIDE
        val hidden = reload(original)
        assertEquals(ToolCallDisplay.HIDE, hidden.state.toolCallDisplay)
        hidden.state.toolCallDisplay = ToolCallDisplay.FOLD
        assertEquals(ToolCallDisplay.FOLD, reload(hidden).state.toolCallDisplay)
    }

    @Test
    fun `设置里关掉后 Claude 会话不带 mod，只告诉单独安装的那份别折叠`() {
        val launch = toolFoldLaunch(AgentType.CLAUDE.toolFolding, ToolCallDisplay.ORIGINAL, found) { "{}" }
        assertTrue(launch.claudePluginDirs.isEmpty())
        assertEquals(mapOf(OWNER_ENV to "off"), launch.environment)
        assertTrue(launch.guidance.isEmpty())
    }

    @Test
    fun `找不到打包的 mod 时什么都不加`() {
        val launch = toolFoldLaunch(ToolFolding.CLAUDE_MOD, ToolCallDisplay.FOLD, { null }) { "{}" }
        assertTrue(launch.claudePluginDirs.isEmpty())
        assertTrue(launch.environment.isEmpty())
        assertTrue(launch.guidance.isEmpty())
    }

    @Test
    fun `Pi 折叠和隐藏加载渲染扩展，原样或缺文件时不加载`() {
        val script = Path.of("/pi/scripts/pi-imux-tools.js")
        fun launch(mode: ToolCallDisplay, file: Path? = script) =
            toolFoldLaunch(AgentType.PI.toolFolding, mode, found, { file }) { "localized" }
        val hide = launch(ToolCallDisplay.HIDE)
        assertEquals(listOf(script), hide.piExtensions)
        assertEquals("hide", hide.environment["IMUX_PI_TOOL_DISPLAY"])
        assertEquals("localized", hide.environment[TEXTS_ENV])
        val fold = launch(ToolCallDisplay.FOLD)
        assertEquals(listOf(script), fold.piExtensions)
        assertEquals("fold", fold.environment["IMUX_PI_TOOL_DISPLAY"])
        assertTrue(launch(ToolCallDisplay.ORIGINAL).piExtensions.isEmpty())
        assertTrue(launch(ToolCallDisplay.HIDE, null).piExtensions.isEmpty())
        assertTrue(launch(ToolCallDisplay.HIDE, null).environment.isEmpty())
    }

    @Test
    fun `Freehand 折叠和隐藏传递对应显示方式与文案`() {
        fun launch(mode: ToolCallDisplay) = toolFoldLaunch(AgentType.FREEHAND.toolFolding, mode, found) { "{}" }
        assertEquals(mapOf("IMUX_FREEHAND_TOOL_DISPLAY" to "hide", TEXTS_ENV to "{}"), launch(ToolCallDisplay.HIDE).environment)
        assertTrue(launch(ToolCallDisplay.ORIGINAL).environment.isEmpty())
        assertEquals(mapOf("IMUX_FREEHAND_TOOL_DISPLAY" to "fold", TEXTS_ENV to "{}"), launch(ToolCallDisplay.FOLD).environment)
        val zh = JsonParser.parseString(toolFoldTexts(PluginLanguage.SIMPLIFIED_CHINESE, AgentType.FREEHAND.toolFolding)).asJsonObject
        assertEquals("超时", zh["timeout"].asString)
    }

    @Test
    fun `Codex 通过标签连接处理显示不注入扩展`() {
        assertEquals(ToolFolding.CODEX_SERVER, AgentType.CODEX.toolFolding)
        for (mode in ToolCallDisplay.entries) {
            val launch = toolFoldLaunch(AgentType.CODEX.toolFolding, mode, found) { "{}" }
            assertTrue(launch.claudePluginDirs.isEmpty())
            assertTrue(launch.piExtensions.isEmpty())
            assertTrue(launch.environment.isEmpty())
            assertTrue(launch.guidance.isEmpty())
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
