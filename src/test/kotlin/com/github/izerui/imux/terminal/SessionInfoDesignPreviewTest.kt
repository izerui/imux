package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.SessionUsage
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.PluginLanguage
import com.intellij.ide.ui.laf.darcula.DarculaLaf
import com.intellij.mock.MockApplication
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.IconManager
import com.intellij.ui.JBColor
import com.intellij.ui.icons.CoreIconManager
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.awt.Component
import java.awt.Container
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.LookAndFeel
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * 用真实的 [SessionInfoPanel] 按定稿（.design/compact-context/v2/final-1.html）的四个场景出图，写到
 * build/ui-preview/session-info-design-*.png 供与原型逐项对照；同时钉住每个场景里压缩按钮、说明和底栏该是什么样。
 */
class SessionInfoDesignPreviewTest {
    companion object {
        // 与 ClarificationViewPreviewTest 同样的做法：BeforeClass、测试正文、AfterClass 全在 EDT 上跑。
        // 切主题、激活图标、装卸模拟 Application 都是全局状态，在别的线程上做会和 EDT 上的布局互相等锁，
        // 拖垮同一个测试进程里后面的用例（全量测试曾因此以 EOFException 中断）。
        @JvmField
        @ClassRule
        val onEdt = TestRule { base, _ ->
            object : Statement() {
                override fun evaluate() {
                    if (SwingUtilities.isEventDispatchThread()) {
                        base.evaluate()
                    } else {
                        var result: Result<Unit>? = null
                        SwingUtilities.invokeAndWait { result = runCatching { base.evaluate() } }
                        result!!.getOrThrow()
                    }
                }
            }
        }

        private val out = File("build/ui-preview")
        private val app = Disposer.newDisposable("SessionInfoDesignPreviewTest")
        private var laf: LookAndFeel? = null
        private var wasDark = false
        private var icons = false

        @JvmStatic
        @BeforeClass
        fun setUp() {
            assertTrue("预览初始化必须在 EDT", SwingUtilities.isEventDispatchThread())
            laf = UIManager.getLookAndFeel()
            wasDark = !JBColor.isBright()
            UIManager.setLookAndFeel(DarculaLaf())
            JBColor.setDark(true)
            icons = runCatching { IconManager.activate(CoreIconManager()) }.isSuccess
            val mock = MockApplication(app)
            ApplicationManager.setApplication(mock, app)
            mock.registerService(com.intellij.ui.ExperimentalUI::class.java, object : com.intellij.ui.ExperimentalUI() {
                override fun saveCurrentValueAndReapplyDefaultLaf() = Unit
            })
            // Darcula 的文字框要查当前客户端会话（与 ClarificationViewPreviewTest 同样的做法）。
            mock.registerService(
                com.intellij.openapi.client.ClientSessionsManager::class.java,
                com.intellij.openapi.client.ClientSessionsManager<com.intellij.openapi.client.ClientSession>(kotlinx.coroutines.GlobalScope),
            )
            mock.registerService(ImuxSettings::class.java, ImuxSettings().apply { state.languageId = PluginLanguage.SIMPLIFIED_CHINESE.id })
            out.mkdirs()
        }

        @JvmStatic
        @AfterClass
        fun tearDown() {
            assertTrue("预览清理必须在 EDT", SwingUtilities.isEventDispatchThread())
            Disposer.dispose(app)
            if (icons) IconManager.deactivate()
            laf?.let(UIManager::setLookAndFeel)
            JBColor.setDark(wasDark)
        }
    }

    private fun panel(agent: AgentType, percent: Int, running: Boolean, sent: Boolean = true): SessionInfoPanel {
        val panel = SessionInfoPanel("会话信息页加压缩上下文", "${agent.displayName} · imux", agent, {}, {}, { sent })
        val window = 200_000
        val services = listOf(
            InfoRow("imux_code", calls = InfoCalls(26, 8)), InfoRow("idea", calls = InfoCalls(15, 3)),
            InfoRow("imux_session", calls = InfoCalls(8)), InfoRow("imux_mobile", calls = InfoCalls(1)),
        )
        val usage = SessionUsage(
            skills = listOf("huashu-design", "agent-browser", "systematic-debugging"), skillsReported = true,
            skillDescriptions = mapOf("huashu-design" to "制作可交互的界面原型，比较不同设计方向。", "agent-browser" to "操作网页、填写表单、截图并验证交互。"),
            skillLocations = mapOf("huashu-design" to "~/.claude/skills/huashu-design/SKILL.md"),
            skillCalls = if (agent == AgentType.CLAUDE) mapOf("huashu-design" to 3, "agent-browser" to 2) else null,
            subagentSkillCalls = if (agent == AgentType.CLAUDE) mapOf("agent-browser" to 1) else emptyMap(),
            toolCalls = mapOf("mcp__imux_code__find_references" to 12, "mcp__imux_code__call_hierarchy" to 8, "Read" to 61, "Bash" to 42),
            subagentToolCalls = mapOf("mcp__imux_code__find_references" to 5, "Read" to 30),
        )
        val pages = sessionInfoPages(agent, usage, null, services, mapOf(
            "imux_code" to listOf("find_references", "call_hierarchy", "file_outline", "type_hierarchy"),
            "idea" to List(58) { "tool_$it" }, "imux_session" to List(9) { "tool_$it" }, "imux_mobile" to List(4) { "tool_$it" },
        ))
        panel.display(
            InfoHeader("~/github/deepseek-harness", "feat/clock-tool-plugin", "claude-opus-5-5", "1,284,530", "≈ $percent%", percent / 100.0,
                "%,d".format(window * percent / 100), "%,d".format(window),
                listOf(InfoStatus(AgentIcons.pair, "结对编程", "未开启", false), InfoStatus(AgentIcons.review, "审查一次", "Codex", true),
                    InfoStatus(AgentIcons.phone, "手机", "已绑定", true)),
                compactable = running),
            pages,
        )
        return panel
    }

    @Test
    fun `四个定稿场景的压缩按钮、所在分段和底栏都按设计显示，并写出预览图`() {
        run {
            // 1. 占比低、终端运行：普通按钮可点。
            val low = panel(AgentType.CLAUDE, 38, running = true)
            assertTrue(low.gauge.compactButton.isEnabled && !low.gauge.compactButton.emphasized)
            assertEquals(0, low.tabs.selectedIndex)
            assertEquals("没出错时底栏不写说明", "", low.readStatus.text)
            low.sections.toggleFirstService()
            shot(low, "low")

            // 2. 快满、终端运行：图标按钮铺品牌底色。
            val near = panel(AgentType.CODEX, 86, running = true)
            assertTrue(near.gauge.compactButton.emphasized && near.gauge.compactButton.isEnabled)
            assertEquals(0, near.tabs.selectedIndex)
            assertEquals("", near.readStatus.text)
            shot(near, "near-codex")

            // 3. 快满、终端已退出：普通按钮置灰；切到技能分段。
            val off = panel(AgentType.PI, 86, running = false)
            assertTrue(!off.gauge.compactButton.isEnabled && !off.gauge.compactButton.emphasized)
            off.tabs.select(1)
            assertEquals(1, off.tabs.selectedIndex)
            assertTrue("列表换成技能", off.sections.sectionComponent(ImuxBundle.message("session.info.skills")) != null)
            assertEquals("Pi 的三项技能不统计调用次数", 3, off.sections.all().filterIsInstance<javax.swing.JLabel>()
                .count { it.text == ImuxBundle.message("session.info.untracked") })
            assertEquals("", off.readStatus.text)
            shot(off, "off-pi")

            // 4. 点了但没发出去：底栏出现橙色说明；切到其他工具分段。
            val fail = panel(AgentType.CLAUDE, 86, running = true, sent = false)
            fail.gauge.requestCompact()
            assertTrue(fail.compactStatus.isVisible)
            assertEquals(ImuxBundle.message("session.info.compact.failed"), fail.compactStatus.text)
            fail.tabs.select(2)
            assertTrue("列表换成其他工具", fail.sections.sectionComponent(ImuxBundle.message("session.info.otherTools")) != null)
            shot(fail, "fail")
        }
    }

    private fun SessionInfoSections.toggleFirstService() {
        val header = all().filterIsInstance<javax.swing.JComponent>().first {
            it.accessibleContext?.accessibleName == "imux_code" && it.isFocusable
        }
        val enter = header.inputMap.get(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0))
        header.actionMap.get(enter).actionPerformed(java.awt.event.ActionEvent(header, 0, null))
    }

    private fun shot(panel: SessionInfoPanel, name: String) {
        val w = 500
        val h = 780
        panel.setSize(w, h)
        repeat(6) { layout(panel) }
        val scale = 2
        val image = BufferedImage(w * scale, h * scale, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.scale(scale.toDouble(), scale.toDouble())
            panel.printAll(g)
        } finally {
            g.dispose()
        }
        ImageIO.write(image, "png", File(out, "session-info-design-$name.png"))
    }

    private fun layout(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach(::layout)
    }

    private fun Container.all(): List<Component> = components.flatMap { listOf(it) + (it as? Container)?.all().orEmpty() }
}
