package com.github.izerui.imux.clarification

import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.keyBadge
import com.github.izerui.imux.model.AgentType
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.DslComponentProperty
import com.intellij.ui.dsl.gridLayout.UnscaledGaps
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.Action
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/*
 * 先聊再做窗口的外观部件（用户在三个设计方向里选的「品牌头 + 左侧题目栏」）：
 * 头部斜切色带、四站进度、左栏题目项、圆角卡片。品牌色来自 [AgentBrand]，其余颜色都取平台主题色。
 * 平台没有现成的「斜切色带头部」「分站进度」，与新建会话启动器、会话信息弹窗、审查一次小弹层一样自己画。
 */

/** 头部四站进度：想法 → 提问 → 成果 → 交给终端。 */
internal enum class ClarifyStage(val labelKey: String) {
    IDEA("clarify.stage.idea"),
    ASKING("clarify.stage.asking"),
    RESULT("clarify.stage.result"),
    SEND("clarify.stage.send"),
}

/** 状态在进度上的哪一站：调查、提问、失败都算在「提问」这一站。 */
internal fun stageOf(state: ClarificationState): ClarifyStage =
    when (state) {
        ClarificationState.Input -> ClarifyStage.IDEA
        is ClarificationState.Investigating, is ClarificationState.Asking, is ClarificationState.Failed -> ClarifyStage.ASKING
        is ClarificationState.Result -> ClarifyStage.RESULT
        is ClarificationState.Sending -> ClarifyStage.SEND
    }

/**
 * 头部：左侧和谁聊的品牌色斜切色带，上面骑着它的图标块；中间标题与一行副标题（放不下省略，悬停看全文）；
 * 右侧四站进度。只在内容变了时由 [update] 改文字与重画，不重建组件。
 */
internal class ClarificationHeader(messages: ViewMessages) : JPanel(BorderLayout(JBUI.scale(14), 0)) {
    var agent: AgentType = AgentType.CLAUDE
        private set
    private val tile = Tile()
    internal val title = JBLabel().apply { font = JBFont.label().biggerOn(1f).asBold() }
    internal val subtitle = ShrinkLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    internal val rail = StageRail(messages)

    init {
        border =
            JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(12, 16, 12, 16))
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            // 文字从色带右缘之后开始
            border = JBUI.Borders.emptyRight(BAND_TEXT_GAP)
            add(tile, BorderLayout.CENTER)
        }, BorderLayout.WEST)
        add(JPanel(VerticalLayout(JBUI.scale(4))).apply {
            isOpaque = false
            add(title)
            add(subtitle)
        }, BorderLayout.CENTER)
        add(rail, BorderLayout.EAST)
    }

    fun update(title: String, subtitle: String, subtitleTooltip: String?, agent: AgentType, stage: ClarifyStage) {
        this.agent = agent
        this.title.text = title
        this.subtitle.text = subtitle
        this.subtitle.toolTipText = subtitleTooltip
        tile.icon = IconUtil.scale(AgentIcons.forAgent(agent), null, 20f / 16f)
        rail.stage = stage
        revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val band = JBUI.scale(BAND_WIDTH)
            val (from, to) = AgentBrand.gradient(agent)
            g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
            g2.fill(Polygon(intArrayOf(0, band, (band * 0.68).toInt(), 0), intArrayOf(0, 0, height, height), 4))
        } finally {
            g2.dispose()
        }
    }

    /** 骑在色带上的图标块。 */
    private class Tile : JComponent() {
        var icon: Icon = AgentIcons.forAgent(AgentType.CLAUDE)

        init {
            preferredSize = JBUI.size(42, 42)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(10)
                g2.color = UIUtil.getPanelBackground()
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.color = JBColor.border()
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            } finally {
                g2.dispose()
            }
            icon.paintIcon(this, g, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        }
    }

    companion object {
        private const val BAND_WIDTH = 104
        private const val BAND_TEXT_GAP = 34
    }
}

/** 头部副标题：首选宽度不撑大窗口，放不下就省略。 */
internal class ShrinkLabel : JBLabel() {
    override fun getPreferredSize(): Dimension = super.getPreferredSize().also { it.width = JBUI.scale(60) }

    override fun getMinimumSize(): Dimension = getPreferredSize()
}

/**
 * 四站进度：过去的站实心灰点，当前站品牌色点加光圈、文字加粗，之后的站空心点。
 * 读屏把整条当作一个标签，念当前站。窗口太窄时不画（宽度给 0）。
 */
internal class StageRail(private val messages: ViewMessages) : JComponent() {
    var stage: ClarifyStage = ClarifyStage.IDEA
        set(value) {
            field = value
            getAccessibleContext().accessibleName = messages.get(value.labelKey)
            repaint()
        }

    init {
        font = JBFont.small()
        getAccessibleContext().accessibleName = messages.get(stage.labelKey)
    }

    private val agent get() = (parent as? ClarificationHeader)?.agent ?: AgentType.CLAUDE

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleRole(): AccessibleRole = AccessibleRole.LABEL
            }
        }
        return accessibleContext
    }

    private fun bold() = font.deriveFont(java.awt.Font.BOLD)

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(bold())
        val dot = JBUI.scale(DOT + DOT_GAP)
        val text = ClarifyStage.entries.sumOf { fm.stringWidth(messages.get(it.labelKey)) + dot }
        return Dimension(
            text + JBUI.scale(LINE + 2 * LINE_GAP) * (ClarifyStage.entries.size - 1),
            fm.height + JBUI.scale(8)
        )
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val dot = JBUI.scale(DOT)
            val cy = height / 2
            var x = 0
            val accent = AgentBrand.accent(agent)
            ClarifyStage.entries.forEachIndexed { i, s ->
                if (i > 0) {
                    g2.color = JBColor.border()
                    x += JBUI.scale(LINE_GAP)
                    g2.drawLine(x, cy, x + JBUI.scale(LINE), cy)
                    x += JBUI.scale(LINE + LINE_GAP)
                }
                val now = s == stage
                val done = s.ordinal < stage.ordinal
                when {
                    now -> {
                        g2.color = ColorUtil.withAlpha(accent, 0.3)
                        g2.fillOval(
                            x - JBUI.scale(3),
                            cy - dot / 2 - JBUI.scale(3),
                            dot + JBUI.scale(6),
                            dot + JBUI.scale(6)
                        )
                        g2.color = accent
                        g2.fillOval(x, cy - dot / 2, dot, dot)
                    }

                    done -> {
                        g2.color = UIUtil.getContextHelpForeground()
                        g2.fillOval(x, cy - dot / 2, dot, dot)
                    }

                    else -> {
                        g2.color = UIUtil.getContextHelpForeground()
                        g2.drawOval(x, cy - dot / 2, dot - 1, dot - 1)
                    }
                }
                x += dot + JBUI.scale(DOT_GAP)
                g2.font = if (now) bold() else font
                g2.color = if (now) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
                val fm = g2.fontMetrics
                val text = messages.get(s.labelKey)
                g2.drawString(text, x, cy - fm.height / 2 + fm.ascent)
                x += fm.stringWidth(text)
            }
        } finally {
            g2.dispose()
        }
    }

    companion object {
        private const val DOT = 8
        private const val DOT_GAP = 6
        private const val LINE = 18
        private const val LINE_GAP = 8
    }
}

/**
 * 圆角卡片：选项、对话者的看法、失败说明共用。[tint] 为 null 时不铺底色；颜色每次重画时取，主题切换后跟着变。
 */
internal open class RoundedBox(
    private val tint: () -> Color?,
    private val outline: () -> Color,
    private val dashed: Boolean = false,
) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        // UI DSL 默认把边框内边距当作「视觉留白」（输入框的焦点圈那种），排版时会让相邻两行叠进这段距离；
        // 卡片的内边距是实打实的内容留白，告诉 DSL 没有视觉留白
        putClientProperty(DslComponentProperty.VISUAL_PADDINGS, UnscaledGaps.EMPTY)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            val shape = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc)
            tint()?.let {
                g2.color = it
                g2.fill(shape)
            }
            g2.color = outline()
            if (dashed) g2.stroke = java.awt.BasicStroke(
                1f,
                java.awt.BasicStroke.CAP_BUTT,
                java.awt.BasicStroke.JOIN_ROUND,
                1f,
                floatArrayOf(4f, 3f),
                0f
            )
            g2.draw(shape)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/**
 * 左栏的一道题：编号圈（答过的铺品牌色）、短标签、答了什么（没答写「按默认」）。点一下跳到这题。
 * 可用 Tab 聚焦，空格或回车切题；读屏从各题的标签读到题目。
 */
internal class NavItem(
    number: String,
    title: String,
    tooltip: String?,
    private val accent: () -> Color,
    onClick: () -> Unit,
) : JPanel(BorderLayout(JBUI.scale(8), 0)) {
    var selected = false
        set(value) {
            field = value
            repaint()
        }
    var answered = false
        set(value) {
            field = value
            badge.repaint()
        }
    private val badge = Badge(number)
    internal val titleLabel = NavLabel(title)
    internal val answerLabel = NavLabel("").apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
        horizontalAlignment = javax.swing.SwingConstants.RIGHT
    }

    init {
        isOpaque = false
        border = JBUI.Borders.empty(6, 8)
        toolTipText = tooltip
        add(badge, BorderLayout.WEST)
        add(titleLabel, BorderLayout.CENTER)
        add(answerLabel, BorderLayout.EAST)
        val click = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && !e.isPopupTrigger) onClick()
            }
        }
        // 带 tooltip 的答案文字会自己接收鼠标事件，Swing 不会把点击冒泡给外层。
        listOf(this, badge, titleLabel, answerLabel).forEach { it.addMouseListener(click) }
        // 键盘与读屏：可以用 Tab 走到，空格或回车换到这一题；读屏念「失败提示，页签」和答了什么
        isFocusable = true
        for (key in listOf(java.awt.event.KeyEvent.VK_SPACE, java.awt.event.KeyEvent.VK_ENTER)) {
            getInputMap(WHEN_FOCUSED).put(javax.swing.KeyStroke.getKeyStroke(key, 0), "imux.navItem.select")
        }
        actionMap.put("imux.navItem.select", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = onClick()
        })
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) = repaint()
            override fun focusLost(e: java.awt.event.FocusEvent) = repaint()
        })
        getAccessibleContext().accessibleName = title
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext = object : AccessibleJPanel() {
                override fun getAccessibleRole(): AccessibleRole = AccessibleRole.PAGE_TAB

                override fun getAccessibleStateSet() =
                    super.getAccessibleStateSet().also { if (selected) it.add(javax.accessibility.AccessibleState.SELECTED) }
            }
        }
        return accessibleContext
    }

    fun setAnswer(text: String) {
        answerLabel.text = text
        answerLabel.toolTipText = text.takeIf { it.isNotBlank() }
    }

    /** 键盘焦点在这一项上时画一圈焦点色（在选中底色之上）。 */
    override fun paintBorder(g: Graphics) {
        super.paintBorder(g)
        if (!isFocusOwner) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = JBUI.CurrentTheme.Focus.focusColor()
            val arc = JBUI.scale(6)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
    }

    override fun paintComponent(g: Graphics) {
        if (selected) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                // 原型里选中项是中性的浅一档灰，不是列表的蓝色选中
                g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                val arc = JBUI.scale(6)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
    }

    private inner class Badge(private val text: String) : JComponent() {
        init {
            preferredSize = JBUI.size(18, 18)
            font = JBFont.small()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                val d = minOf(width, height) - 1
                val y = (height - d) / 2
                if (answered) {
                    g2.color = ColorUtil.withAlpha(accent(), 0.35)
                    g2.fillOval(0, y, d, d)
                    g2.color = ColorUtil.withAlpha(accent(), 0.8)
                } else {
                    g2.color = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.6)
                }
                g2.drawOval(0, y, d, d)
                g2.font = font
                g2.color = if (answered) UIUtil.getLabelForeground() else UIUtil.getContextHelpForeground()
                val fm = g2.fontMetrics
                g2.drawString(text, (d - fm.stringWidth(text)) / 2 + 1, y + (d - fm.height) / 2 + fm.ascent + 1)
            } finally {
                g2.dispose()
            }
        }
    }
}

/** 左栏里的单行文字：宽度不够就省略，首选宽度不撑大左栏。 */
internal class NavLabel(text: String) : JBLabel(text) {
    override fun getPreferredSize(): Dimension =
        super.getPreferredSize().also { it.width = minOf(it.width, JBUI.scale(MAX_WIDTH)) }

    override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)

    companion object {
        private const val MAX_WIDTH = 80
    }
}

/**
 * 思考中页中间的图标块：和谁聊的智能体图标，外面两圈由浓到淡的品牌色光圈。
 * 智能体每次重画时取，开始后不会再变。
 */
internal class ThinkingTile(private val agent: () -> AgentType) : JComponent() {
    init {
        preferredSize = JBUI.size(98, 98)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val accent = AgentBrand.accent(agent())
            val tile = JBUI.scale(58).toFloat()
            val x = (width - tile) / 2
            val y = (height - tile) / 2
            val arc = JBUI.scale(14).toFloat()
            for ((grow, alpha) in listOf(JBUI.scale(18) to 0.06, JBUI.scale(8) to 0.12)) {
                g2.color = ColorUtil.withAlpha(accent, alpha)
                g2.fill(RoundRectangle2D.Float(x - grow, y - grow, tile + 2 * grow, tile + 2 * grow, arc + grow, arc + grow))
            }
            g2.color = UIUtil.getPanelBackground()
            g2.fill(RoundRectangle2D.Float(x, y, tile, tile, arc, arc))
            g2.color = ColorUtil.withAlpha(accent, 0.6)
            g2.draw(RoundRectangle2D.Float(x, y, tile, tile, arc, arc))
            val icon = IconUtil.scale(AgentIcons.forAgent(agent()), this, 30f / 16f)
            icon.paintIcon(this, g2, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        } finally {
            g2.dispose()
        }
    }
}

/**
 * 窗口按钮栏里的按钮：当前是默认按钮（回车触发的主操作）时画成品牌色底，其余照平台原样。
 * 平台默认按钮只有一种蓝，画不出各智能体的品牌色（与新建会话、审查一次的主按钮一致），所以只接管默认按钮的绘制；
 * 点击、回车、焦点、读屏都还是平台按钮自己的。
 */
internal class BrandDefaultButton(action: Action, private val agent: () -> AgentType) : JButton(action) {
    override fun paintComponent(g: Graphics) {
        if (!isDefaultButton || !isEnabled) {
            super.paintComponent(g)
            return
        }
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            // 平台按钮四周留了画焦点圈的边，品牌色底画在边里面
            val m = JBUI.scale(2).toFloat()
            val arc = JBUI.scale(8).toFloat()
            val shape = RoundRectangle2D.Float(m, m, width - 2 * m, height - 2 * m, arc, arc)
            val a = agent()
            g2.color = if (model.isRollover) ColorUtil.brighter(AgentBrand.buttonBackground(a), 1) else AgentBrand.buttonBackground(a)
            g2.fill(shape)
            if (isFocusOwner) {
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.draw(shape)
            }
            g2.font = font.deriveFont(java.awt.Font.BOLD)
            g2.color = AgentBrand.buttonForeground(a)
            val fm = g2.fontMetrics
            g2.drawString(text, (width - fm.stringWidth(text)) / 2, (height - fm.height) / 2 + fm.ascent)
        } finally {
            g2.dispose()
        }
    }
}

/** 按钮栏左边放键盘提示的面板。 */
internal fun keyHintPanel(): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false }

/** 把键盘提示排进 [panel]：每条是几个键帽加一句说明，条与条之间空开。 */
internal fun fillKeyHints(panel: JPanel, hints: List<KeyHint>) {
    panel.removeAll()
    hints.forEachIndexed { i, hint ->
        hint.keys.forEachIndexed { k, key ->
            val gap = if (k > 0) 4 else if (i > 0) 14 else 0
            panel.add(keyBadge(key, UIUtil.getContextHelpForeground()).let { badge -> JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyLeft(gap); add(badge) } })
        }
        panel.add(
            JBLabel(hint.text).apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
                border = JBUI.Borders.emptyLeft(6)
            },
        )
    }
    panel.revalidate()
    panel.repaint()
}

/**
 * 左栏「这一批」还没有题时的占位行：虚线编号圈 + 一道灰条，示意题目会排在哪里。
 * [accent] 不为 null（正在准备题目）时，灰条中间淡淡带上品牌色。
 */
internal class GhostRow(private val fraction: Double, private val accent: (() -> Color)?) : JComponent() {
    init {
        preferredSize = JBUI.size(150, 32)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val x0 = JBUI.scale(8)
            val d = JBUI.scale(18)
            val cy = height / 2
            g2.color = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.5)
            g2.stroke = java.awt.BasicStroke(1f, java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_ROUND, 1f, floatArrayOf(2f, 2f), 0f)
            g2.drawOval(x0, cy - d / 2, d - 1, d - 1)
            val bx = x0 + d + JBUI.scale(9)
            val bw = ((width - bx - JBUI.scale(8)) * fraction).toInt()
            val bh = JBUI.scale(8)
            val base = ColorUtil.withAlpha(UIUtil.getContextHelpForeground(), 0.18)
            g2.paint =
                accent?.let { GradientPaint(bx.toFloat(), 0f, base, (bx + bw).toFloat(), 0f, ColorUtil.withAlpha(it(), 0.35), true) } ?: base
            g2.fillRoundRect(bx, cy - bh / 2, bw, bh, bh, bh)
        } finally {
            g2.dispose()
        }
    }
}
