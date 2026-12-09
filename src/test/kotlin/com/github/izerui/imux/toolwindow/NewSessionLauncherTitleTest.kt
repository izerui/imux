package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.nio.file.Path
import java.time.Instant
import javax.swing.JLabel
import javax.swing.SwingUtilities
import javax.swing.plaf.basic.BasicHTML

class NewSessionLauncherTitleTest {
    private fun labels(c: Component): List<JLabel> =
        listOfNotNull(c as? JLabel) + ((c as? Container)?.components?.flatMap(::labels) ?: emptyList())

    private fun layoutTree(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach(::layoutTree)
    }

    @Test
    fun `HTML开头的最近会话标题按原文显示且不会撑高列表行`() {
        SwingUtilities.invokeAndWait {
            val title = "<html><h1>Review the UI</h1>"
            val now = Instant.parse("2026-12-09T10:00:00Z")
            val session = AgentSession("html-title", title, AgentType.CODEX, now, now, Path.of("/tmp/session.jsonl"))
            val view = NewSessionLauncher.buildView(LauncherContent(emptyList(), listOf(session)), now, null, {}, {})
            val root = view.root
            root.size = root.preferredSize
            repeat(3) { layoutTree(root) }
            val label = labels(root).single { it.text == title }
            assertNull("用户标题不能被 HTML 渲染器解释", label.getClientProperty(BasicHTML.propertyKey))
            assertEquals("读屏保留原始标题", title, label.accessibleContext.accessibleName)
            assertTrue("文字按单行显示，不因 HTML 标题字号被裁掉", label.preferredSize.height <= label.height)
        }
    }
}
