package com.github.izerui.imux.icons

import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import javax.swing.JComponent

/**
 * 分段控件的焦点框只在「用键盘」时出现：Tab 切过来、或按了左右方向键；用鼠标点选、弹窗刚打开时不画
 * （与浏览器的 `:focus-visible` 同一规则）。框的意思是「现在可以用方向键切换」，鼠标用户不需要它，
 * 点完后整圈变蓝反而像是外框也被选中了。
 *
 * 用法：鼠标按下时先调 [pointerPressed] 再请求焦点；方向键动作里调 [keyboardUsed]；画框时看 [shown]。
 */
internal class KeyboardFocusRing(private val owner: JComponent) {
    private var visible = false
    private var pointer = false

    init {
        owner.addFocusListener(object : FocusListener {
            override fun focusGained(e: FocusEvent) {
                // 只有 Tab / Shift+Tab 切进来的画；鼠标点、窗口激活、程序设焦点（弹窗一打开）都不画。
                visible = !pointer && e.cause in KEYBOARD_CAUSES
                pointer = false
                owner.repaint()
            }

            override fun focusLost(e: FocusEvent) {
                pointer = false
                owner.repaint()
            }
        })
    }

    /** 此刻该不该画焦点框。 */
    val shown: Boolean get() = visible && owner.isFocusOwner

    fun pointerPressed() {
        // 已经有焦点时再点不会触发 focusGained，标记要是留着，下次 Tab 切回来就不画框了。
        pointer = !owner.isFocusOwner
        if (visible) {
            visible = false
            owner.repaint()
        }
    }

    fun keyboardUsed() {
        if (!visible) {
            visible = true
            owner.repaint()
        }
    }

    private companion object {
        val KEYBOARD_CAUSES = setOf(
            FocusEvent.Cause.TRAVERSAL,
            FocusEvent.Cause.TRAVERSAL_FORWARD,
            FocusEvent.Cause.TRAVERSAL_BACKWARD,
            FocusEvent.Cause.TRAVERSAL_UP,
            FocusEvent.Cause.TRAVERSAL_DOWN,
        )
    }
}
