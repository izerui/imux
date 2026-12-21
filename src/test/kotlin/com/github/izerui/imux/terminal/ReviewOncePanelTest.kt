package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class ReviewOncePanelTest {
    private val all = listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)
    private val started = mutableListOf<ReviewOnceRequest>()

    private fun panel(targets: List<AgentType> = all, author: AgentType = AgentType.CLAUDE, initial: AgentType = AgentType.CODEX) =
        ReviewOncePanel(targets, author, initial) { started += it }

    private fun labels(c: Container): List<String> =
        c.components.flatMap { listOfNotNull((it as? JLabel)?.text) + ((it as? Container)?.let(::labels) ?: emptyList()) }

    private fun title(agent: AgentType) = ImuxBundle.message("action.peer.once.popup.title", agent.displayName)

    private fun press(c: JComponent, key: Int, condition: Int = JComponent.WHEN_FOCUSED) {
        val id = c.getInputMap(condition).get(KeyStroke.getKeyStroke(key, 0))
        assertNotNull("按键 $key 应绑在 ${c.javaClass.simpleName} 上", id)
        c.actionMap.get(id).actionPerformed(ActionEvent(c, ActionEvent.ACTION_PERFORMED, ""))
    }

    private fun click(c: Component, x: Int = 1, id: Int = MouseEvent.MOUSE_CLICKED) =
        c.dispatchEvent(MouseEvent(c, id, 0, 0, x, 1, 1, false, MouseEvent.BUTTON1))

    @Test
    fun `只启用一个智能体时不显示审查者切换，启用多个时显示`() {
        assertNull("只有一个可选时不占地方", panel(listOf(AgentType.PI), initial = AgentType.PI).segment)
        assertNotNull(panel().segment)
    }

    @Test
    fun `四个审查者在默认和放大字体下留得出图标和完整名称的空间`() {
        SwingUtilities.invokeAndWait {
            val agents = all + AgentType.FREEHAND
            val p = panel(agents)
            val segment = p.segment!!
            val font = segment.font
            for (size in listOf(font.size2D, font.size2D + 4f)) {
                segment.font = font.deriveFont(size)
                p.size = p.preferredSize
                p.doLayout()
                segment.parent.doLayout()
                val cell = (segment.width - 2 * JBUI.scale(3)) / agents.size
                val metrics = segment.getFontMetrics(segment.font)
                agents.forEachIndexed { index, agent ->
                    val content = AgentIcons.forAgent(agent).iconWidth + JBUI.scale(6) + metrics.stringWidth(agent.displayName)
                    assertTrue("${agent.displayName} 字号 $size 需要 $content，格宽 $cell", cell > content)
                    click(segment, JBUI.scale(3) + index * cell + cell / 2, MouseEvent.MOUSE_PRESSED)
                    assertEquals(agent, p.reviewer)
                }
            }
        }
    }

    @Test
    fun `默认选中传入的审查者，它不在已启用里时选第一个`() {
        assertEquals(AgentType.CODEX, panel().reviewer)
        assertEquals(AgentType.CLAUDE, panel(listOf(AgentType.CLAUDE, AgentType.PI), initial = AgentType.CODEX).reviewer)
    }

    @Test
    fun `头部写明谁来审查、意见交给本会话的哪个智能体`() {
        val texts = labels(panel(author = AgentType.PI))
        assertTrue(texts.toString(), title(AgentType.CODEX) in texts)
        assertTrue(texts.toString(), ImuxBundle.message("action.peer.once.popup.subtitle", AgentType.PI.displayName) in texts)
    }

    @Test
    fun `点分段切换审查者后，头部标题与主按钮的品牌色各自跟着换`() {
        val p = panel()
        val segment = p.segment!!
        segment.setSize(300, 34)
        // 三格等宽：点第三格（Pi）
        click(segment, x = 250, id = MouseEvent.MOUSE_PRESSED)
        assertEquals(AgentType.PI, p.reviewer)
        assertTrue("头部标题换成新的审查者", title(AgentType.PI) in labels(p))
        assertEquals("主按钮换成新审查者的品牌色", AgentType.PI, p.startButton.agent)
        // 点第一格（Claude Code）
        click(segment, x = 10, id = MouseEvent.MOUSE_PRESSED)
        assertEquals(AgentType.CLAUDE, p.reviewer)
    }

    @Test
    fun `左右键在审查者之间移动并停在两端，读屏名字跟着换`() {
        val p = panel(initial = AgentType.CLAUDE)
        val segment = p.segment!!
        press(segment, KeyEvent.VK_LEFT)
        assertEquals("最左边再按左键不动", AgentType.CLAUDE, p.reviewer)
        press(segment, KeyEvent.VK_RIGHT)
        assertEquals(AgentType.CODEX, p.reviewer)
        assertTrue(segment.accessibleContext.accessibleName.endsWith(AgentType.CODEX.displayName))
        press(segment, KeyEvent.VK_RIGHT)
        press(segment, KeyEvent.VK_RIGHT)
        assertEquals("最右边再按右键不动", AgentType.PI, p.reviewer)
    }

    @Test
    fun `勾选结对后主按钮写开始审查并结对，取消勾选变回开始审查`() {
        val p = panel()
        assertEquals(ImuxBundle.message("action.peer.once.popup.start"), p.startButton.text)
        p.keepPairingBox.doClick()
        assertEquals(ImuxBundle.message("action.peer.once.popup.startPairing"), p.startButton.text)
        p.keepPairingBox.doClick()
        assertEquals(ImuxBundle.message("action.peer.once.popup.start"), p.startButton.text)
    }

    @Test
    fun `输入框里回车开始，交给回调的是选中的审查者、去掉首尾空白的要求和结对勾选`() {
        val p = panel()
        p.select(AgentType.PI)
        p.instructionField.text = "  重点看键盘  "
        p.keepPairingBox.isSelected = true
        p.instructionField.postActionEvent()
        assertEquals(listOf(ReviewOnceRequest(AgentType.PI, "重点看键盘", true)), started)
    }

    @Test
    fun `要求只填了空白当作没填，结对默认不勾`() {
        val p = panel()
        p.instructionField.text = "   "
        p.instructionField.postActionEvent()
        assertEquals(listOf(ReviewOnceRequest(AgentType.CODEX, null, false)), started)
    }

    @Test
    fun `焦点不在输入框时回车也开始，点主按钮同样开始`() {
        val p = panel()
        press(p, KeyEvent.VK_ENTER, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        assertEquals("面板上的回车开始一次", 1, started.size)
        click(p.startButton)
        assertEquals("点主按钮再开始一次", 2, started.size)
    }

    private fun assertMousePressKeepsReviewer(button: Int, popup: Boolean, modifiers: Int) {
        SwingUtilities.invokeAndWait {
            val p = panel(initial = AgentType.CLAUDE)
            val segment = p.segment!!
            segment.setSize(300, 34)
            assertEquals(AgentType.CLAUDE, segment.selected)
            assertEquals(AgentType.CLAUDE, p.reviewer)

            segment.dispatchEvent(MouseEvent(segment, MouseEvent.MOUSE_PRESSED, 0, modifiers, 250, 15, 1, popup, button))
            press(p, KeyEvent.VK_ENTER, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)

            assertEquals("回车仍交给 Claude 审查", listOf(ReviewOnceRequest(AgentType.CLAUDE, null, false)), started)
            assertEquals("选择条仍显示 Claude", AgentType.CLAUDE, segment.selected)
            assertEquals("面板仍选择 Claude", AgentType.CLAUDE, p.reviewer)
        }
    }

    @Test
    fun `右键按下其他审查者后回车仍提交给 Claude`() {
        assertMousePressKeepsReviewer(MouseEvent.BUTTON3, popup = false, modifiers = InputEvent.BUTTON3_DOWN_MASK)
    }

    @Test
    fun `中键按下其他审查者后回车仍提交给 Claude`() {
        assertMousePressKeepsReviewer(MouseEvent.BUTTON2, popup = false, modifiers = InputEvent.BUTTON2_DOWN_MASK)
    }

    @Test
    fun `触发菜单的 Ctrl 左键按下其他审查者后回车仍提交给 Claude`() {
        assertMousePressKeepsReviewer(
            MouseEvent.BUTTON1,
            popup = true,
            modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.BUTTON1_DOWN_MASK,
        )
    }

    @Test
    fun `正常左键与左右方向键选择后回车提交对应审查者`() {
        SwingUtilities.invokeAndWait {
            val p = panel(initial = AgentType.CLAUDE)
            val segment = p.segment!!
            segment.setSize(300, 34)
            assertEquals(AgentType.CLAUDE, p.reviewer)

            click(segment, x = 250, id = MouseEvent.MOUSE_PRESSED)
            press(p, KeyEvent.VK_ENTER, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            assertEquals("左键选择 Pi 后提交 Pi", listOf(ReviewOnceRequest(AgentType.PI, null, false)), started)

            press(segment, KeyEvent.VK_LEFT)
            press(p, KeyEvent.VK_ENTER, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            assertEquals(
                "向左选择 Codex 后提交 Codex",
                listOf(ReviewOnceRequest(AgentType.PI, null, false), ReviewOnceRequest(AgentType.CODEX, null, false)),
                started,
            )

            press(segment, KeyEvent.VK_RIGHT)
            press(p, KeyEvent.VK_ENTER, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            assertEquals(
                "向右选择 Pi 后提交 Pi",
                listOf(
                    ReviewOnceRequest(AgentType.PI, null, false),
                    ReviewOnceRequest(AgentType.CODEX, null, false),
                    ReviewOnceRequest(AgentType.PI, null, false),
                ),
                started,
            )
        }
    }
}
