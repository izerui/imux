package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.bridge.core.HookDecision
import com.github.izerui.imux.bridge.core.HookReplies
import com.github.izerui.imux.bridge.core.TerminalKeys
import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.BrandDialogHeader
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.PluginLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.awt.Component
import javax.swing.JLabel
import org.junit.Test
import java.io.File
import java.util.Properties

/** 手机端使用说明：两个菜单都能打开，各语言的说明与实际认的词对得上。 */
class PhoneHelpTest {
    @Test
    fun `已连接和未连接的弹窗都有使用说明入口，点了打开说明`() {
        val opened = mutableListOf<String>()
        val handler = object : PhoneMenuHandler {
            override fun bind(robotId: com.github.izerui.imux.bridge.core.RobotId) = Unit
            override fun reconnect() = Unit
            override fun disconnect() = Unit
            override fun help() { opened += "help" }
            override fun manage() = Unit
            override fun add() = Unit
        }
        val bound = PhoneBindingModel(com.github.izerui.imux.bridge.core.RobotId("r"), "飞书", "名", null)
        run {
            javax.swing.SwingUtilities.invokeAndWait {
                for ((name, model) in listOf("已连接" to bound, "未连接" to null)) {
                    val panel = PhoneMenuPanel(phoneMenuContent(model, emptyList(), "在线", "连接中"), com.github.izerui.imux.model.AgentType.CLAUDE, handler)
                    val help = panel.links.single { it.text == com.github.izerui.imux.ImuxBundle.message("bridge.help.menu") }
                    opened.clear()
                    help.doClick()
                    assertTrue("$name 时点使用说明应打开说明", opened == listOf("help"))
                }
            }
        }
    }

    @Test
    fun `每种语言写的词手机上都真的认`() {
        val bundles = File("src/main/resources/messages").listFiles { f -> f.name.startsWith("ImuxBundle") }!!
        assertTrue(bundles.size >= 10)
        bundles.forEach { file ->
            val props = Properties().apply { file.reader(Charsets.UTF_8).use(::load) }
            fun words(key: String) = props.getProperty(key).split('|').map(String::trim).filter(String::isNotEmpty)
            fun recognized(key: String, check: (String) -> Boolean) =
                words(key).also { assertTrue("${file.name} $key 为空", it.isNotEmpty()) }.forEach {
                    assertTrue("${file.name} $key 里的「$it」手机上不认", check(it))
                }

            recognized("bridge.help.stop.keys") { TerminalKeys.isStop(it) }
            recognized("bridge.help.permission.allow.keys") { HookReplies.permission(it) is HookDecision.Allow }
            recognized("bridge.help.permission.deny.keys") { HookReplies.permission(it) == HookReplies.permission("deny") }
            recognized("bridge.help.plan.deny.keys") { HookReplies.plan(it) == HookReplies.plan("no") }
            // 各语言共用的英文词必须都在
            assertTrue(words("bridge.help.stop.keys").containsAll(listOf("stop", "esc")))
            // 不带参数也可能经过 MessageFormat，花括号会被吃掉；带参数的几条除外
            props.stringPropertyNames().filter { it.startsWith("bridge.help.") && it !in PARAMETERIZED }.forEach {
                assertTrue("${file.name} $it 不能有花括号", '{' !in props.getProperty(it))
            }
        }
    }

    @Test
    fun `带参数的几条在每种语言里都把参数填进去`() {
        for (language in PluginLanguage.entries) {
            fun m(key: String, vararg args: Any) = ImuxBundle.message(language, key, *args)
            val bound = m("bridge.help.subtitle.bound", "研发助手", "飞书", "Codex")
            assertTrue("$language 副标题缺机器人名：$bound", "研发助手" in bound)
            assertTrue("$language 副标题缺平台：$bound", "飞书" in bound)
            assertTrue("$language 副标题缺智能体：$bound", "Codex" in bound)
            assertTrue("$language 未连接副标题缺智能体", "Pi" in m("bridge.help.subtitle.unbound", "Pi"))
            assertTrue("$language 适用范围缺智能体", "Claude Code" in m("bridge.help.confirm.scope", "Claude Code"))
            val note = m("bridge.help.confirm.unsupported.note", "Codex")
            assertTrue("$language 不支持说明缺智能体：$note", "Codex" in note)
            assertFalse("$language 不支持说明里的撇号被吃掉或残留成对：$note", "''" in note)
        }
    }

    @Test
    fun `副标题写出经由哪个机器人和平台，没连接时说连上后发给哪个智能体`() {
        val card = PhoneCard("研发助手", "飞书", "在线", PhoneTone.ONLINE)
        assertEquals(
            "通过「研发助手」（飞书）发给这个 Codex 会话",
            phoneHelpSubtitle(AgentType.CODEX, card, PluginLanguage.SIMPLIFIED_CHINESE),
        )
        assertEquals("还没连接手机 · 连上后发给这个 Pi 会话", phoneHelpSubtitle(AgentType.PI, null, PluginLanguage.SIMPLIFIED_CHINESE))
    }

    @Test
    fun `Claude Code 会话列出权限、提问、计划三套回法`() {
        val panel = onEdt { phoneHelpPanel(PluginLanguage.SIMPLIFIED_CHINESE, AgentType.CLAUDE) }
        val confirm = confirmCard(panel)
        assertEquals("Claude Code 会话", confirm.title.scopeLabel?.text)
        val labels = descendants(confirm).filterIsInstance<JLabel>().map { it.text }
        for (sub in listOf("权限", "提问", "计划")) assertTrue("缺「$sub」", sub in labels)
        val chips = descendants(confirm).filterIsInstance<Chip>().map { it.text }
        assertTrue("缺允许", "允许" in chips)
        assertTrue("缺不执行", "不执行" in chips)
        assertTrue("不该有虚线说明", descendants(confirm).none { it is DashedNote })
    }

    @Test
    fun `Codex 会话写明只有 review 审查菜单能在手机上答，其余到 IDE 处理`() {
        val confirm = confirmCard(onEdt { phoneHelpPanel(PluginLanguage.SIMPLIFIED_CHINESE, AgentType.CODEX) })
        assertEquals("仅 /review 审查菜单", confirm.title.scopeLabel?.text)
        val note = descendants(confirm).filterIsInstance<DashedNote>().single().text
        assertTrue("要说审查菜单能回编号：$note", "/review" in note && "回编号选择" in note)
        assertTrue("要说其余到 IDE 处理：$note", "IDE 中处理" in note)
        assertTrue("不该列出 Claude 的确认标签", descendants(confirm).none { it is Chip })
    }

    @Test
    fun `Pi 会话的回答确认只放一段说明，不列用不上的回法`() {
        val panel = onEdt { phoneHelpPanel(PluginLanguage.SIMPLIFIED_CHINESE, AgentType.PI) }
        val confirm = confirmCard(panel)
        assertEquals("这个会话不支持", confirm.title.scopeLabel?.text)
        val note = descendants(confirm).filterIsInstance<DashedNote>().single().text
        assertTrue("说明要写出智能体名：$note", note.startsWith("Pi "))
        assertTrue("说明要说到 IDE 中处理", "IDE 中处理" in note)
        assertTrue("不该列出确认标签", descendants(confirm).none { it is Chip })
        // 发任务、停止、直接说三张卡照常在，一共四张
        assertEquals(4, descendants(panel).count { it is SectionCard })
    }

    @Test
    fun `直接对会话说的整句画成气泡，要原样发的词是方标签`() {
        val panel = onEdt { phoneHelpPanel(PluginLanguage.SIMPLIFIED_CHINESE, AgentType.CLAUDE) }
        val chips = descendants(panel).filterIsInstance<Chip>()
        assertTrue("开启结对编程应是气泡", chips.single { it.text == "开启结对编程" }.bubble)
        assertFalse("停止应是方标签", chips.single { it.text == "停止" }.bubble)
    }

    @Test
    fun `头部写标题和副标题`() {
        val header = onEdt { BrandDialogHeader(AgentType.CODEX, ImuxBundle.message("bridge.help.heading"), "副标题") }
        val texts = descendants(header).filterIsInstance<JLabel>().map { it.text }
        assertTrue(ImuxBundle.message("bridge.help.heading") in texts)
        assertEquals(ImuxBundle.message("bridge.help.heading"), header.titleLabel.text)
        assertEquals("副标题", header.subtitleLabel.text)
    }

    private fun confirmCard(panel: java.awt.Container): SectionCard {
        val title = ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, "bridge.help.section.confirm")
        return descendants(panel).filterIsInstance<SectionCard>().single { card ->
            descendants(card.title).filterIsInstance<JLabel>().any { it.text == title }
        }
    }

    private fun descendants(c: Component): List<Component> =
        listOf(c) + ((c as? java.awt.Container)?.components?.flatMap { descendants(it) } ?: emptyList())

    private fun <T> onEdt(block: () -> T): T {
        var result: T? = null
        javax.swing.SwingUtilities.invokeAndWait { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private companion object {
        val PARAMETERIZED =
            setOf(
                "bridge.help.subtitle.bound",
                "bridge.help.subtitle.unbound",
                "bridge.help.confirm.scope",
                "bridge.help.confirm.unsupported.note",
            )
    }
}
