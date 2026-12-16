package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.ColorUtil
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import java.awt.AlphaComposite
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

/**
 * 什么时候显示终端正文里的大号按钮。纯状态，不碰 Swing，便于测试。
 *
 * - 设置关掉了、或按钮本身不占位（功能关闭）：不显示；
 * - 钉住（例如正在录音）：一直显示；
 * - 否则鼠标在终端区域里（按钮本身也在这块区域里）时显示；拖选文字时让开。
 */
internal data class HoverShortcutVisibility(
    val overTerminal: Boolean = false,
    val selectingText: Boolean = false,
) {
    fun shown(enabled: Boolean, toolVisible: Boolean, pinned: Boolean): Boolean = when {
        !enabled || !toolVisible -> false
        pinned -> true
        selectingText -> false
        else -> overTerminal
    }
}

/**
 * 大按钮放在哪：只由可放区域 [area] 和用户拖到的位置 [position] 决定，不看听写条、「回到底部」箭头此刻在不在。
 * 它们出现、消失都不挪动按钮——曾经贴着听写条摆，一开始录音按钮就被挤上去，正要点停止时点了个空。
 *
 * - 没拖过：底部正中，离可放区域底边 [bottomReserve]，这段高度预先让给听写条和「回到底部」那一行，它们出现时也不重叠；
 * - 拖过：按钮中心落在比例位置上；拖到的地方可能和它们重叠，大按钮在最上层，照样点得到。
 * 按钮整个留在区域里：终端缩小后比例位置贴边，也不会出界。
 *
 * 唯一不能放的是 [keepOut]（右上角的图标组）：大按钮压在上面会挡住那排小按钮。落进去时挪到它下方或左侧，取离想放的位置近的一边；
 * 图标组变宽（例如出现审查结果）把原来的位置盖住时也一样让开。拖动时也按这条摆，所以拖不进去，只会沿着它的边滑。
 */
internal fun hoverShortcutBounds(
    area: Rectangle,
    size: Dimension,
    bottomReserve: Int,
    position: ShortcutPosition?,
    keepOut: Rectangle? = null,
): Rectangle {
    val centerX = if (position != null) area.x + position.x * area.width else area.x + area.width / 2.0
    val centerY = if (position != null) area.y + position.y * area.height else area.y + area.height - bottomReserve - size.height / 2.0
    val wanted = inside(area, size, (centerX - size.width / 2.0).roundToInt(), (centerY - size.height / 2.0).roundToInt())
    if (keepOut == null || keepOut.isEmpty || !wanted.intersects(keepOut)) return wanted
    val below = inside(area, size, wanted.x, keepOut.y + keepOut.height)
    val left = inside(area, size, keepOut.x - size.width, wanted.y)
    // 终端太小、两边都让不开时，宁可压着图标组也要留在终端里
    return listOf(below, left).filter { !it.intersects(keepOut) }
        .minByOrNull { (it.x - wanted.x).toLong() * (it.x - wanted.x) + (it.y - wanted.y).toLong() * (it.y - wanted.y) } ?: wanted
}

/** 左上角放在 ([x], [y]) 的按钮，整个挪进 [area] 里。 */
private fun inside(area: Rectangle, size: Dimension, x: Int, y: Int): Rectangle =
    Rectangle(
        x.coerceAtMost(area.x + area.width - size.width).coerceAtLeast(area.x),
        y.coerceAtMost(area.y + area.height - size.height).coerceAtLeast(area.y),
        size.width,
        size.height,
    )

/** [hoverShortcutBounds] 的反过来：按钮现在的位置在区域里是哪个比例位置（拖动时由想放的位置算，再交给它摆进区域）。 */
internal fun shortcutPositionOf(bounds: Rectangle, area: Rectangle): ShortcutPosition =
    ShortcutPosition(
        if (area.width > 0) ((bounds.centerX - area.x) / area.width).coerceIn(0.0, 1.0) else 0.5,
        if (area.height > 0) ((bounds.centerY - area.y) / area.height).coerceIn(0.0, 1.0) else 0.5,
    )

/**
 * 终端正文底部正中的大号按钮：图标组里某个常用按钮（目前是语音听写）的副本，样子、说明、点击都取自同一个 [tool]，
 * 两处永远一致。鼠标在终端里时半透明地出来，移到它上面变实，离开终端后藏起；[HoverShortcut.shortcutPinned] 时一直在。
 *
 * 平台没有「悬停才出现的浮动圆形按钮」现成组件（ActionButton 最大按工具栏尺寸画、不能半透明），所以按 [ToolPill] 的画法放大成圆形，
 * 颜色全部取主题色。鼠标在不在终端里由标签页用平台的 HoverListener 挂在整个终端区域上判断（含图标组、大按钮等浮层），
 * 转来 [terminalEntered] / [terminalExited]；这里不自己计时复查，也不挂全局 AWT 监听。
 *
 * 按住拖动可以换位置（移动超过几个像素才算拖，轻点仍是点击），松手时交给 [HoverShortcut.moveShortcut] 保存；
 * 右键可恢复默认位置。摆放由标签页布局时调 [place]，规则见 [hoverShortcutBounds]。
 */
internal class HoverShortcutButton(
    private val tool: SessionTool,
    private val shortcut: HoverShortcut,
    /** 悬停说明的弹窗；测试里换成计数的假实现。 */
    tipWindow: TipWindow = platformTipWindow(preferAbove = true),
) : JComponent() {
    var state: ToolState = tool.state()
        private set
    private var visibility = HoverShortcutVisibility()
    private var pressed = false
    private val tip = ToolHoverTip(this, tipWindow)

    /** 鼠标在按钮上：只决定颜色深浅与悬停说明；显不显示看 [visibility]。 */
    private var hovered = false

    /** 上次布局给的可放区域、默认位置让出的底部高度、不能放的区域（右上角图标组）；拖动时按它们重新摆。 */
    private var area: Rectangle? = null
    private var bottomReserve = 0
    private var keepOut: Rectangle? = null

    /** 左键按下的位置（按钮内坐标）；拖动时按它算移动了多少。 */
    private var pressAt: Point? = null

    /** 正在拖的位置：松手前只在这个标签里生效，松手才保存（拖动中每一步都保存会让所有终端跟着重排）。 */
    private var dragPosition: ShortcutPosition? = null

    /** 开着的右键菜单；开着时按钮不藏。 */
    private var menu: JBPopup? = null

    init {
        isOpaque = false
        tip.setContent(state.title, state.description)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(event: MouseEvent) {
                    hovered = true
                    // 说明只在没拖的时候出：拖到一半鼠标停在按钮上，不该弹出来挡视线
                    if (dragPosition == null) tip.hoverStarted()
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
                    // 右键菜单：macOS、Linux 在按下时触发，Windows 在松开时触发，两处都要看
                    if (event.isPopupTrigger) return showMenu(event)
                    if (!SwingUtilities.isLeftMouseButton(event)) return
                    pressAt = event.point
                    // 收尾中点不了，但可以拖
                    pressed = state.enabled
                    repaint()
                }

                override fun mouseReleased(event: MouseEvent) {
                    if (event.isPopupTrigger) return showMenu(event)
                    val dropped = dragPosition
                    val click = pressed && dropped == null && contains(event.point)
                    pressed = false
                    pressAt = null
                    repaint()
                    if (dropped != null) {
                        // 存按钮实际摆到的位置，而不是鼠标想放的位置：想放的地方可能在图标组里或终端外，摆的时候已经让开了。
                        // 先保存再清掉：保存会刷新所有终端，这个标签随即按保存的位置摆，不会闪回原处
                        shortcut.moveShortcut(area?.let { shortcutPositionOf(bounds, it) } ?: dropped)
                        dragPosition = null
                        relayout()
                        // 拖的时候一直显示；松手时鼠标若已在终端外，就按平常的规则藏起
                        applyVisibility()
                    }
                    if (click) tool.perform(this@HoverShortcutButton)
                }
            },
        )
        addMouseMotionListener(
            object : MouseAdapter() {
                override fun mouseDragged(event: MouseEvent) {
                    val start = pressAt ?: return
                    val area = area ?: return
                    if (dragPosition == null && start.distance(event.point) < JBUI.scale(DRAG_THRESHOLD)) return
                    pressed = false
                    tip.hide()
                    val wanted = Rectangle(x + event.x - start.x, y + event.y - start.y, width, height)
                    dragPosition = shortcutPositionOf(wanted, area)
                    relayout()
                }
            },
        )
        refresh()
    }

    /**
     * 标签页布局时调用：在可放区域 [area] 里按当前位置摆好，[bottomReserve] 是默认位置要让出的底部高度，
     * [keepOut] 是不能放的区域（右上角图标组，含一圈间距）。
     */
    fun place(area: Rectangle, bottomReserve: Int, keepOut: Rectangle? = null) {
        this.area = Rectangle(area)
        this.bottomReserve = bottomReserve
        this.keepOut = keepOut?.let(::Rectangle)
        bounds = hoverShortcutBounds(area, preferredSize, bottomReserve, dragPosition ?: shortcut.shortcutPosition(), keepOut)
    }

    private fun relayout() {
        area?.let { place(it, bottomReserve, keepOut) }
    }

    /**
     * 右键菜单。菜单弹在鼠标处、盖住鼠标，平台会当作鼠标离开了终端；菜单开着时按钮按钉住处理（见 [applyVisibility]），
     * 否则按钮一藏，菜单里的「恢复默认位置」就挂在一个已不在屏幕上的按钮上。选中后直接执行，不经平台动作系统
     * （那要从按钮取上下文，按钮不在屏幕上时会被跳过）。
     */
    private fun showMenu(event: MouseEvent) {
        pressed = false
        pressAt = null
        tip.hide()
        val reset = ImuxBundle.message("terminal.shortcut.reset.position")
        val popup = JBPopupFactory.getInstance().createListPopup(
            object : BaseListPopupStep<String>(null, listOf(reset)) {
                // 没拖过时恢复无事可做：灰着
                override fun isSelectable(value: String?) = shortcut.shortcutPosition() != null

                override fun onChosen(selectedValue: String?, finalChoice: Boolean): PopupStep<*>? = doFinalStep { resetPosition() }
            },
        )
        menu = popup
        popup.addListener(
            object : JBPopupListener {
                override fun onClosed(event: LightweightWindowEvent) {
                    if (menu === popup) menu = null
                    applyVisibility()
                }
            },
        )
        popup.show(RelativePoint(event))
    }

    /** 恢复默认位置：清掉保存的位置并立即按默认位置摆（其它终端由保存触发的刷新各自重摆）。 */
    internal fun resetPosition() {
        shortcut.moveShortcut(null)
        relayout()
    }

    fun terminalEntered() {
        setVisibility(visibility.copy(overTerminal = true))
    }

    fun terminalExited() {
        setVisibility(visibility.copy(overTerminal = false))
    }

    /**
     * 是否在终端里拖选文字，按终端文字区最近一次鼠标事件定：拖着移动是 true，不按键地移动或松开是 false。
     * 只看最近一次，不记「按下到松开」之间的过程：拖选中途切走窗口收不到松开时，回来一动鼠标就自然恢复。
     * （拖大按钮本身换位置是另一回事，见 [dragPosition]。）
     */
    fun selectingText(active: Boolean) {
        setVisibility(visibility.copy(selectingText = active))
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
            // 正拖着它换位置、开着它的右键菜单时也不藏：鼠标拖出终端、被菜单盖住时平台都会报「离开」
            pinned = shortcut.shortcutPinned() || dragPosition != null || menu != null,
        )
        if (isVisible != shown) {
            isVisible = shown
            if (!shown) {
                tip.hide()
                pressed = false
                pressAt = null
                dragPosition = null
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
        /** 按住后移动超过这么多（像素，按缩放）才算拖，免得想点的时候手一抖就挪了位置。 */
        const val DRAG_THRESHOLD = 5
        const val IDLE_ALPHA = 0.6f
    }
}
