package com.github.izerui.imux.overview

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.agent.AgentProgressEvent
import com.github.izerui.imux.agent.AgentProgressKind
import com.github.izerui.imux.agent.OneShotAgentTimeoutException
import com.github.izerui.imux.agent.toolActionText
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.BrandButton
import com.github.izerui.imux.model.AgentType
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.UIUtil
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import com.intellij.icons.AllIcons
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

/**
 * 没有可展示的旧结果时的失败视图（与原型一致）：时间线骨架、「摘要生成失败」、淡红框里的失败原因、品牌色「重试」。
 * 失败原因可选中复制、按卡片宽度换行，框有最大高度、超出在框里滚动；卡片矮时先压缩骨架，重试按钮始终可见。
 */
internal fun buildErrorPanel(message: String, agent: AgentType, onRetry: () -> Unit): JComponent {
    val detail = javax.swing.JTextArea(message).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        foreground = ERROR_TEXT
        font = JBUI.Fonts.smallFont()
        border = JBUI.Borders.empty(6, 10)
    }
    val scroll = JBScrollPane(
        detail,
        ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
        ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER,
    ).apply {
        border = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
    }
    // 错误原因放进一个淡红底的圆角框；最高 ERROR_BOX_MAX，CLI 报错是整段堆栈时框里滚动，不把重试按钮挤出卡片
    val box = object : TintedBox(FAILED_BANNER_BACKGROUND, ERROR_BORDER) {
        override fun getPreferredSize() = super.getPreferredSize().also { it.height = minOf(it.height, JBUI.scale(ERROR_BOX_MAX)) }
    }.apply { add(scroll, BorderLayout.CENTER) }
    return withSkeleton(
        TrailSkeleton(agent, animated = false),
        JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            isOpaque = false
            add(centeredRow(JBLabel(ImuxBundle.message("action.overview.failed")).apply {
                font = JBUI.Fonts.label(13f).asBold()
            }), BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.empty(0, 4)
                add(box, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
            add(centeredRow(brandButton(agent, ImuxBundle.message("action.overview.notice.retry"), onRetry)), BorderLayout.SOUTH)
        },
    )
}

/** 错误原因框的最大高度（未缩放）。 */
private const val ERROR_BOX_MAX = 110

/**
 * 还没生成过轨迹：一条淡色的时间线骨架，「还没有会话轨迹」和一句说明，主按钮「生成轨迹」用智能体品牌色。
 */
internal fun buildEmptyPanel(agent: AgentType, onGenerate: () -> Unit): JComponent =
    withSkeleton(
        TrailSkeleton(agent, animated = false),
        JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(centeredRow(JBLabel(ImuxBundle.message("action.overview.empty.title")).apply { font = JBUI.Fonts.label(13f).asBold() }))
            add(Box.createVerticalStrut(JBUI.scale(4)))
            add(centeredRow(WrappingLabel(ImuxBundle.message("action.overview.empty", agent.displayName), 260).apply {
                foreground = UIUtil.getContextHelpForeground()
            }))
            add(Box.createVerticalStrut(JBUI.scale(12)))
            add(centeredRow(brandButton(agent, ImuxBundle.message("action.overview.generate"), onGenerate)))
        },
    )

/**
 * 骨架在上、说明和按钮在下。骨架放在可伸缩的中间区：卡片很矮（终端窗口小，卡片最低 140）时先压缩骨架，
 * 说明和按钮始终完整可见，不会被挤出卡片。
 */
private fun withSkeleton(skeleton: TrailSkeleton, info: JComponent): JComponent =
    JPanel(BorderLayout(0, JBUI.scale(12))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(14, 12, 14, 12)
        add(skeleton, BorderLayout.CENTER)
        add(info, BorderLayout.SOUTH)
    }

/**
 * 第一次生成、还没有旧报告：骨架上的圆点按品牌色依次亮起，下面一行写当前动作和已用秒数，再下面是「取消」。
 * [row] 由调用方按进度事件刷新。
 */
internal fun buildLoadingPanel(agent: AgentType, row: LoadingRow, onCancel: () -> Unit): JComponent =
    withSkeleton(
        TrailSkeleton(agent, animated = true),
        JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            isOpaque = false
            add(row.component, BorderLayout.CENTER)
            add(centeredRow(javax.swing.JButton(ImuxBundle.message("action.overview.cancel")).apply {
                isFocusable = false
                addActionListener { onCancel() }
            }), BorderLayout.SOUTH)
        },
    )

/** 卡片里的主按钮：品牌色底、不画回车键帽（卡片叠在终端上，回车属于终端）。 */
private fun brandButton(agent: AgentType, text: String, onClick: () -> Unit, compact: Boolean = false): JComponent =
    // 不拿焦点：卡片叠在终端上，点按钮后焦点还应留在终端里
    BrandButton(agent, text, showKey = false, compact = compact, onClick = onClick).apply { isFocusable = false }

/**
 * 时间线骨架：五行「时间 · 圆点 · 一段灰条」，示意生成出来的样子。
 * [animated] 时圆点按品牌色从上到下依次亮起，与右上角轨迹图标生成中的动画一致。
 * 计时器只在真正显示时跑（见 [runWhileShowing]）：卡片收起时组件还挂着、只是隐藏，不能让它在后台一直唤醒界面线程。
 * 区域比五行矮时整组居中、超出的部分裁掉，不撑高卡片。
 */
internal class TrailSkeleton(private val agent: AgentType, private val animated: Boolean) : JComponent() {
    /** 动画计时器；不动画时为 null。 */
    internal val ticker: javax.swing.Timer? = if (animated) runWhileShowing(this, FRAME_MS) else null

    init {
        isOpaque = false
    }

    override fun getPreferredSize() = java.awt.Dimension(JBUI.scale(240), JBUI.scale(ROW) * WIDTHS.size)

    override fun getMinimumSize() = java.awt.Dimension(0, 0)

    /** 正在亮的是第几行；不动画时为 -1。 */
    internal fun litRow(now: Long = System.currentTimeMillis()): Int =
        if (animated) ((now / STEP_MS) % (WIDTHS.size + 1)).toInt().takeIf { it < WIDTHS.size } ?: -1 else -1

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val row = JBUI.scale(ROW)
            val bar = JBUI.scale(8).toFloat()
            val dot = JBUI.scale(8)
            val timeWidth = JBUI.scale(30).toFloat()
            val dotX = JBUI.scale(42)
            val textX = JBUI.scale(60)
            val muted = ColorUtil.withAlpha(UIUtil.getLabelForeground(), 0.10)
            val dotColor = ColorUtil.withAlpha(UIUtil.getLabelForeground(), 0.22)
            val lit = litRow()
            // 宽度最多按首选宽度画、整组居中；高度不够时整组居中，上下裁掉
            val w = minOf(width, preferredSize.width)
            g2.translate((width - w) / 2, (height - row * WIDTHS.size) / 2)
            g2.clipRect(0, -(height - row * WIDTHS.size) / 2, w, height)
            WIDTHS.forEachIndexed { i, ratio ->
                val cy = i * row + row / 2
                g2.color = muted
                g2.fill(RoundRectangle2D.Float(JBUI.scale(6).toFloat(), cy - bar / 2, timeWidth, bar, bar, bar))
                g2.fill(RoundRectangle2D.Float(textX.toFloat(), cy - bar / 2, (w - textX) * ratio, bar, bar, bar))
                if (i < WIDTHS.size - 1) {
                    g2.color = dotColor
                    g2.drawLine(dotX + dot / 2, cy + dot / 2 + 1, dotX + dot / 2, cy + row - dot / 2 - 1)
                }
                if (i == lit) {
                    val accent = AgentBrand.accent(agent)
                    val halo = JBUI.scale(3)
                    g2.color = ColorUtil.withAlpha(accent, 0.25)
                    g2.fillOval(dotX - halo, cy - dot / 2 - halo, dot + halo * 2, dot + halo * 2)
                    g2.color = accent
                } else {
                    g2.color = dotColor
                }
                g2.fillOval(dotX, cy - dot / 2, dot, dot)
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val ROW = 22
        const val FRAME_MS = 100
        const val STEP_MS = 500L
        val WIDTHS = listOf(0.62f, 0.85f, 0.5f, 0.74f, 0.4f)
    }
}

/**
 * 让 [component] 在屏幕上看得见时每 [intervalMs] 毫秒重画一次，看不见（卡片收起、换了状态、标签页切走）就停。
 * 跟 `isShowing` 走，而不是挂上 / 移出界面：收起的卡片只是隐藏，组件还挂着。
 * 返回计时器供测试检查。
 */
internal fun runWhileShowing(component: JComponent, intervalMs: Int): javax.swing.Timer {
    val timer = javax.swing.Timer(intervalMs) { component.repaint() }
    component.addHierarchyListener { event ->
        if (event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
            if (component.isShowing) timer.start() else timer.stop()
        }
    }
    return timer
}

/** 淡色底 + 细描边的圆角框，失败原因放在里面。 */
private open class TintedBox(private val fill: java.awt.Color, private val line: java.awt.Color) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(1)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6).toFloat()
            val shape = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc)
            g2.color = fill
            g2.fill(shape)
            g2.color = line
            g2.draw(shape)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** 有旧结果时的失败横幅：旧时间线照常显示在下面。 */
internal fun buildFailedBanner(message: String, agent: AgentType, onRetry: () -> Unit): JComponent =
    bannerRow(
        AllIcons.General.Error,
        ImuxBundle.message("action.overview.failed.banner", message),
        FAILED_BANNER_BACKGROUND,
        agent,
        tooltip = message,
        onRegenerate = onRetry,
    )

/** 说明文字（会话未保存、会话刚开始），可带一个操作按钮，按钮用智能体品牌色。 */
internal fun buildHintPanel(text: String, agent: AgentType, action: Pair<String, () -> Unit>?): JComponent {
    val center = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(16, 12)
        isOpaque = false
    }
    center.add(centeredRow(WrappingLabel(text, 220).apply { foreground = JBColor.GRAY }))
    if (action != null) {
        center.add(Box.createVerticalStrut(JBUI.scale(12)))
        center.add(centeredRow(brandButton(agent, action.first, action.second)))
    }
    return center
}

private fun centeredRow(component: JComponent): JComponent =
    JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)).apply {
        isOpaque = false
        add(component)
    }

/** 智能体当前在做什么；不需要换文字的事件返回 null。 */
internal fun overviewProgressText(event: AgentProgressEvent): String? = when (event.kind) {
    AgentProgressKind.STARTING -> ImuxBundle.message("action.overview.progress.starting")
    AgentProgressKind.THINKING -> ImuxBundle.message("action.overview.progress.thinking")
    AgentProgressKind.TOOL_STARTED -> toolActionText(event.subject)
    AgentProgressKind.RETRYING -> ImuxBundle.message("action.overview.progress.retrying")
    AgentProgressKind.RESPONDING -> ImuxBundle.message("action.overview.progress.responding")
    AgentProgressKind.TOOL_FINISHED, AgentProgressKind.COMPLETED, AgentProgressKind.FAILED -> null
}

internal fun elapsedText(seconds: Long): String = ImuxBundle.message("action.overview.progress.elapsed", seconds)

/**
 * 加载中的单行提示：转圈 + 当前动作 + 耗时，作为一组紧凑地居中显示。
 *
 * 动作文字放不下时只截断它本身（JLabel 自带省略号，悬停看全文），耗时始终紧跟在后面完整显示。
 * 整组的最小/首选宽度不随文字变长，避免长命令把弹窗撑宽、宽度随动作忽大忽小。
 */
internal class LoadingRow(
    /** 两侧留白（未缩放）：居中的加载页留 32，放进顶部横幅时为 0，把宽度都留给动作文字。 */
    margin: Int = 32,
    /** 放进横幅时靠左（取消在右边），居中的加载页里居中。 */
    private val leading: Boolean = false,
) {
    val spinner = JLabel(AnimatedIcon.Default())
    val action = JBLabel()
    val elapsed = JBLabel().apply { foreground = JBColor.GRAY }
    val component: JComponent = JPanel(CenteredRowLayout(JBUI.scale(8), JBUI.scale(margin), leading)).apply {
        isOpaque = false
        add(spinner)
        add(action)
        add(elapsed)
    }

    fun update(actionText: String, elapsedSeconds: Long) {
        action.text = actionText
        action.toolTipText = actionText
        // 居中的加载页写成「读取 a.jsonl · 42 秒」，横幅里写成「正在整理时间线… 18 秒」（都按原型）
        elapsed.text = (if (leading) "" else "· ") + elapsedText(elapsedSeconds)
    }
}

/**
 * 把三个子组件（图标、可截断的文字、固定文字）排成一行，整组水平垂直居中。
 * 空间不够时只压缩中间那个；首选/最小宽度不计中间文字，所以不会撑宽容器。
 */
private class CenteredRowLayout(private val gap: Int, private val margin: Int, private val leading: Boolean = false) : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component) = Unit
    override fun removeLayoutComponent(comp: java.awt.Component) = Unit

    override fun preferredLayoutSize(parent: java.awt.Container): java.awt.Dimension = fixedSize(parent)
    override fun minimumLayoutSize(parent: java.awt.Container): java.awt.Dimension = fixedSize(parent)

    /** 只算图标和耗时：中间文字多长都不影响容器尺寸。 */
    private fun fixedSize(parent: java.awt.Container): java.awt.Dimension {
        val (lead, text, tail) = parent.components
        val height = maxOf(lead.preferredSize.height, text.preferredSize.height, tail.preferredSize.height)
        val insets = parent.insets
        return java.awt.Dimension(
            lead.preferredSize.width + tail.preferredSize.width + gap * 2 + margin * 2 + insets.left + insets.right,
            height + insets.top + insets.bottom,
        )
    }

    override fun layoutContainer(parent: java.awt.Container) {
        val (lead, text, tail) = parent.components
        val insets = parent.insets
        val available = parent.width - insets.left - insets.right - margin * 2
        val fixed = lead.preferredSize.width + tail.preferredSize.width + gap * 2
        val textWidth = text.preferredSize.width.coerceAtMost((available - fixed).coerceAtLeast(0))
        val total = fixed + textWidth
        var x = insets.left + margin + if (leading) 0 else ((available - total) / 2).coerceAtLeast(0)
        val centerY = insets.top + (parent.height - insets.top - insets.bottom) / 2
        for ((comp, width) in listOf(lead to lead.preferredSize.width, text to textWidth, tail to tail.preferredSize.width)) {
            val height = comp.preferredSize.height
            comp.setBounds(x, centerY - height / 2, width, height)
            x += width + gap
        }
    }
}

/**
 * 居中换行的说明文字。换行宽度取「[maxWidth] 与所在行实际可用宽度」中较小的一个：
 * 卡片能拖到很窄（最窄 240），写死宽度会让文字左右两边被裁掉。
 */
internal class WrappingLabel(raw: String, private val maxWidth: Int) : JBLabel() {
    init {
        horizontalAlignment = CENTER
        // 不在 HTML 里写宽度：Swing 的 HTML 把 CSS 像素按点换算，写 186px 实际排成两百四十多，窄卡片里照样被裁
        text = "<html><div style='text-align:center'>" + com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(raw) + "</div></html>"
    }

    /** 按「[maxWidth] 与所在行可用宽度」中较小的一个排版，算出换行后的高度。 */
    override fun getPreferredSize(): java.awt.Dimension {
        val view = getClientProperty(javax.swing.plaf.basic.BasicHTML.propertyKey) as? javax.swing.text.View
            ?: return super.getPreferredSize()
        val available = parent?.let { it.width - it.insets.left - it.insets.right } ?: 0
        val width = if (available > 0) minOf(JBUI.scale(maxWidth), available) else JBUI.scale(maxWidth)
        val inner = width - insets.left - insets.right
        view.setSize(inner.toFloat(), 0f)
        val height = kotlin.math.ceil(view.getPreferredSpan(javax.swing.text.View.Y_AXIS)).toInt()
        return java.awt.Dimension(width, height + insets.top + insets.bottom)
    }
}

/** 超时、无法解析给出可读提示；其他错误保留原始信息便于排查。 */
internal fun overviewErrorText(error: Throwable): String = when (error) {
    is OneShotAgentTimeoutException -> ImuxBundle.message("action.overview.failed.timeout")
    is OverviewParseException -> ImuxBundle.message("action.overview.failed.parse")
    else -> error.message ?: ImuxBundle.message("action.overview.failed.hint")
}

/** 横幅里重新生成报告的入口：品牌色小按钮，各条横幅共用。 */
private fun regenerateButton(agent: AgentType, onRegenerate: () -> Unit) =
    brandButton(agent, ImuxBundle.message("action.overview.report.update"), onRegenerate, compact = true)

/**
 * 生成中、已有旧报告：顶部一条进度条（进度文字、已用秒数与「取消」），下面照常显示旧报告，完成后整体换成新报告。
 * 进度条里的 [LoadingRow] 由调用方按进度事件刷新。
 */
internal fun buildProgressBanner(agent: AgentType, onCancel: () -> Unit): Pair<JComponent, LoadingRow> {
    val progress = LoadingRow(margin = 0, leading = true)
    val row =
        JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 8)
            add(progress.component, BorderLayout.CENTER)
            add(
                ActionLink(ImuxBundle.message("action.overview.cancel")).apply {
                    isFocusable = false
                    addActionListener { onCancel() }
                },
                BorderLayout.EAST,
            )
        }
    val banner =
        JPanel(BorderLayout()).apply {
            isOpaque = true
            // 中性灰底：底边是品牌色流动线，蓝底和它撞色（与原型一致）
            background = JBColor(0xF0F1F3.toInt(), 0x2F3238)
            add(row, BorderLayout.CENTER)
            add(SweepLine(agent), BorderLayout.SOUTH)
        }
    return banner to progress
}

/**
 * 横幅底边一条品牌色细线，一小段来回流动。生成报告拿不到真实进度，所以只表示「还在进行」，不画百分比，
 * 与终端顶部进度条同一种细线做法。计时器只在真正显示时跑（见 [runWhileShowing]）。
 */
internal class SweepLine(private val agent: AgentType) : JComponent() {
    internal val ticker: javax.swing.Timer = runWhileShowing(this, 40)

    init {
        isOpaque = false
    }

    override fun getPreferredSize() = java.awt.Dimension(0, JBUI.scale(2))

    override fun paintComponent(g: Graphics) {
        val segment = (width * 0.35).toInt()
        val phase = (System.currentTimeMillis() % PERIOD_MS) / PERIOD_MS.toDouble()
        val x = (-segment + (width + segment) * phase).toInt()
        g.color = AgentBrand.accent(agent)
        g.fillRect(x, 0, segment, height)
    }

    private companion object {
        const val PERIOD_MS = 1_600L
    }
}

/** 报告过期（会话有新进展，或读自旧格式的缓存）：顶部一条说明与「更新报告」。 */
internal fun buildStaleBanner(text: String, agent: AgentType, onUpdate: () -> Unit): JComponent =
    bannerRow(AllIcons.General.Warning, text, JBColor(0xFFF8E1.toInt(), 0x3B3820), agent, onRegenerate = onUpdate)

/** 报告已生成但没能写进缓存：下次打开要重新生成，提示一下并给出重试。 */
internal fun buildSaveFailedBanner(agent: AgentType, onRetry: () -> Unit): JComponent =
    bannerRow(AllIcons.General.Warning, ImuxBundle.message("action.overview.save.failed"), FAILED_BANNER_BACKGROUND, agent, onRegenerate = onRetry)

private val FAILED_BANNER_BACKGROUND = JBColor(0xFDECEA.toInt(), 0x3C1F1F)
private val ERROR_BORDER = JBColor(0xF2C4C4.toInt(), 0x5A2F36)
private val ERROR_TEXT = JBColor(0x9B2C2C.toInt(), 0xE9A3AA)

/**
 * 单行横幅：图标、文字靠左，「更新报告」按钮靠右。
 * 放不下时只压缩文字（JLabel 截断成省略号、悬停看全文），按钮始终按首选尺寸完整显示。
 *
 * 横幅放在 BorderLayout.NORTH，只按首选的单行高度分配空间；用 FlowLayout 时窄卡片里链接会
 * 被挤到第二行而被裁掉，用户就看不到重试入口了。
 */
private fun bannerRow(
    icon: javax.swing.Icon,
    text: String,
    background: java.awt.Color,
    agent: AgentType,
    tooltip: String = text,
    onRegenerate: (() -> Unit)? = null,
): JComponent =
    JPanel(LeadingRowLayout(JBUI.scale(6))).apply {
        isOpaque = true
        this.background = background
        border = JBUI.Borders.empty(4, 8)
        add(JBLabel(icon))
        add(JBLabel(text).apply { toolTipText = tooltip })
        if (onRegenerate != null) add(regenerateButton(agent, onRegenerate))
    }

/**
 * 排成一行、垂直居中：第二个组件（文字）可压缩，其余按首选宽度完整摆放。
 * 三个及以上组件时，最后一个（按钮）贴右边，中间留空；空间不够时只压缩文字，按钮仍完整显示。
 */
private class LeadingRowLayout(private val gap: Int) : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component) = Unit
    override fun removeLayoutComponent(comp: java.awt.Component) = Unit
    override fun minimumLayoutSize(parent: java.awt.Container): java.awt.Dimension = preferredLayoutSize(parent)

    override fun preferredLayoutSize(parent: java.awt.Container): java.awt.Dimension {
        val sizes = parent.components.map { it.preferredSize }
        val insets = parent.insets
        return java.awt.Dimension(
            sizes.sumOf { it.width } + gap * (sizes.size - 1).coerceAtLeast(0) + insets.left + insets.right,
            (sizes.maxOfOrNull { it.height } ?: 0) + insets.top + insets.bottom,
        )
    }

    override fun layoutContainer(parent: java.awt.Container) {
        val components = parent.components
        val insets = parent.insets
        val available = parent.width - insets.left - insets.right
        val widths = components.map { it.preferredSize.width }.toMutableList()
        val total = widths.sum() + gap * (widths.size - 1).coerceAtLeast(0)
        if (total > available && widths.size > 1) {
            widths[1] = (widths[1] - (total - available)).coerceAtLeast(0)
        }
        val centerY = insets.top + (parent.height - insets.top - insets.bottom) / 2
        var x = insets.left
        components.forEachIndexed { index, component ->
            val height = component.preferredSize.height
            // 按钮贴右：用剩下的空白把它推到最右
            if (index == components.lastIndex && components.size > 2) x = maxOf(x, insets.left + available - widths[index])
            component.setBounds(x, centerY - height / 2, widths[index], height)
            x += widths[index] + gap
        }
    }
}
