package com.github.izerui.imux.terminal

import com.github.izerui.imux.icons.NoticeTone
import com.intellij.util.ui.EmptyIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

/**
 * 终端正文右侧中间的大麦克风按钮：鼠标进终端就出来、离开终端就藏起，录音中一直在，设置关掉或功能关闭就不出来；
 * 点它与点图标组里的麦克风走同一个入口。
 */
class HoverShortcutButtonTest {
    private class FakeTool(
        var state: ToolState = ToolState(EmptyIcon.ICON_16, "开始听写", "说明"),
        var visible: Boolean = true,
        var enabled: Boolean = true,
        var pinned: Boolean = false,
    ) : SessionTool, ToolVisibility, HoverShortcut {
        var clicks = 0

        override fun state() = state

        override fun perform(anchor: JComponent) {
            clicks++
        }

        override fun visible() = visible

        override fun shortcutEnabled() = enabled

        override fun shortcutPinned() = pinned
    }

    private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    @Test
    fun `显示规则逐条：设置关、功能关不显示，钉住一直显示，拖选时让开，否则看鼠标在不在终端区域里`() {
        val outside = HoverShortcutVisibility()
        val inside = HoverShortcutVisibility(overTerminal = true)
        assertFalse("鼠标不在终端里", outside.shown(enabled = true, toolVisible = true, pinned = false))
        assertTrue("鼠标在终端里", inside.shown(enabled = true, toolVisible = true, pinned = false))
        assertFalse("设置关掉", inside.shown(enabled = false, toolVisible = true, pinned = true))
        assertFalse("功能关闭、按钮不占位", inside.shown(enabled = true, toolVisible = false, pinned = true))
        assertTrue("录音中鼠标不在也显示", outside.shown(enabled = true, toolVisible = true, pinned = true))
        assertFalse("拖选文字时让开", inside.copy(dragging = true).shown(enabled = true, toolVisible = true, pinned = false))
        assertTrue("拖选时录音中仍显示", inside.copy(dragging = true).shown(enabled = true, toolVisible = true, pinned = true))
    }

    @Test
    fun `鼠标进终端出现，离开终端立即藏起`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            assertFalse("一开始不显示", button.isVisible)
            button.terminalEntered()
            assertTrue("鼠标进终端就显示", button.isVisible)
            button.terminalExited()
            assertFalse("离开终端就藏起", button.isVisible)
        }
    }

    @Test
    fun `录音中一直显示，录完鼠标不在就藏起；设置关掉立即藏起`() {
        val tool = FakeTool(pinned = true)
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            assertTrue("录音中鼠标不在也显示", button.isVisible)
            tool.pinned = false
            button.refresh()
            assertFalse("录完、鼠标不在终端里就藏起", button.isVisible)
            button.terminalEntered()
            assertTrue(button.isVisible)
            tool.enabled = false
            button.refresh()
            assertFalse("设置里关掉后鼠标在终端里也不显示", button.isVisible)
        }
    }

    @Test
    fun `点大按钮调用同一个按钮的点击，样子跟着按钮状态刷新`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.setSize(button.preferredSize)
            button.terminalEntered()
            val center = button.width / 2
            for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED)) {
                button.dispatchEvent(MouseEvent(button, id, 0L, MouseEvent.BUTTON1_DOWN_MASK, center, center, 1, false, MouseEvent.BUTTON1))
            }
            assertEquals("点一下就调用一次", 1, tool.clicks)
            tool.state = ToolState(EmptyIcon.ICON_16, "停止听写", "说明", tone = NoticeTone.LIVE)
            button.refresh()
            assertEquals("停止听写", button.state.title)
        }
    }

    @Test
    fun `圆外的四个角不算按钮，让给下面的终端`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.setSize(button.preferredSize)
            assertTrue("圆心", button.contains(button.width / 2, button.height / 2))
            assertFalse("左上角", button.contains(0, 0))
        }
    }

    @Test
    fun `只有声明了大号副本的挂件按钮才给出副本，副本出错时当作不显示`() {
        val plain = object : SessionTool {
            override fun state() = ToolState(EmptyIcon.ICON_16, "", "")
            override fun perform(anchor: JComponent) = Unit
        }
        assertNull("没声明就没有", GuardedSessionTool(plain, "plain").hoverShortcut())
        val broken = object : SessionTool, HoverShortcut {
            override fun state() = ToolState(EmptyIcon.ICON_16, "", "")
            override fun perform(anchor: JComponent) = Unit
            override fun shortcutEnabled(): Boolean = error("坏了")
            override fun shortcutPinned(): Boolean = error("坏了")
        }
        val shortcut = GuardedSessionTool(broken, "broken").hoverShortcut()
        assertNotNull("声明了就有", shortcut)
        assertFalse("开关出错当作关着", shortcut!!.shortcutEnabled())
        assertFalse("钉住出错当作没钉住", shortcut.shortcutPinned())
    }

    @Test
    fun `拖选时藏起，不再拖了就回来`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.terminalEntered()
            button.dragging(true)
            assertFalse("拖选时让开", button.isVisible)
            button.dragging(false)
            assertTrue("不再拖了就回来", button.isVisible)
        }
    }

    @Test
    fun `图标组每次刷新都带着大按钮一起刷新，大按钮不用自己再听一遍各种变化`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            val strip = TerminalToolStrip(ResultChip {}, listOf(ToolPill(tool)), followers = listOf(button::refresh))
            tool.state = ToolState(EmptyIcon.ICON_16, "Start dictation", "说明")
            strip.refresh()
            assertEquals("例如切换界面语言：图标组一刷新，大按钮的说明也换过来", "Start dictation", button.state.title)
        }
    }
}
