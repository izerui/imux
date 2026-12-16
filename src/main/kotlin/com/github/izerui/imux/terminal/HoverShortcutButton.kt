package com.github.izerui.imux.terminal

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.ColorUtil
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import java.awt.AlphaComposite
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities

/**
 * 什么时候显示终端正文里的大号按钮。纯状态，不碰 Swing，便于测试。
 *
 * - 设置关掉了、或按钮本身不占位（功能关闭）：不显示；
 * - 钉住（例如正在录音）：一直显示；
 * - 否则鼠标在终端区域里（按钮本身也在这块区域里）时显示；拖选文字时让开。
 */
internal data class HoverShortcutVisibility(
    val overTerminal: Boolean = false,
    val dragging: Boolean = false,
) {
    fun shown(enabled: Boolean, toolVisible: Boolean, pinned: Boolean): Boolean = when {
        !enabled || !toolVisible -> false
        pinned -> true
        dragging -> false
        else -> overTerminal
    }
}

/**
 * 终端正文底部正中的大号按钮：图标组里某个常用按钮（目前是语音听写）的副本，样子、说明、点击都取自同一个 [tool]，
 * 两处永远一致。鼠标在终端里时半透明地出来，移到它上面变实，离开终端后藏起；[HoverShortcut.shortcutPinned] 时一直在。
 *
 * 平台没有「悬停才出现的浮动圆形按钮」现成组件（ActionButton 最大按工具栏尺寸画、不能半透明），所以按 [ToolPill] 的画法放大成圆形，
 * 颜色全部取主题色。鼠标在不在终端里由标签页用平台的 HoverListener 挂在整个终端区域上判断（含图标组、大按钮等浮层），
 * 转来 [terminalEntered] / [terminalExited]；这里不自己计时复查，也不挂全局 AWT 监听。
 */
internal class HoverShortcutButton(
    private val tool: SessionTool,
    private val shortcut: HoverShortcut,
) : JComponent() {
    var state: ToolState = tool.state()
        private set
    private var visibility = HoverShortcutVisibility()
    private var pressed = false
    private val tip = ToolHoverTip(this, platformTipWindow(above = true))

    /** 鼠标在按钮上：只决定颜色深浅与悬停说明；显不显示看 [visibility]。 */
    private var hovered = false

    init {
        isOpaque = false
        tip.setContent(state.title, state.description)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(event: MouseEvent) {
                    hovered = true
                    tip.hoverStarted()
                    repaint()
                }

                override fun mouseExited(event: MouseEvent) {
                    pressed = false
                    hovered = false
                    tip.hoverEnded()
                    repaint()
                }

                override fun mousePressed(event: MouseEvent) {
                    tip.hide()
                    if (!SwingUtilities.isLeftMouseButton(event) || !state.enabled) return
                    pressed = true
                    repaint()
                }

                override fun mouseReleased(event: MouseEvent) {
                    val click = pressed && contains(event.point)
                    pressed = false
                    repaint()
                    if (click) tool.perform(this@HoverShortcutButton)
                }
            },
        )
        refresh()
    }

    fun terminalEntered() {
        setVisibility(visibility.copy(overTerminal = true))
    }

    fun terminalExited() {
        setVisibility(visibility.copy(overTerminal = false))
    }

    /**
     * 是否在拖选文字，按终端文字区最近一次鼠标事件定：拖着移动是 true，不按键地移动或松开是 false。
     * 只看最近一次，不记「按下到松开」之间的过程：拖选中途切走窗口收不到松开时，回来一动鼠标就自然恢复。
     */
    fun dragging(active: Boolean) {
        setVisibility(visibility.copy(dragging = active))
    }

    /** 功能状态或设置变了：重新取样子和显不显示。 */
    fun refresh() {
        val next = tool.state()
        if (next != state) {
            state = next
            tip.setContent(next.title, next.description)
            repaint()
        }
        applyVisibility()
    }

    private fun setVisibility(next: HoverShortcutVisibility) {
        if (next == visibility) return
        visibility = next
        applyVisibility()
    }

    private fun applyVisibility() {
        val shown = visibility.shown(
            enabled = shortcut.shortcutEnabled(),
            toolVisible = (tool as? ToolVisibility)?.visible() ?: true,
            pinned = shortcut.shortcutPinned(),
        )
        if (isVisible != shown) {
            isVisible = shown
            if (!shown) {
                tip.hide()
                pressed = false
            }
        }
    }

    override fun getPreferredSize() = Dimension(JBUI.scale(SIZE), JBUI.scale(SIZE))

    override fun getMinimumSize() = preferredSize

    override fun getMaximumSize() = preferredSize

    /** 只有圆里面算按钮，四个角让给下面的终端。 */
    override fun contains(x: Int, y: Int): Boolean {
        val r = width / 2.0
        val dx = x - r
        val dy = y - height / 2.0
        return dx * dx + dy * dy <= r * r
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            // 鼠标只是在终端里：半透明，不抢正文；移到按钮上或钉住（录音中）：不透明
            val solid = hovered || shortcut.shortcutPinned()
            if (!solid) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, IDLE_ALPHA)
            val (fill, line) = colors()
            val d = minOf(width, height) - 1
            // 工具栏的悬停、按下色是半透明的，先铺一层卡片底色，免得透出下面的终端文字
            g.color = TrailSurface.BACKGROUND
            g.fillOval(0, 0, d, d)
            g.color = fill
            g.fillOval(0, 0, d, d)
            g.color = line
            g.drawOval(0, 0, d, d)
            val base = if (state.enabled) state.icon else IconLoader.getDisabledIcon(state.icon)
            val icon = if (base.iconWidth > 0) IconUtil.scale(base, this, JBUI.scale(ICON_SIZE).toFloat() / base.iconWidth) else base
            icon.paintIcon(this, g, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        } finally {
            g.dispose()
        }
    }

    /** 与图标组按钮同源：有状态（录音中的红）用提示条的底色与描边，平时用轨迹卡片的底色，悬停、按下按工具栏按钮的颜色。 */
    private fun colors(): Pair<java.awt.Color, java.awt.Color> {
        state.tone?.let { tone ->
            val (fill, line) = tone.pillColors()
            return (if (pressed || hovered) ColorUtil.mix(fill, line, 0.35) else fill) to line
        }
        return when {
            pressed && state.enabled -> JBUI.CurrentTheme.ActionButton.pressedBackground() to JBUI.CurrentTheme.ActionButton.pressedBorder()
            hovered && state.enabled -> JBUI.CurrentTheme.ActionButton.hoverBackground() to JBUI.CurrentTheme.ActionButton.hoverBorder()
            else -> TrailSurface.BACKGROUND to TrailSurface.BORDER
        }
    }

    override fun removeNotify() {
        tip.hide()
        super.removeNotify()
    }

    private companion object {
        const val SIZE = 44
        const val ICON_SIZE = 24
        const val IDLE_ALPHA = 0.6f
    }
}
