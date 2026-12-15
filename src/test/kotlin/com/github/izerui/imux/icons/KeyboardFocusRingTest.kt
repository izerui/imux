package com.github.izerui.imux.icons

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.FocusEvent
import javax.swing.JPanel

class KeyboardFocusRingTest {
    /** 测试里没有真窗口，拿不到真焦点：把「是否持有焦点」交给测试控制，焦点事件手动派发。 */
    private class Owner : JPanel() {
        var focused = false
        override fun isFocusOwner() = focused
        fun gain(cause: FocusEvent.Cause) {
            focused = true
            focusListeners.forEach { it.focusGained(FocusEvent(this, FocusEvent.FOCUS_GAINED, false, null, cause)) }
        }
    }

    @Test fun `鼠标点选拿到焦点不画框，之后按方向键才画`() {
        val owner = Owner()
        val ring = KeyboardFocusRing(owner)
        ring.pointerPressed()
        owner.gain(FocusEvent.Cause.MOUSE_EVENT)
        assertFalse("鼠标点进来不画框", ring.shown)
        ring.keyboardUsed()
        assertTrue("按了方向键要画框", ring.shown)
        ring.pointerPressed()
        assertFalse("再用鼠标点就收起框", ring.shown)
    }

    @Test fun `Tab 切过来时画框，失去焦点后不画`() {
        val owner = Owner()
        val ring = KeyboardFocusRing(owner)
        owner.gain(FocusEvent.Cause.TRAVERSAL_FORWARD)
        assertTrue(ring.shown)
        owner.focused = false
        assertFalse(ring.shown)
    }

    @Test fun `已有焦点时再用鼠标点，之后 Tab 切回来仍然画框`() {
        val owner = Owner()
        val ring = KeyboardFocusRing(owner)
        owner.gain(FocusEvent.Cause.MOUSE_EVENT)
        ring.pointerPressed()
        owner.focused = false
        owner.focusListeners.forEach { it.focusLost(FocusEvent(owner, FocusEvent.FOCUS_LOST, false, null, FocusEvent.Cause.TRAVERSAL_FORWARD)) }
        owner.gain(FocusEvent.Cause.TRAVERSAL_BACKWARD)
        assertTrue(ring.shown)
    }

    @Test fun `弹窗打开时程序设焦点或窗口激活，不画框`() {
        listOf(FocusEvent.Cause.ACTIVATION, FocusEvent.Cause.UNKNOWN).forEach { cause ->
            val owner = Owner()
            val ring = KeyboardFocusRing(owner)
            owner.gain(cause)
            assertFalse("$cause 不应画框", ring.shown)
        }
    }
}
