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
 * 终端正文里的大麦克风按钮：鼠标进终端就出来、离开终端就藏起，录音中一直在，设置关掉或功能关闭就不出来；
 * 点它与点图标组里的麦克风走同一个入口；可以拖到别处，位置不随听写条挪动。
 */
class HoverShortcutButtonTest {
    private class FakeTool(
        var state: ToolState = ToolState(EmptyIcon.ICON_16, "开始听写", "说明"),
        var visible: Boolean = true,
        var enabled: Boolean = true,
        var pinned: Boolean = false,
        var position: ShortcutPosition? = null,
    ) : SessionTool, ToolVisibility, HoverShortcut {
        var clicks = 0
        val moves = mutableListOf<ShortcutPosition?>()

        override fun state() = state

        override fun perform(anchor: JComponent) {
            clicks++
        }

        override fun visible() = visible

        override fun shortcutEnabled() = enabled

        override fun shortcutPinned() = pinned

        override fun shortcutPosition() = position

        override fun moveShortcut(position: ShortcutPosition?) {
            moves += position
            this.position = position
        }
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
        assertFalse("拖选文字时让开", inside.copy(selectingText = true).shown(enabled = true, toolVisible = true, pinned = false))
        assertTrue("拖选时录音中仍显示", inside.copy(selectingText = true).shown(enabled = true, toolVisible = true, pinned = true))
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
            override fun shortcutPosition(): ShortcutPosition? = error("坏了")
            override fun moveShortcut(position: ShortcutPosition?): Unit = error("坏了")
        }
        val shortcut = GuardedSessionTool(broken, "broken").hoverShortcut()
        assertNotNull("声明了就有", shortcut)
        assertFalse("开关出错当作关着", shortcut!!.shortcutEnabled())
        assertFalse("钉住出错当作没钉住", shortcut.shortcutPinned())
        assertNull("位置出错当作默认位置", shortcut.shortcutPosition())
        shortcut.moveShortcut(ShortcutPosition(0.5, 0.5))
    }

    @Test
    fun `拖选时藏起，不再拖了就回来`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.terminalEntered()
            button.selectingText(true)
            assertFalse("拖选时让开", button.isVisible)
            button.selectingText(false)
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

    private val area = java.awt.Rectangle(8, 8, 800, 584)
    private val size = java.awt.Dimension(44, 44)

    private fun press(button: HoverShortcutButton, id: Int, x: Int, y: Int, buttonMask: Int = MouseEvent.BUTTON1_DOWN_MASK, which: Int = MouseEvent.BUTTON1) {
        val event = MouseEvent(button, id, 0L, buttonMask, x, y, 1, false, which)
        if (id == MouseEvent.MOUSE_DRAGGED) button.mouseMotionListeners.forEach { it.mouseDragged(event) }
        else button.dispatchEvent(event)
    }

    @Test
    fun `默认位置在底部正中，听写条和回到底部那一行出现时它们都在按钮下面，不会重叠`() {
        val reserve = 32 + 28 + 12
        val bounds = hoverShortcutBounds(area, size, reserve, null)
        assertEquals("左右居中", area.x + (area.width - size.width) / 2, bounds.x)
        val height = area.y + area.height + 8
        // 听写条（一行 32）出现时「回到底部」那一行的顶边，与终端布局同一算法
        val scrollRowTopWithBar = height - 32 - 28 - 12
        assertTrue("按钮底边在「回到底部」那一行之上", bounds.y + bounds.height <= scrollRowTopWithBar)
    }

    @Test
    fun `拖过的位置按比例摆，终端变小也整个留在区域里；从摆好的位置算回比例不变`() {
        val bounds = hoverShortcutBounds(area, size, 72, ShortcutPosition(0.25, 0.5))
        assertEquals("横向四分之一处", area.x + area.width / 4, bounds.centerX.toInt())
        assertEquals("纵向居中", area.y + area.height / 2, bounds.centerY.toInt())
        val back = shortcutPositionOf(bounds, area)
        assertEquals(0.25, back.x, 0.01)
        assertEquals(0.5, back.y, 0.01)
        val small = java.awt.Rectangle(8, 8, 100, 60)
        val corner = hoverShortcutBounds(small, size, 72, ShortcutPosition(1.0, 1.0))
        assertTrue("右下角贴边但不出界", corner.x + corner.width <= small.x + small.width && corner.y + corner.height <= small.y + small.height)
        val tooLowDefault = hoverShortcutBounds(small, size, 72, null)
        assertTrue("终端很矮时默认位置也不出上边", tooLowDefault.y >= small.y)
    }

    @Test
    fun `按住拖动换位置并在松手时保存，拖完不算点击；只挪一点点仍是点击`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.place(area, 72)
            button.terminalEntered()
            val start = button.bounds
            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            press(button, MouseEvent.MOUSE_DRAGGED, 22 - 200, 22 - 100, which = MouseEvent.NOBUTTON)
            assertEquals("跟着鼠标往左挪", start.x - 200, button.x)
            assertEquals("跟着鼠标往上挪", start.y - 100, button.y)
            assertTrue("松手前不保存", tool.moves.isEmpty())
            press(button, MouseEvent.MOUSE_RELEASED, 22, 22)
            assertEquals("拖完不算点击", 0, tool.clicks)
            assertEquals("松手时保存一次", 1, tool.moves.size)
            assertEquals("保存的就是现在的位置", shortcutPositionOf(button.bounds, area), tool.moves.single())

            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            press(button, MouseEvent.MOUSE_DRAGGED, 24, 23, which = MouseEvent.NOBUTTON)
            press(button, MouseEvent.MOUSE_RELEASED, 24, 23)
            assertEquals("手抖挪了一两个像素仍是点击", 1, tool.clicks)
            assertEquals("也不另存位置", 1, tool.moves.size)
        }
    }

    @Test
    fun `拖出终端时按钮不消失，松手时鼠标在终端外就藏起`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.place(area, 72)
            button.terminalEntered()
            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            press(button, MouseEvent.MOUSE_DRAGGED, 22 + 300, 22, which = MouseEvent.NOBUTTON)
            button.terminalExited()
            assertTrue("拖到一半鼠标出了终端，按钮还在", button.isVisible)
            press(button, MouseEvent.MOUSE_RELEASED, 22, 22)
            assertFalse("松手后鼠标在终端外就藏起", button.isVisible)
        }
    }

    @Test
    fun `摆放只看保存的位置：保存的位置变了，下次布局就挪过去，恢复默认就回到底部正中`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.place(area, 72)
            val home = button.bounds
            tool.position = ShortcutPosition(0.1, 0.1)
            button.place(area, 72)
            assertEquals(hoverShortcutBounds(area, button.preferredSize, 72, ShortcutPosition(0.1, 0.1)), button.bounds)
            tool.position = null
            button.place(area, 72)
            assertEquals(home, button.bounds)
        }
    }

    @Test
    fun `悬停说明放在有空间的一边，绝不被屏幕边缘挤回来盖住按钮`() {
        val screen = java.awt.Rectangle(0, 0, 1000, 800)
        val gap = com.intellij.util.ui.JBUI.scale(4)
        assertEquals("偏好上方、上方放得下：放上方", -(50 + gap), tipOffsetY(400, 44, 50, screen, preferAbove = true))
        assertEquals("偏好上方、按钮被拖到屏幕顶上放不下：换到下方", 44 + gap, tipOffsetY(10, 44, 50, screen, preferAbove = true))
        assertEquals("偏好下方、下方放得下：放下方", 44 + gap, tipOffsetY(400, 44, 50, screen, preferAbove = false))
        assertEquals("偏好下方、按钮在屏幕底边放不下：换到上方", -(50 + gap), tipOffsetY(740, 44, 50, screen, preferAbove = false))
        assertEquals("两边都放不下：按偏好", -(500 + gap), tipOffsetY(400, 44, 500, screen, preferAbove = true))
    }

    @Test
    fun `拖动途中鼠标回到按钮上不弹说明`() {
        val tool = FakeTool()
        val window = object : TipWindow {
            var shows = 0
            override val isVisible = false
            override fun show(content: JComponent, owner: JComponent) { shows++ }
            override fun repack() = Unit
            override fun close() = Unit
        }
        onEdt {
            val button = HoverShortcutButton(tool, tool, window)
            button.place(area, 72)
            button.terminalEntered()
            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            press(button, MouseEvent.MOUSE_DRAGGED, 22 - 100, 22, which = MouseEvent.NOBUTTON)
            button.dispatchEvent(MouseEvent(button, MouseEvent.MOUSE_ENTERED, 0L, MouseEvent.BUTTON1_DOWN_MASK, 22, 22, 0, false))
        }
        Thread.sleep(1500)
        onEdt { assertEquals("拖动中不出说明", 0, window.shows) }
    }

    @Test
    fun `右上角图标组里放不进去：落进去就挪到它下方或左侧，取离想放的位置近的一边`() {
        val strip = java.awt.Rectangle(500, 8, 300, 44)
        val nearBottomEdge = hoverShortcutBounds(area, size, 72, ShortcutPosition(0.85, 0.05), strip)
        assertFalse("不和图标组重叠", nearBottomEdge.intersects(strip))
        assertEquals("想放在图标组中间偏右：挪到它正下方", strip.y + strip.height, nearBottomEdge.y)
        val nearLeftEdge = hoverShortcutBounds(area, size, 72, shortcutPositionOf(java.awt.Rectangle(470, 10, 44, 44), area), strip)
        assertFalse(nearLeftEdge.intersects(strip))
        assertEquals("想放在图标组左端：挪到它左侧", strip.x - size.width, nearLeftEdge.x)
        assertEquals("不重叠时不动", hoverShortcutBounds(area, size, 72, ShortcutPosition(0.2, 0.2)), hoverShortcutBounds(area, size, 72, ShortcutPosition(0.2, 0.2), strip))
    }

    @Test
    fun `拖进图标组时按钮沿着它的边停住，松手存的是按钮实际所在的位置`() {
        val tool = FakeTool()
        val strip = java.awt.Rectangle(500, 8, 300, 44)
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.place(area, 72, strip)
            button.terminalEntered()
            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            // 拖到图标组正中
            press(button, MouseEvent.MOUSE_DRAGGED, 22 + (650 - button.bounds.centerX.toInt()), 22 + (30 - button.bounds.centerY.toInt()), which = MouseEvent.NOBUTTON)
            assertFalse("拖不进图标组", button.bounds.intersects(strip))
            press(button, MouseEvent.MOUSE_RELEASED, 22, 22)
            val saved = tool.moves.single()!!
            assertFalse("存下的位置摆出来也不在图标组里", hoverShortcutBounds(area, button.preferredSize, 72, saved, strip).intersects(strip))
            assertEquals("存的就是按钮现在所在的位置", shortcutPositionOf(button.bounds, area), saved)
        }
    }

    @Test
    fun `恢复默认位置：清掉保存的位置并立即回到默认位置`() {
        val tool = FakeTool()
        onEdt {
            val button = HoverShortcutButton(tool, tool)
            button.place(area, 72)
            val home = button.bounds
            button.terminalEntered()
            press(button, MouseEvent.MOUSE_PRESSED, 22, 22)
            press(button, MouseEvent.MOUSE_DRAGGED, 22 - 300, 22 - 300, which = MouseEvent.NOBUTTON)
            press(button, MouseEvent.MOUSE_RELEASED, 22, 22)
            assertFalse("先拖走", button.bounds == home)
            button.resetPosition()
            assertNull("保存的位置清掉", tool.moves.last())
            assertEquals("立即回到默认位置", home, button.bounds)
        }
    }
}
