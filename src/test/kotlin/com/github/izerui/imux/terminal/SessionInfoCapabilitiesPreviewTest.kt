package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiReportType
import com.github.izerui.imux.session.PiSessionReport
import com.github.izerui.imux.session.SessionUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class SessionInfoCapabilitiesPreviewTest {
    @Test
    fun `首屏显示四个服务的调用条，切到技能页后显示浏览器技能`() {
        overview(false)
    }

    @Test
    fun `暗色技能页展示用途且浏览器技能原名只出现一次`() {
        overview(true)
    }

    private fun overview(dark: Boolean) {
        val old = javax.swing.UIManager.getLookAndFeel()
        val wasDark = !com.intellij.ui.JBColor.isBright()
        try {
            if (dark) {
                javax.swing.UIManager.setLookAndFeel(com.intellij.ide.ui.laf.darcula.DarculaLaf())
                com.intellij.ui.JBColor.setDark(true)
            }
            renderOverview(dark)
        } finally {
            if (dark) {
                javax.swing.UIManager.setLookAndFeel(old)
                com.intellij.ui.JBColor.setDark(wasDark)
            }
        }
    }

    private fun renderOverview(dark: Boolean) {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("会话信息面板优化", "Claude Code · imux", AgentType.CLAUDE, {}, {})
            val services = listOf(InfoRow("imux_mobile", calls = InfoCalls(1)), InfoRow("imux_session", calls = InfoCalls(8)),
                InfoRow("imux_code", calls = InfoCalls(26, 8)), InfoRow("idea", calls = InfoCalls(15, 3)))
            val skills = listOf("agent-browser", "huashu-design", "systematic-debugging", "design-patterns", "pdf", "pptx", "verification")
            val usage = SessionUsage(skills = skills, skillsReported = true,
                skillDescriptions = mapOf("agent-browser" to "操作网页、填写表单、截图并验证交互。", "huashu-design" to "制作可交互的界面原型，比较不同设计方向。"),
                skillLocations = mapOf("agent-browser" to "~/.agents/skills/agent-browser/SKILL.md"),
                skillCalls = mapOf("huashu-design" to 3, "agent-browser" to 2), subagentSkillCalls = mapOf("agent-browser" to 1))
            val pages = sessionInfoPages(AgentType.CLAUDE, usage, null, services,
                services.zip(listOf(4, 9, 4, 58)).associate { (s, size) -> s.title to List(size) { "tool_$it" } })
            panel.display(InfoHeader("~/github/imux", "main", "Opus 5.5", "312,408", "43%", 0.43, "86,412", "200,000",
                listOf(InfoStatus(com.github.izerui.imux.icons.AgentIcons.pair,"Pair","Off",false),
                    InfoStatus(com.github.izerui.imux.icons.AgentIcons.review,"Review","Off",false),
                    InfoStatus(com.github.izerui.imux.icons.AgentIcons.phone,"Mobile","Off",false)),
                cache = com.github.izerui.imux.session.PromptCacheEstimate(java.time.Instant.now().minusSeconds(15), java.time.Duration.ofMinutes(5)),
                sessionHit = com.github.izerui.imux.session.CacheHit(12_840_330, 1_269_920, 312_408)), pages)
            panel.setSize(500,736)
            repeat(6) { layoutTree(panel) }
            val image = BufferedImage(500,736,BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try { panel.printAll(g) } finally { g.dispose() }
            val output = File("build/ui-preview/session-info-${if (dark) "dark" else "overview"}.png")
            output.parentFile.mkdirs()
            ImageIO.write(image, "png", output)
            assertEquals(4, panel.all().filterIsInstance<CallsBar>().count { it.visibleRect.height > 0 })
            assertTrue(panel.sections.sectionComponent(ImuxBundle.message("session.info.skills")) == null)
            // 每个服务只写合计次数（主对话＋子代理）。
            val labels = panel.all().filterIsInstance<JLabel>().filter { it.isShowingInTree() }.map { it.text }
            assertTrue("代码导航 26＋8", ImuxBundle.message("session.info.times", 34) in labels)
            assertTrue("IDE 工具 15＋3", ImuxBundle.message("session.info.times", 18) in labels)
            assertTrue("手机工具", ImuxBundle.message("session.info.times", 1) in labels)
            assertTrue("会话工具", ImuxBundle.message("session.info.times", 8) in labels)
            assertTrue(ImuxBundle.message("session.info.times", 26) !in labels)
            // 技能在自己的分段里。
            panel.tabs.select(1)
            repeat(6) { layoutTree(panel) }
            assertTrue(panel.sections.sectionComponent("MCP") == null)
            assertTrue(panel.all().filterIsInstance<javax.swing.JTextArea>().any {
                it.text == "操作网页、填写表单、截图并验证交互。" && it.visibleRect.height > 0
            })
            // agent-browser 有路径，可以展开：名字是带箭头的按钮；原名只在名字后面出现一次。
            assertEquals(1, panel.all().filterIsInstance<javax.swing.JButton>().count { it.text == "Browser automation" && it.isShowingInTree() })
            assertEquals(1, panel.all().filterIsInstance<JLabel>().count { it.text == "agent-browser" && it.isShowingInTree() })
            assertTrue(panel.all().filterIsInstance<SelectableInfoText>().none { it.text == "agent-browser" })
        }
    }

    @Test
    fun `三端真实面板显示统一分组且长工具名在窄窗口内可查看`() {
        SwingUtilities.invokeAndWait {
            val longName = "mcp__idea__" + "long_tool_name_".repeat(12)
            for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)) {
                val panel = SessionInfoPanel("Session tools", agent.displayName, agent, {}, {})
                val pi = PiSessionReport(PiReportType.SESSION_START, "tab", "session", "/project",
                    activeTools = listOf("bash", "edit", "mcp__idea__read_file", longName, "mcp__imux_code__find_references"))
                panel.display(InfoHeader("/project/imux", "main", "example-model", "1,284", "43%", 0.43,
                    "86,412", "200,000", emptyList()),
                    sessionInfoPages(agent, SessionUsage(skills = listOf("review"), skillsReported = true),
                        pi, listOf(InfoRow("idea", "JetBrains IDE", "Configured"), InfoRow("imux_code", "Code navigation", "Configured")),
                        mapOf("idea" to listOf("read_file", longName.removePrefix("mcp__idea__")),
                            "imux_code" to com.github.izerui.imux.code.CodeLaunchContributor().catalog().map { it.asJsonObject["name"].asString })))
                // 三端同样分成 MCP / 技能 / 其他工具 三段，每段切过去都有内容。
                listOf("MCP", ImuxBundle.message("session.info.skills"), ImuxBundle.message("session.info.otherTools")).forEachIndexed { i, name ->
                    panel.tabs.select(i)
                    assertTrue("${agent.name} $name", panel.sections.sectionComponent(name) != null)
                }
                panel.tabs.select(0)
                val enter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
                val toolsHeader = panel.all().filterIsInstance<JComponent>().first {
                    it.accessibleContext?.accessibleName == "idea" && it.inputMap.get(enter) != null
                }
                toolsHeader.actionMap.get(toolsHeader.inputMap.get(enter)).actionPerformed(ActionEvent(toolsHeader, 0, null))
                for (width in listOf(420, 500, 700)) {
                    panel.setSize(width, 620)
                    repeat(5) { layoutTree(panel) }
                    run {
                        assertTrue(agent.name, panel.all().filterIsInstance<JLabel>().any { it.toolTipText == "mcp__idea__read_file" })
                        val tool = panel.all().filterIsInstance<JLabel>().single { it.toolTipText == longName }
                        assertTrue("长工具名应占有可见宽度", tool.width > 0)
                        assertTrue("宽 $width 下工具不能越过父容器右边界：x=${tool.x}, w=${tool.width}, parent=${tool.parent.width}",
                            tool.x >= 0 && tool.x + tool.width <= tool.parent.width)
                        assertEquals("悬停应能看到完整名称", longName, tool.toolTipText)
                    }
                    val image = BufferedImage(width, 620, BufferedImage.TYPE_INT_RGB)
                    val g = image.createGraphics()
                    try { panel.printAll(g) } finally { g.dispose() }
                    val output = File("build/ui-preview/session-info-${agent.name.lowercase()}-$width.png")
                    output.parentFile.mkdirs()
                    ImageIO.write(image, "png", output)
                }
            }
        }
    }

    private fun layoutTree(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach(::layoutTree)
    }

    private fun Component.isShowingInTree(): Boolean = generateSequence(this) { it.parent }.all { it.isVisible }

    private fun Container.all(): List<Component> =
        components.flatMap { listOf(it) + (it as? Container)?.all().orEmpty() }
}
