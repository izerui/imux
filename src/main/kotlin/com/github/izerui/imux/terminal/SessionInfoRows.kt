package com.github.izerui.imux.terminal

import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.Scrollable

/** Text wraps to the viewport instead of making the viewport scroll horizontally. */
internal open class SessionInfoRows : JPanel(VerticalLayout(0)), Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
    override fun getScrollableUnitIncrement(rect: Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(rect: Rectangle, orientation: Int, direction: Int) = rect.height
}

/**
 * 装 [SessionInfoRows] 的滚动面板：一次排版里把自动换行的文字框排对，不让界面闪一下。
 *
 * 自动换行的文字框刚建出来时还没有宽度，算不出要折几行，只按一行报高度；第一遍排版按一行摆好、画到屏幕上，
 * 画的时候它才拿到宽度、发现该更高，再要求重排——于是先挤在一起、下一刻又弹开（展开技能、切换分页时整页都在闪）。
 * 这里在同一次排版里接着检查：有文字框的高度与它在当前宽度下该有的高度对不上，就把它标脏再排一遍，
 * 排对了才画。最多重复几次（出现竖向滚动条会让宽度再变一次），不会死循环。
 */
internal class SessionInfoScrollPane(view: Component) : JBScrollPane(view) {
    override fun validateTree() {
        super.validateTree()
        repeat(MAX_EXTRA_PASSES) {
            val stale = UIUtil.uiTraverser(viewport.view).filter(JTextArea::class.java)
                .filter { it.lineWrap && it.isVisible && it.width > 0 && it.height != it.preferredSize.height }
                .toList()
            if (stale.isEmpty()) return
            stale.forEach { it.invalidate() }
            super.validateTree()
        }
    }

    /** 测试用：没有窗口也能跑一轮排版，相当于界面刷新前的那一次排版。 */
    internal fun layOutOnce() = synchronized(treeLock) { validateTree() }

    private companion object {
        const val MAX_EXTRA_PASSES = 3
    }
}
