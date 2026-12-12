package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import org.junit.Assert.*
import org.junit.Test
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class SessionInfoServiceToolsTest {
    @Test
    fun `第三方工具长说明可搜索展开收起且不影响服务折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            val id = "mcp__external__inspect"
            val text = "说明".repeat(65) + "末尾特征"
            val pages = sessionInfoPages(com.github.izerui.imux.model.AgentType.CLAUDE,
                com.github.izerui.imux.session.SessionUsage(), null, listOf(InfoRow("external")),
                mapOf("external" to listOf("inspect")), mapOf(id to text))
            sections.display(pages)
            fun full() = sections.all().filterIsInstance<javax.swing.JTextArea>().any { it.text == text && it.visibleInTree() }
            fun toggle() = sections.all().filterIsInstance<javax.swing.JButton>().single { it.text == id }.doClick()
            sections.filter("末尾特征")
            assertTrue(full())
            toggle()
            assertFalse(full())
            toggle()
            assertTrue(full())
            sections.filter("")
            assertFalse(full())
        }
    }

    @Test
    fun `筛选未调用工具时横条归零并在清空后恢复服务次数`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            val tools = InfoPage(toolsName, listOf(InfoRow("read_file", calls = InfoCalls(0)),
                InfoRow("build_project", calls = InfoCalls(12, 3))), showCalls = true)
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", calls = InfoCalls(12, 3), children = tools)), showCalls = true)))
            fun bar() = sections.all().filterIsInstance<CallsBar>().single().calls
            sections.filter("read_file")
            assertEquals(InfoCalls(0), bar())
            assertTrue(sections.toolHeaders().single().visibleText(ImuxBundle.message("session.info.times", 0)))
            sections.filter("")
            assertEquals(InfoCalls(12, 3), bar())
        }
    }

    @Test
    fun `技能路径按需展开且搜索退出恢复原有折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            val path = "/library/skills/design/SKILL.md"
            sections.display(listOf(InfoPage("Skills", listOf(InfoRow("design", "界面设计", location = path)), showCalls = true)))
            assertFalse(sections.all().filterIsInstance<SelectableInfoText>().any { it.text == "design" })
            fun toggle() = sections.all().filterIsInstance<javax.swing.JButton>().single { it.text == "design" }.doClick()
            fun visible() = sections.all().filterIsInstance<javax.swing.JTextArea>().any { it.text == path && it.visibleInTree() }
            assertFalse(visible())
            toggle()
            assertTrue(visible())
            toggle()
            assertFalse(visible())
            sections.filter("SKILL.md")
            assertTrue(visible())
            toggle()
            assertFalse(visible())
            sections.filter("")
            assertFalse(visible())
        }
    }

    private val toolsName get() = ImuxBundle.message("session.info.tools")
    private fun page(vararg names: String) = InfoPage("MCP", listOf(
        InfoRow("idea", children = InfoPage(toolsName, names.map(::InfoRow))),
        InfoRow("imux_session", children = InfoPage(toolsName, listOf(InfoRow("mcp__imux_session__report_progress")))),
    ))

    @Test
    fun `服务工具可用键盘展开收起且刷新保持展开选择`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            sections.display(listOf(page("mcp__idea__read_file")))
            assertFalse(sections.visibleText("mcp__idea__read_file"))
            val header = sections.toolHeaders().first()
            pressEnter(header)
            assertTrue(sections.visibleText("mcp__idea__read_file"))
            pressEnter(header)
            assertFalse(sections.visibleText("mcp__idea__read_file"))
            pressEnter(header)
            sections.display(listOf(page("mcp__idea__build_project")))
            assertTrue(sections.visibleText("mcp__idea__build_project"))
            assertFalse(sections.visibleText("mcp__idea__read_file"))
            assertFalse(sections.visibleText("mcp__imux_session__report_progress"))
        }
    }

    @Test
    fun `搜索工具自动展开所属服务并在清空时恢复折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            sections.display(listOf(page("mcp__idea__read_file", "mcp__idea__build_project")))
            sections.filter("build_project")
            assertEquals(listOf("idea"), sections.visibleTitles("MCP"))
            assertTrue(sections.visibleText("mcp__idea__build_project"))
            assertFalse(sections.visibleText("mcp__idea__read_file"))
            pressEnter(sections.toolHeaders().single())
            assertFalse(sections.visibleText("mcp__idea__build_project"))
            val summary = sections.toolHeaders().single().all().filterIsInstance<JLabel>().map { it.text.orEmpty() }
            assertTrue("服务行保留命中数", ImuxBundle.message("session.info.items", 1) in summary)
            assertFalse("折叠后不显示未匹配项", summary.any { it.contains("read_file") })
            sections.filter("read_file")
            assertTrue(sections.visibleText("mcp__idea__read_file"))
            sections.filter("")
            assertEquals(listOf("idea", "imux_session"), sections.visibleTitles("MCP"))
            assertFalse(sections.visibleText("mcp__idea__read_file"))
        }
    }

    @Test
    fun `搜索服务名称展示该服务的工具而非无匹配结果`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", "JetBrains IDE",
                children = InfoPage(toolsName, listOf(InfoRow("mcp__idea__read_file"))))))))
            sections.filter("JetBrains")
            assertTrue(sections.visibleText("mcp__idea__read_file"))
            assertFalse(sections.visibleText(ImuxBundle.message("session.info.noMatches")))
        }
    }

    @Test
    fun `未知清单展开后显示无法读取且刷新为空时清除旧状态`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(Color.GRAY)
            val unknown = InfoPage(toolsName, emptyList(), reported = false, emptyKey = "session.info.toolsUnknown")
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", children = unknown)))))
            pressEnter(sections.toolHeaders().single())
            assertTrue(sections.visibleText(ImuxBundle.message("session.info.toolsUnknown")))
            assertFalse("未知清单不写 0 项", sections.toolHeaders().single().all().filterIsInstance<JLabel>().any { it.text == ImuxBundle.message("session.info.items", 0) && it.visibleInTree() })
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea",
                children = unknown.copy(reported = true, emptyKey = "session.info.toolsEmpty"))))))
            assertFalse(sections.visibleText(ImuxBundle.message("session.info.toolsUnknown")))
            assertTrue(sections.visibleText(ImuxBundle.message("session.info.toolsEmpty")))
            assertTrue("确认是空清单写 0 项", sections.toolHeaders().single().all().filterIsInstance<JLabel>().any { it.text == ImuxBundle.message("session.info.items", 0) && it.visibleInTree() })
        }
    }

    private fun Container.all(): List<Component> =
        components.flatMap { listOf(it) + (it as? Container)?.all().orEmpty() }

    private fun Component.visibleInTree() = generateSequence(this) { it.parent }.all { it.isVisible }
    private fun Container.visibleText(text: String) = all().filterIsInstance<JLabel>().any {
        it.text == text && it.visibleInTree() && (!text.startsWith("mcp__") || it.toolTipText == text)
    }
    private fun Container.toolHeaders() = all().filterIsInstance<JComponent>()
        .filter { it.isFocusable && it.accessibleContext?.accessibleName in setOf("idea", "imux_session") &&
            it.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)) != null }

    private fun pressEnter(header: JComponent) {
        val action = header.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
        header.actionMap.get(action).actionPerformed(ActionEvent(header, 0, null))
    }
}
