package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import javax.swing.SwingUtilities

class SessionInfoOverflowTest {
    private val branch = "feature/very-long-branch-name-with-important-suffix-and-final-ticket-12345"
    private val model = "model-with-a-very-long-name-and-provider-configuration-important-final-version"
    private val cwd = "/project/company/department/very-long-directory-name/module/important-final-folder"

    private fun layoutTree(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach(::layoutTree)
    }

    private fun fields(c: Component): List<SelectableInfoText> =
        listOfNotNull(c as? SelectableInfoText) +
            ((c as? Container)?.components?.flatMap(::fields) ?: emptyList())

    private fun header(branch: String? = this.branch, model: String? = this.model) =
        InfoHeader(cwd, branch, model, "1284", "43%", 0.43, "86412", "200000", emptyList())

    @Test
    fun `三个智能体的超长目录分支模型不超出窗口且能查看末尾`() {
        SwingUtilities.invokeAndWait {
            for (agent in AgentType.entries) {
                val panel = SessionInfoPanel("标题", agent.displayName, agent, {}, {})
                panel.display(header(), emptyList())
                for (width in listOf(500, 700, 420)) {
                    panel.setSize(width, 620)
                    repeat(4) { layoutTree(panel) }
                    for (text in listOf(cwd, branch, model)) {
                        val field = fields(panel).single { it.text == text }
                        assertTrue("$agent 宽 $width 的 $text 应有可见区域", field.visibleRect.width > 0)
                        assertEquals("$agent 宽 $width 的 $text 不应被横向裁掉", field.width, field.visibleRect.width)
                        assertEquals("$agent 宽 $width 的 $text 不应被纵向裁掉", field.height, field.visibleRect.height)
                        field.caretPosition = field.document.length
                        field.scrollRectToVisible(field.modelToView2D(field.caretPosition).bounds)
                        val end = field.modelToView2D(field.document.length)
                        assertTrue("$agent 宽 $width 的末尾光标应在可见区内", end.x >= 0 && end.x < field.visibleRect.width)
                        assertEquals("悬停可读完整内容", text, field.toolTipText)
                        field.selectAll()
                        assertEquals("仍可完整选择并复制", text, field.selectedText)
                    }
                }
            }
        }
    }

    @Test
    fun `刷新分支模型后悬停内容跟着更新`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Codex", AgentType.CODEX, {}, {})
            panel.display(header(), emptyList())
            panel.display(header(branch = "release/final-ticket-54321", model = "new-model-version"), emptyList())
            assertEquals("release/final-ticket-54321", fields(panel).single { it.text == "release/final-ticket-54321" }.toolTipText)
            assertEquals("new-model-version", fields(panel).single { it.text == "new-model-version" }.toolTipText)
        }
    }
}
