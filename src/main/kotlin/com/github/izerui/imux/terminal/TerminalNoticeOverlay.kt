package com.github.izerui.imux.terminal

import com.github.izerui.imux.icons.NoticeTone
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Graphics
import java.awt.MouseInfo
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * 终端顶部叠放的提示条。放在终端上方的图层里，只盖住终端顶部几行，不改变终端尺寸，TUI 不会重新排版。
 *
 * 规则在 [NoticeStack]；这里负责画出来、按真实时间倒数：标签页看不见时不倒数。
 * 鼠标停在提示条上不影响倒数（纯通知看过就走），只有停在带链接的那条一次性提示上时它自己暂停，免得要点时消失。
 * `onChanged` 在提示增减后调用，编辑器据此重新布局并刷新结果 chip。
 *
 * 各来源在编辑器构造期间就会发第一批提示（例如重建编辑器时轨迹已经是失败状态），那时编辑器的字段还没初始化完，
 * 回调进去会空指针。所以 `start()` 之前只记进 [NoticeStack]，不建行也不回调；编辑器初始化完成后调用 `start()` 再画。
 */
/** 一行提示的画法。生产用平台的编辑器通知条（[platformNoticeView]）；测试里平台配色服务起不来，换成普通组件。 */
internal interface NoticeView {
    val component: JComponent

    /** [keepEnd] 为 true 时放不下就从前面省略，见 [Notice.keepEnd]。 */
    fun setText(text: String, keepEnd: Boolean = false)

    fun setIcon(icon: Icon)

    fun addAction(text: String, run: (JComponent) -> Unit)

    fun setCloseAction(run: () -> Unit)
}

/** 顶部提示条与底部语音听写条共用同一个最小行高 [NOTICE_HEIGHT]。 */
private class CompactNoticePanel(
    status: EditorNotificationPanel.Status,
) : EditorNotificationPanel(status) {
    init {
        border = JBUI.Borders.empty(2, 12)
    }

    override fun getPreferredSize(): java.awt.Dimension =
        super.getPreferredSize().apply { height = maxOf(height, JBUI.scale(NOTICE_HEIGHT)) }

    private var fullText = ""
    private var keepEnd = false

    fun updateText(value: String, keepEnd: Boolean) {
        fullText = value
        this.keepEnd = keepEnd
        // The native copyable label owns the mouse events, not its outer panel.
        myTextLabel.toolTipText = value
        showFitted()
    }

    /** 文字标签在平台通知条里占 BorderLayout 的中间，宽度就是剩下能用的全部宽度；每次排版后按它重算。 */
    override fun doLayout() {
        super.doLayout()
        showFitted()
    }

    private fun showFitted() {
        val shown =
            if (!keepEnd || myTextLabel.width <= 0) {
                fullText
            } else {
                val metrics = myTextLabel.getFontMetrics(myTextLabel.font)
                val insets = myTextLabel.insets
                val iconWidth = myTextLabel.icon?.let { it.iconWidth + myTextLabel.iconTextGap } ?: 0
                // 右侧留一点空：文字不贴着链接与 ×，看得出后面还会接着出字
                val available = myTextLabel.width - insets.left - insets.right - iconWidth - JBUI.scale(KEEP_END_GAP)
                fitTail(fullText) { metrics.stringWidth(it) <= available }
            }
        // 只在变了时设：设文字会触发重新排版，相同的值不再设，排版不会来回循环。
        if (text != shown) text(shown)
    }
}

/** 从前面省略的文字在右侧留出的空白（未缩放）。 */
private const val KEEP_END_GAP = 24

/** 提示条的最小行高（未缩放）：顶部各类提示与底部语音听写条统一为同一高度。 */
internal const val NOTICE_HEIGHT = 32

internal fun platformNoticeView(tone: NoticeTone): NoticeView =
    object : NoticeView {
        private val panel =
            CompactNoticePanel(
                when (tone) {
                    NoticeTone.WARNING -> EditorNotificationPanel.Status.Warning
                    NoticeTone.INFO -> EditorNotificationPanel.Status.Info
                    NoticeTone.SUCCESS -> EditorNotificationPanel.Status.Success
                    NoticeTone.LIVE -> EditorNotificationPanel.Status.Error
                },
            )
        override val component: JComponent get() = panel

        override fun setText(text: String, keepEnd: Boolean) {
            panel.updateText(text, keepEnd)
        }

        override fun setIcon(icon: Icon) {
            panel.icon(icon)
        }

        override fun addAction(text: String, run: (JComponent) -> Unit) {
            lateinit var label: HyperlinkLabel
            label = panel.createActionLabel(text) { run(label) }
        }

        override fun setCloseAction(run: () -> Unit) {
            panel.setCloseAction(run)
        }
    }

internal class TerminalNoticeOverlay(
    parent: Disposable,
    private val onChanged: () -> Unit,
    private val viewFactory: (NoticeTone) -> NoticeView = ::platformNoticeView,
) : Disposable {
    private val stack = NoticeStack()

    /** 见 [NoticeStack.useDismissalStore]。 */
    fun useDismissalStore(store: MutableMap<NoticeSource, String>) = stack.useDismissalStore(store)
    private var rows: List<NoticeRow> = emptyList()
    private var lastTick = 0L
    private var started = false
    private val timer = Timer(TICK_MILLIS) { tick() }

    val component: JComponent =
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            isVisible = false
        }

    init {
        Disposer.register(parent, this)
        // 倒数只在看得见时进行：看不见时停掉定时器，重新显示时接着倒数
        component.addHierarchyListener { event ->
            val showingChanged = event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L
            if (showingChanged && component.isShowing && started && stack.hasCountdown() && !timer.isRunning) {
                lastTick = System.currentTimeMillis()
                timer.start()
            }
        }
    }

    fun sink(source: NoticeSource): NoticeSink =
        object : NoticeSink {
            override fun persistent(notice: Notice?) {
                stack.setPersistent(source, notice)
                render()
            }

            override fun flash(notice: Notice) {
                stack.flash(source, notice)
                render()
            }
        }

    fun isShowing(source: NoticeSource): Boolean = stack.visible().any { it.source == source }

    /** 编辑器初始化完成后调用一次，画出此前积下的提示。 */
    fun start() {
        if (started) return
        started = true
        render()
    }

    private fun render() {
        if (!started) return
        val shown = stack.visible()
        val sameRows = rows.size == shown.size && rows.zip(shown).all { (row, notice) -> row.canShow(notice) }
        if (sameRows) {
            rows.zip(shown).forEach { (row, notice) -> row.update(notice) }
        } else {
            val reusable = rows.associateBy { it.id }
            rows = shown.map { notice -> reusable[notice.id]?.takeIf { it.canShow(notice) } ?: NoticeRow(notice) }
            rows.zip(shown).forEach { (row, notice) -> row.update(notice) }
            component.removeAll()
            rows.forEach(component::add)
            component.isVisible = rows.isNotEmpty()
            component.revalidate()
            onChanged()
        }
        component.repaint()
        if (stack.hasCountdown()) {
            if (!timer.isRunning) {
                lastTick = System.currentTimeMillis()
                timer.start()
            }
        } else {
            timer.stop()
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastTick
        lastTick = now
        if (!component.isShowing) {
            timer.stop()
            return
        }
        stack.tick(elapsed, held = heldSource())
        render()
    }

    /** 鼠标停着的那一行，若是带链接的一次性提示就返回它的来源；纯通知不因悬停而停住。 */
    private fun heldSource(): NoticeSource? {
        val point = MouseInfo.getPointerInfo()?.location ?: return null
        SwingUtilities.convertPointFromScreen(point, component)
        if (!component.contains(point)) return null
        return rows.firstOrNull { it.isVisible && it.bounds.contains(point) }?.takeIf { it.holdsOnHover }?.source
    }

    override fun dispose() {
        timer.stop()
    }

    /** 一行提示：平台的编辑器通知条（颜色、图标、链接、× 都是原生的），一次性提示底部画倒数线。 */
    private inner class NoticeRow(first: ShownNotice) : JPanel(BorderLayout()) {
        val id = first.id
        val source = first.source
        val holdsOnHover get() = flash && actions.isNotEmpty()
        private val actionTexts = first.notice.actions.map { it.text }
        private val closable = first.notice.closable
        private var actions = first.notice.actions
        private var onClose = first.notice.onClose
        private var remaining = 1f
        private var flash = first.flash
        private var countdown: Float? = null
        private val progressBar = first.notice.progress?.let { sessionProgressBar() }
        private val view =
            viewFactory(if (progressBar != null) NoticeTone.SUCCESS else first.notice.tone).apply {
                first.notice.actions.forEachIndexed { index, action ->
                    // 提示行会复用，点击时读取最新动作，避免保留更新前的会话身份。
                    addAction(action.text) { anchor -> actions[index].run(anchor) }
                }
                if (first.notice.closable) {
                    setCloseAction {
                        // 先读出来：收起后提示行可能被换掉，读的仍是按下 × 那一刻这条提示的动作
                        val close = onClose
                        stack.dismiss(source)
                        render()
                        close?.invoke()
                    }
                }
            }

        init {
            isOpaque = false
            if (progressBar == null) {
                add(view.component, BorderLayout.CENTER)
            } else {
                progressBar.add(view.component, BorderLayout.CENTER)
                add(progressBar, BorderLayout.CENTER)
            }
        }

        fun canShow(notice: ShownNotice): Boolean =
            notice.id == id && notice.notice.actions.map { it.text } == actionTexts && notice.notice.closable == closable &&
                (notice.notice.progress != null) == (progressBar != null)

        fun update(notice: ShownNotice) {
            actions = notice.notice.actions
            onClose = notice.notice.onClose
            view.setText(notice.notice.text, notice.notice.keepEnd)
            view.setIcon(notice.notice.icon ?: defaultIcon(notice.notice.tone))
            flash = notice.flash
            countdown = notice.notice.countdown
            remaining = countdown ?: notice.remainingFraction
            progressBar?.apply {
                isIndeterminate = notice.notice.progress?.percent == null
                value = notice.notice.progress?.percent ?: 0
                toolTipText = com.github.izerui.imux.ImuxBundle.message("progress.estimate")
            }
        }

        override fun paintChildren(g: Graphics) {
            super.paintChildren(g)
            // 倒数线一律 2 像素，与上报进度的进度线（SessionProgressBar）同样粗细。
            // 一次性提示的自动收起倒数用实色；常驻提示自带的倒计时（如听写放入前的等待）用户一直盯着文字看，再调成半透明。
            if (!flash && countdown == null) return
            val subtle = !flash
            g.color = if (subtle) ColorUtil.withAlpha(StatusColors.ONLINE, SUBTLE_COUNTDOWN_ALPHA) else StatusColors.ONLINE
            val thickness = JBUI.scale(COUNTDOWN_THICKNESS)
            g.fillRect(0, height - thickness, (width * remaining).toInt(), thickness)
        }
    }

    private companion object {
        const val TICK_MILLIS = 200

        /** 倒数线粗细（未缩放），与进度线相同。 */
        const val COUNTDOWN_THICKNESS = 2

        /** 常驻提示倒数线的不透明度：看得出在走，但不抢文字的注意力。 */
        const val SUBTLE_COUNTDOWN_ALPHA = 0.45

        fun defaultIcon(tone: NoticeTone): Icon =
            when (tone) {
                NoticeTone.WARNING -> AllIcons.General.Warning
                NoticeTone.INFO -> AllIcons.General.Information
                NoticeTone.SUCCESS -> AllIcons.Status.Success
                NoticeTone.LIVE -> AllIcons.General.Error
            }
    }
}

/** 结果 chip 在图标组里放多少：完整文案、短文案、只留图标、放不下就藏起来。 */
internal enum class ChipFit { FULL, SHORT, ICON, HIDDEN }

/** 一个按钮只放图标与带字时的宽度；[labelled] 为 null 表示此刻没有字。[pinned] 的字最后才收（结对伙伴名）。 */
internal data class PillWidth(val icon: Int, val labelled: Int?, val pinned: Boolean = false)

/** 结果 chip 各种放法的宽度，都已含 chip 与按钮之间的间距和分隔线。 */
internal data class ChipWidths(val full: Int, val short: Int, val icon: Int)

internal data class StripFit(val labelled: Set<Int>, val chip: ChipFit)

/**
 * 图标组按实际宽度逐级收缩，用户最在意的结对伙伴名最后才收：
 * 结果完整 → 结果短文案 → 从右往左收其它功能的字 → 结果只留图标 → 收起结果 → 最后收伙伴名。
 * 按钮本身（图标）始终保留；全收完仍放不下时返回最紧的那一档，由调用方让它盖住一点提问导航横线列。
 *
 * [chrome] 是底板左右内边距，[gap] 是按钮之间的间距。
 */
internal fun stripFit(
    available: Int,
    chrome: Int,
    gap: Int,
    pills: List<PillWidth>,
    chip: ChipWidths?,
): StripFit {
    fun width(fit: StripFit): Int {
        val buttons = pills.withIndex().sumOf { (i, pill) -> if (i in fit.labelled) pill.labelled ?: pill.icon else pill.icon }
        val chipWidth =
            when (fit.chip) {
                ChipFit.FULL -> chip?.full ?: 0
                ChipFit.SHORT -> chip?.short ?: 0
                ChipFit.ICON -> chip?.icon ?: 0
                ChipFit.HIDDEN -> 0
            }
        return chrome + buttons + gap * (pills.size - 1).coerceAtLeast(0) + chipWidth
    }
    val withText = pills.indices.filter { pills[it].labelled != null }.toSet()
    val shown = if (chip != null) ChipFit.FULL else ChipFit.HIDDEN
    val short = if (chip != null) ChipFit.SHORT else ChipFit.HIDDEN
    val steps = mutableListOf(StripFit(withText, shown), StripFit(withText, short))
    var current = withText
    for (i in pills.indices.reversed()) {
        if (i in current && !pills[i].pinned) {
            current = current - i
            steps += StripFit(current, short)
        }
    }
    if (chip != null) steps += StripFit(current, ChipFit.ICON)
    steps += StripFit(current, ChipFit.HIDDEN)
    steps += StripFit(emptySet(), ChipFit.HIDDEN)
    return steps.firstOrNull { width(it) <= available } ?: steps.last()
}

/**
 * 浮动图标组里的一个按钮：平时只是图标；功能开着或有事时是「图标＋短字」并带浅色底，颜色与顶部提示条同源。
 * 悬停显示 [ToolHoverTip]（内容随状态实时刷新）；点击交给 [SessionTool.perform]。
 */
internal class ToolPill(
    val tool: SessionTool,
    val pinned: Boolean = false,
    tipWindow: TipWindow? = null,
    val shown: () -> Boolean = { (tool as? ToolVisibility)?.visible() ?: true },
) : JComponent() {
    var state: ToolState = tool.state()
        private set
    private var showLabel = true
    private var hovered = false
    private var pressed = false
    private val tip = if (tipWindow != null) ToolHoverTip(this, tipWindow) else ToolHoverTip(this)

    init {
        isOpaque = false
        font = JBUI.Fonts.label()
        tip.setContent(state.title, state.description)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseEntered(event: MouseEvent) {
                    hovered = true
                    tip.hoverStarted()
                    repaint()
                }

                override fun mouseExited(event: MouseEvent) {
                    hovered = false
                    pressed = false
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
                    if (click) tool.perform(this@ToolPill)
                }
            },
        )
    }

    /** 按功能的最新状态刷新；宽度变了返回 true，由图标组决定要不要重新布局。 */
    fun update(): Boolean {
        val next = tool.state()
        if (next == state) return false
        val before = preferredSize.width
        state = next
        // 正在看的说明原地刷新，不关闭（审查进度每秒都在变）
        tip.setContent(next.title, next.description)
        repaint()
        return preferredSize.width != before
    }

    fun showLabel(show: Boolean) {
        if (showLabel == show) return
        showLabel = show
        revalidate()
        repaint()
    }

    /** 只放图标时的宽度。 */
    fun iconWidth(): Int = JBUI.scale(SIZE)

    /** 带字时的宽度；此刻没有字时为 null。 */
    fun labelledWidth(): Int? {
        val label = state.label ?: return null
        return JBUI.scale(PAD_LEFT + PAD_RIGHT + GAP) + state.icon.iconWidth + getFontMetrics(font).stringWidth(label)
    }

    private val labelVisible get() = showLabel && state.label != null

    override fun getPreferredSize(): java.awt.Dimension =
        java.awt.Dimension(if (labelVisible) labelledWidth()!! else iconWidth(), JBUI.scale(SIZE))

    override fun getMinimumSize() = preferredSize

    override fun getMaximumSize() = preferredSize

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as java.awt.Graphics2D
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g.paintToolButtonFrame(width, height, colors())
            val icon = if (state.enabled) state.icon else com.intellij.openapi.util.IconLoader.getDisabledIcon(state.icon)
            val iconY = (height - icon.iconHeight) / 2
            if (labelVisible) {
                val x = JBUI.scale(PAD_LEFT)
                icon.paintIcon(this, g, x, iconY)
                g.font = font
                g.color = if (state.enabled) UIUtil.getLabelForeground() else UIUtil.getLabelDisabledForeground()
                val metrics = g.fontMetrics
                val textY = (height - metrics.height) / 2 + metrics.ascent
                g.drawString(state.label!!, x + icon.iconWidth + JBUI.scale(GAP), textY)
            } else {
                icon.paintIcon(this, g, (width - icon.iconWidth) / 2, iconY)
            }
        } finally {
            g.dispose()
        }
    }

    /** 有状态时用提示条同源的底色与描边；没有状态时按普通工具栏按钮的悬停、按下、选中处理。 */
    private fun colors(): Pair<java.awt.Color?, java.awt.Color?> {
        val tone = state.tone
        if (tone != null) {
            val (fill, line) = tone.pillColors()
            return (if (pressed || hovered) line else fill) to line
        }
        return toolButtonColors(state.enabled, pressed || state.selected, hovered)
    }

    override fun removeNotify() {
        tip.hide()
        super.removeNotify()
    }

    internal val hoverTip get() = tip

    private companion object {
        const val SIZE = TOOL_BUTTON_SIZE
        const val PAD_LEFT = 8
        const val PAD_RIGHT = 10
        const val GAP = 6
    }
}

/** 图标组按钮的边长与圆角；同样外观的按钮（压缩上下文）共用，免得两边各写一个数、改一边漏一边。 */
internal const val TOOL_BUTTON_SIZE = 28
internal const val TOOL_BUTTON_ARC = 12

/**
 * 没有状态色时，图标组按钮的底色与描边：平时什么都不画，悬停、按下用平台工具栏按钮的颜色，置灰时不画。
 * 图标组按钮和压缩上下文按钮共用这一份，交互手感保持一致。
 */
internal fun toolButtonColors(enabled: Boolean, pressed: Boolean, hovered: Boolean): Pair<java.awt.Color?, java.awt.Color?> = when {
    !enabled -> null to null
    pressed -> JBUI.CurrentTheme.ActionButton.pressedBackground() to JBUI.CurrentTheme.ActionButton.pressedBorder()
    hovered -> JBUI.CurrentTheme.ActionButton.hoverBackground() to JBUI.CurrentTheme.ActionButton.hoverBorder()
    else -> null to null
}

/** 按 [toolButtonColors] 或状态色给出的底色与描边画圆角框；两者为 null 时各自不画。 */
internal fun java.awt.Graphics2D.paintToolButtonFrame(width: Int, height: Int, colors: Pair<java.awt.Color?, java.awt.Color?>) {
    val arc = JBUI.scale(TOOL_BUTTON_ARC)
    val (fill, line) = colors
    if (fill != null) {
        color = fill
        fillRoundRect(0, 0, width, height, arc, arc)
    }
    if (line != null) {
        color = line
        drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
    }
}

/** 有状态的按钮用提示条同源的底色与描边（图标组按钮与终端里的大按钮共用）。 */
internal fun NoticeTone.pillColors(): Pair<java.awt.Color, java.awt.Color> = when (this) {
    NoticeTone.SUCCESS -> JBUI.CurrentTheme.Banner.SUCCESS_BACKGROUND to JBUI.CurrentTheme.Banner.SUCCESS_BORDER_COLOR
    NoticeTone.INFO -> JBUI.CurrentTheme.Banner.INFO_BACKGROUND to JBUI.CurrentTheme.Banner.INFO_BORDER_COLOR
    NoticeTone.WARNING -> JBUI.CurrentTheme.Banner.WARNING_BACKGROUND to JBUI.CurrentTheme.Banner.WARNING_BORDER_COLOR
    // 红框：麦克风录音中、喇叭开着，与结对的绿框同一种「开着就有框」
    NoticeTone.LIVE -> JBUI.CurrentTheme.Banner.ERROR_BACKGROUND to JBUI.CurrentTheme.Banner.ERROR_BORDER_COLOR
}

/**
 * 终端右上角的浮动图标组：左边是可选的上一轮审查结果 chip，右边是一排功能按钮。
 * 底色与会话轨迹卡片相同；宽度不够时由 [fit] 按 [stripFit] 逐级收字，按钮本身始终保住。
 */
internal class TerminalToolStrip(
    val chip: ResultChip,
    private val pills: List<ToolPill>,
    /** 双轨小表里上下文那条用这个智能体的品牌色；null 时用次要文字灰。 */
    agentType: com.github.izerui.imux.model.AgentType? = null,
    /**
     * 图标组之外、跟着这些按钮走的副本（终端底部的大麦克风按钮）：图标组每次刷新时一起刷新。
     * 这样什么时候该刷新只有一处说了算，副本不用自己再列一遍要听哪些变化（曾因此漏了切换界面语言）。
     */
    private val followers: List<() -> Unit> = emptyList(),
    /**
     * 「压缩上下文」：往这个会话的终端发 `/compact`，发出去了返回 true。只有有这条命令的家（[com.github.izerui.imux.model.AgentType.hasCompactCommand]）
     * 才传；null 时小表后面不放按钮（Freehand 没有这条命令）。
     */
    private val compact: (() -> Boolean)? = null,
) {
    private fun separatorLine() =
        JPanel().apply {
            isOpaque = true
            background = JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
            preferredSize = JBUI.size(1, 16)
            minimumSize = preferredSize
            maximumSize = preferredSize
            alignmentY = JComponent.CENTER_ALIGNMENT
        }
    private val separator = separatorLine()
    private val chipGap = javax.swing.Box.createRigidArea(JBUI.size(GAP, 0))
    private var separatorGap: java.awt.Component? = null
    private val gaps = mutableMapOf<ToolPill, java.awt.Component>()

    /** 上下文占比和缓存倒计时；null 时整组不显示（终端没在运行、没读到记录、设置里关掉）。 */
    private var meter: SessionMeter? = null

    /** 审查结果之后、功能按钮之前的双轨小表（与会话信息弹窗同一设计「双轨同框」的紧凑版），两侧用竖线隔开。 */
    private val stripMeter = StripMeter(agentType).apply {
        alignmentY = JComponent.CENTER_ALIGNMENT
        isVisible = false
    }
    /**
     * 紧跟在双轨小表后面的「压缩上下文」按钮（与会话信息弹窗里那个同一个组件，大小、圆角、悬停底色都和这一排的功能按钮一样）：小表在它才在，上下文过了建议压缩的门槛铺品牌色底。
     * 小表只在终端运行、读到用量时出现，所以按钮出现时终端一定在跑；没发出去（终端刚退出、还没就绪）时在按钮下面弹一句说明，可再点。
     */
    private val compactButton = if (compact == null || agentType == null) null else CompactIconButton(
        agentType,
        com.intellij.util.IconUtil.colorize(AllIcons.General.CollapseComponent, com.github.izerui.imux.icons.AgentBrand.accent(agentType)),
    ).apply {
        getAccessibleContext().accessibleName = com.github.izerui.imux.ImuxBundle.message("session.info.compact")
        toolTipText = com.github.izerui.imux.ImuxBundle.message("session.info.compact.tip", agentType.displayName)
        alignmentY = JComponent.CENTER_ALIGNMENT
        isVisible = false
        addActionListener { if (!compact()) compactFailed(this) }
    }
    private val compactGap = javax.swing.Box.createRigidArea(JBUI.size(GAP, 0)).apply { isVisible = false }

    private fun compactFailed(anchor: JComponent) {
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
            .createHtmlTextBalloonBuilder(
                com.github.izerui.imux.ImuxBundle.message("session.info.compact.failed"),
                com.intellij.openapi.ui.MessageType.WARNING,
                null,
            )
            .setFadeoutTime(4000)
            .createBalloon()
            .show(com.intellij.ui.awt.RelativePoint.getSouthOf(anchor), com.intellij.openapi.ui.popup.Balloon.Position.below)
    }
    private val meterSeparator = separatorLine()
    private val meterGaps = listOf(
        javax.swing.Box.createRigidArea(JBUI.size(GAP, 0)),
        javax.swing.Box.createRigidArea(JBUI.size(GAP, 0)),
    )

    /** 由 [watchPromptCache] 每秒调用；值没变就不重画，行数或读数栏宽度变了才重新布局。显不显示由 [fit] 按宽度决定。 */
    fun showMeter(next: SessionMeter?) {
        if (next == meter) return
        meter = next
        if (stripMeter.show(next)) component.revalidate()
        compactButton?.emphasized = (next?.context ?: 0.0) >= COMPACT_NEAR_LIMIT
        component.repaint()
    }

    val component: JComponent =
        TrailSurface().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            border = JBUI.Borders.empty(PADDING)
            // 顺序：审查结果（临时弹出的，永远在最左）│ 双轨小表 压缩上下文 │ 功能按钮
            add(chip)
            add(chipGap)
            add(separator)
            add(javax.swing.Box.createRigidArea(JBUI.size(GAP, 0)).also { separatorGap = it })
            add(stripMeter)
            compactButton?.let {
                add(compactGap)
                add(it)
            }
            add(meterGaps[0])
            add(meterSeparator)
            add(meterGaps[1])
            meterSeparator.isVisible = false
            meterGaps.forEach { it.isVisible = false }
            pills.forEachIndexed { i, pill ->
                if (i > 0) add(javax.swing.Box.createRigidArea(JBUI.size(GAP, 0)).also { gaps[pill] = it })
                pill.alignmentY = JComponent.CENTER_ALIGNMENT
                add(pill)
            }
        }

    /** 按 [available] 决定每个按钮带不带字、chip 怎么放，返回整组尺寸。 */
    fun fit(available: Int): java.awt.Dimension {
        val gap = JBUI.scale(GAP)
        val chipExtra = gap + separator.preferredSize.width + gap
        val chipWidths =
            if (!chip.wanted) null
            else ChipWidths(
                chip.widthFor(ChipFit.FULL) + chipExtra,
                chip.widthFor(ChipFit.SHORT) + chipExtra,
                chip.widthFor(ChipFit.ICON) + chipExtra,
            )
        val insets = component.insets
        val visible = pills.filter { it.isVisible }
        // 双轨小表的宽度排在审查结果和按钮文字之后：最多让审查结果从完整缩成短文案，
        // 再挤就会收掉按钮上的字（如结对伙伴名、手机连接）或让结果只剩图标，这时先藏起小表。
        val current = meter
        val compactWidth = compactButton?.let { gap + it.preferredSize.width } ?: 0
        val readoutWidth =
            if (current == null) 0 else stripMeter.preferredSize.width + compactWidth + gap + separator.preferredSize.width + gap
        val widths = visible.map { PillWidth(it.iconWidth(), it.labelledWidth(), it.pinned) }
        fun fitFor(space: Int) = stripFit(space, insets.left + insets.right, gap, widths, chipWidths)
        val roomy = fitFor(available)
        val squeezed = if (readoutWidth > 0) fitFor(available - readoutWidth) else roomy
        val showReadouts = readoutWidth > 0 && squeezed.labelled == roomy.labelled &&
            (squeezed.chip == roomy.chip || squeezed.chip.ordinal <= ChipFit.SHORT.ordinal)
        stripMeter.isVisible = showReadouts
        compactButton?.isVisible = showReadouts
        compactGap.isVisible = showReadouts && compactButton != null
        meterSeparator.isVisible = showReadouts
        meterGaps.forEach { it.isVisible = showReadouts }
        val fit = if (showReadouts) squeezed else roomy
        visible.forEachIndexed { i, pill -> pill.showLabel(i in fit.labelled) }
        chip.show(fit.chip)
        chipGap.isVisible = chip.isVisible
        separator.isVisible = chip.isVisible
        separatorGap?.isVisible = chip.isVisible
        return component.preferredSize
    }

    /** 只在有按钮宽度变化时重新布局；审查进行时每秒都会调用。 */
    fun refresh() {
        val resized = pills.map { pill ->
            val show = pill.shown()
            val changed = pill.isVisible != show
            pill.isVisible = show
            gaps[pill]?.isVisible = show
            pill.update() || changed
        }.any { it }
        if (resized) {
            component.revalidate()
            component.repaint()
        }
        followers.forEach { it() }
    }

    private companion object {
        const val GAP = 4
        const val PADDING = 4
    }
}

/**
 * 上一轮审查结果：图标加一句短话，点开结对编程菜单。
 * 编辑器只给出完整、简短两种文案并决定要不要显示（[wanted]）；实际放哪一种由图标组按宽度决定，完整内容在提示里。
 */
internal class ResultChip(private val onClick: (JComponent) -> Unit) : JBLabel() {
    var wanted = false
        private set
    var fullText = ""
        private set
    var shortText = ""
        private set

    init {
        border = JBUI.Borders.empty(0, 6, 0, 8)
        iconTextGap = JBUI.scale(6)
        foreground = UIUtil.getContextHelpForeground()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isVisible = false
        alignmentY = CENTER_ALIGNMENT
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(event: MouseEvent) = onClick(this@ResultChip)

                override fun mouseEntered(event: MouseEvent) {
                    foreground = UIUtil.getLabelForeground()
                }

                override fun mouseExited(event: MouseEvent) {
                    foreground = UIUtil.getContextHelpForeground()
                }
            },
        )
    }

    fun setResult(
        wanted: Boolean,
        full: String,
        short: String,
    ) {
        this.wanted = wanted
        fullText = full
        shortText = short
    }

    fun widthFor(fit: ChipFit): Int {
        val text =
            when (fit) {
                ChipFit.FULL -> fullText
                ChipFit.SHORT -> shortText
                ChipFit.ICON, ChipFit.HIDDEN -> ""
            }
        val insets = insets
        val iconWidth = icon?.iconWidth ?: 0
        val textWidth = if (text.isEmpty()) 0 else getFontMetrics(font).stringWidth(text) + iconTextGap
        return insets.left + insets.right + iconWidth + textWidth
    }

    fun show(fit: ChipFit) {
        isVisible = fit != ChipFit.HIDDEN
        val next =
            when (fit) {
                ChipFit.FULL -> fullText
                ChipFit.SHORT -> shortText
                ChipFit.ICON, ChipFit.HIDDEN -> ""
            }
        if (text != next) text = next
    }

    override fun getPreferredSize(): java.awt.Dimension = super.getPreferredSize().apply { height = JBUI.scale(28) }

    override fun getMaximumSize(): java.awt.Dimension = preferredSize
}
