package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.ide.ui.UISettings
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ex.ActionButtonLook
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.IconUtil
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.KeyAdapter
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.RenderingHints
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private const val CONTENT_INSET = 18

/** 头部左侧斜切色带的宽度（未缩放）；图标块骑在色带上，标题从色带右边开始。 */
private const val BAND_WIDTH = 96

/** 头部刷新 / 关闭按钮的 ActionPlace。 */
private const val HEADER_ACTION_PLACE = "imuxSessionInfoHeader"

/**
 * 「会话信息」弹窗。版式（用户在三个设计方向里选定，见 commit 说明）：
 *
 * - 头部：左侧斜切品牌色带上骑着智能体图标；标题、「智能体 · 工程」，再下一行是工作目录、分支、模型；
 *   右上角是结对编程 / 审查一次 / 手机三个状态图标（开着的亮品牌色并带小圆点，悬停看详情），然后是刷新、关闭。
 * - 上下文油表：大字占比、精确的「最近一次请求 / 上下文窗口」、累计 Token，下面一根标了 50% / 80% 刻度的进度条，
 *   大字占比右边是「压缩上下文」图标按钮：点了由 [compact] 往会话终端发 `/compact`，没发出去时在底栏说明原因。
 * - 一个搜索框同时筛选下面所有可折叠分组（MCP、技能、Pi 的工具）。
 *
 * 平台没有带品牌色色带和刻度油表的现成组件，这两处自绘；其余用 JBLabel、SearchTextField、ActionButton、
 * 官方图标和主题色。生命周期：本面板不注册任何监听，随弹窗一起丢弃。
 */
internal class SessionInfoPanel(
    title: String,
    subtitle: String,
    agentType: AgentType,
    refresh: () -> Unit,
    close: () -> Unit,
    compact: () -> Boolean = { false },
) : JPanel(BorderLayout()) {
    private val accent = AgentBrand.accent(agentType)
    private val titleValue = SelectableInfoText(title).apply { font = font.deriveFont(Font.BOLD) }
    private val cwdValue = metaText()
    private val branchValue = metaText()
    private val modelValue = metaText()
    internal val branchItem = metaItem(AllIcons.Vcs.Branch, branchValue, "session.info.branch")
    internal val modelItem = metaItem(AllIcons.Toolwindows.ToolWindowAskAI, modelValue, "session.info.model")
    private val statusRow = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply { isOpaque = false }
    internal val gauge = ContextGauge(agentType) {
        if (!compact()) readStatus.text = msg("session.info.compact.failed")
    }
    internal val sections = SessionInfoSections(accent)

    /**
     * 弹窗打开时拿焦点的组件：内容滚动区，不默认激活搜索框（打开只是看一眼，不该先亮起输入光标）。
     * 交给面板本身的话焦点会落到头部只读的标题框里，所以明确交给滚动区：方向键、翻页键照常滚动，
     * 直接打字则转进搜索框开始筛选（见 [scroll] 的按键监听）。
     */
    val preferredFocus: JComponent get() = scroll
    private val scroll = JBScrollPane(sections).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        isFocusable = true
        addKeyListener(object : KeyAdapter() {
            override fun keyTyped(e: KeyEvent) {
                val c = e.keyChar
                if (c == KeyEvent.CHAR_UNDEFINED || Character.isISOControl(c) || Character.isWhitespace(c)) return
                if (e.isControlDown || e.isMetaDown || e.isAltDown) return
                search.textEditor.requestFocusInWindow()
                search.text += c
                e.consume()
            }
        })
    }
    internal val search: SearchTextField
    private val time = secondary("")
    internal val readStatus = secondary("")
    private var displayed: Pair<InfoHeader, List<InfoPage>>? = null

    fun updateTitle(value: String) {
        titleValue.text = value
        titleValue.toolTipText = value
    }

    /**
     * 头部右侧的刷新 / 关闭：与左边的状态图标同为 24×24 一格，排起来间距一致；图标统一着成次要文字的灰，
     * 不让平台原色的刷新图标在一排灰图标里格外亮。用 ActionButton 而不是 InplaceButton：
     * 后者鼠标刚移入时会忽略点击，点击区也只有图标那么大（SessionTrailOverlay 里同样的取舍）。
     */
    private fun headerButton(text: String, icon: Icon, onClick: () -> Unit): ActionButton {
        val action = object : DumbAwareAction(text, null, IconUtil.colorize(icon, NamedColorUtil.getInactiveTextColor())) {
            override fun actionPerformed(e: AnActionEvent) = onClick()
        }
        return ActionButton(action, action.templatePresentation.clone(), HEADER_ACTION_PLACE, JBUI.size(24, 24)).apply {
            setLook(ActionButtonLook.SYSTEM_LOOK)
            isFocusable = false
        }
    }

    fun reading() {
        readStatus.text = msg("session.info.reading")
    }

    fun readFailed() {
        readStatus.text = msg("session.info.readFailed")
    }

    init {
        preferredSize = JBUI.size(500, 620)
        val header = BrandHeader(agentType).apply {
            layout = BorderLayout(JBUI.scale(12), 0)
            border = JBUI.Borders.empty(14, CONTENT_INSET, 12, 12)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                // 标题从色带右边开始：图标块宽 40，后面空出到色带右缘再留一点。
                border = JBUI.Borders.emptyRight(BAND_WIDTH - CONTENT_INSET - 40)
                add(AgentTile(AgentIcons.forAgent(agentType)), BorderLayout.NORTH)
            }, BorderLayout.WEST)
            // 状态图标和刷新 / 关闭只与标题、副标题同排；运行信息那一行在它们下面，用满整个宽度。
            val commands = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
                isOpaque = false
                add(statusRow)
                add(JComponentSeparator())
                add(headerButton(msg("action.refresh.text"), AllIcons.Actions.Refresh) { refresh() })
                add(headerButton(msg("action.peer.close"), AllIcons.Actions.Close) { close() })
            }
            add(JPanel(VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(JPanel(VerticalLayout(JBUI.scale(2))).apply {
                        isOpaque = false
                        add(titleValue)
                        add(secondary(subtitle))
                    })
                    add(JPanel(BorderLayout()).apply { isOpaque = false; add(commands, BorderLayout.NORTH) }, BorderLayout.EAST)
                })
                // 换行之外还要约束单个字段的宽度，否则长分支的光标末尾仍会落到窗口外。
                add(JPanel(WrapLayout(FlowLayout.LEFT, 0, 0).apply { fillWidth = true }).apply {
                    isOpaque = false
                    border = JBUI.Borders.emptyTop(4)
                    add(metaItem(AllIcons.Nodes.Folder, cwdValue, "session.info.cwd"))
                    add(branchItem)
                    add(modelItem)
                })
            })
        }
        search = SearchTextField(false).apply {
            textEditor.emptyText.text = msg("session.info.search")
            addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    sections.filter(text)
                    scroll.verticalScrollBar.value = 0
                }
            })
        }
        add(JPanel(VerticalLayout(0)).apply {
            add(header)
            add(gauge.apply {
                border = JBUI.Borders.compound(
                    JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                    JBUI.Borders.empty(12, CONTENT_INSET, 12, CONTENT_INSET),
                )
            })
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.compound(
                    JBUI.Borders.customLine(JBColor.border(), 1, 0, 0, 0),
                    JBUI.Borders.empty(12, CONTENT_INSET, 6, CONTENT_INSET),
                )
                add(search)
            })
        }, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(0, CONTENT_INSET)
            add(scroll)
        })
        add(JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.empty(0, CONTENT_INSET),
                JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(7, 0),
            )
            add(readStatus, BorderLayout.CENTER)
            add(time, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
    }

    fun display(header: InfoHeader, pages: List<InfoPage>) {
        readStatus.text = ""
        time.text = msg("session.info.updated") + " " + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        if (displayed == header to pages) return
        displayed = header to pages
        val cwd = FileUtil.getLocationRelativeToUserHome(header.cwd)
        cwdValue.text = cwd
        cwdValue.toolTipText = header.cwd
        branchValue.text = header.branch.orEmpty()
        branchValue.toolTipText = header.branch
        branchItem.isVisible = header.branch != null
        modelValue.text = header.model.orEmpty()
        modelValue.toolTipText = header.model
        modelItem.isVisible = header.model != null
        statusRow.removeAll()
        header.statuses.forEach { statusRow.add(StatusIcon(it, accent)) }
        statusRow.revalidate()
        gauge.display(header)
        // 刷新可能重建了某个分组，滚动条被重排回顶部；在下一次布局之后把它放回原处。
        val offset = scroll.verticalScrollBar.value
        sections.display(pages)
        SwingUtilities.invokeLater {
            if (scroll.verticalScrollBar.value == 0) scroll.verticalScrollBar.value = offset
        }
    }

    private fun metaText() = SelectableInfoText().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private fun metaItem(icon: Icon, value: SelectableInfoText, key: String) = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.emptyRight(12)
        toolTipText = msg(key)
        add(JBLabel(icon).apply { toolTipText = msg(key) }, BorderLayout.WEST)
        add(value)
    }

    private fun secondary(value: String) = JBLabel(value).apply { foreground = UIUtil.getContextHelpForeground() }
    private fun msg(key: String) = ImuxBundle.message(key)
}

/** 头部背景：左侧一块左上浅、右下深的品牌色渐变，右边缘斜切，跟「新建会话」启动器的预览头部同一套色。 */
private class BrandHeader(private val agentType: AgentType) : JPanel() {
    init {
        background = UIUtil.getPanelBackground()
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val band = JBUI.scale(BAND_WIDTH)
            val (from, to) = AgentBrand.gradient(agentType)
            g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
            g2.fill(Polygon(intArrayOf(0, band, (band * 0.72).toInt(), 0), intArrayOf(0, 0, height, height), 4))
        } finally {
            g2.dispose()
        }
    }
}

/** 骑在色带上的图标块：面板底色的圆角方块，中间是放大到 24 的智能体图标。 */
private class AgentTile(icon: Icon) : JComponent() {
    private val scaled = IconUtil.scale(icon, null, 24f / 16f)

    init {
        preferredSize = JBUI.size(40, 40)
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
        scaled.paintIcon(this, g, (width - scaled.iconWidth) / 2, (height - scaled.iconHeight) / 2)
    }
}

/**
 * 一个协作状态：关着的显示灰掉的图标；开着的品牌色淡底、原色图标、右上角品牌色小圆点。
 * 具体是谁、什么状态放在悬停提示里（标签名加粗、下一行是值），读屏软件读 accessibleName。
 */
internal class StatusIcon(val status: InfoStatus, private val accent: Color) :
    JBLabel(if (status.on) status.icon else IconLoader.getDisabledIcon(status.icon)) {

    init {
        horizontalAlignment = CENTER
        preferredSize = JBUI.size(24, 24)
        toolTipText = "<html><b>${StringUtil.escapeXmlEntities(status.label)}</b><br>${StringUtil.escapeXmlEntities(status.value)}</html>"
        // 在 Kotlin 里写 accessibleContext 会解析成 JComponent 里尚未创建的受保护字段，必须调 getter。
        getAccessibleContext().accessibleName = "${status.label}: ${status.value}"
    }

    override fun paintComponent(g: Graphics) {
        if (status.on) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(6)
                g2.color = ColorUtil.withAlpha(accent, 0.18)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
                g2.color = ColorUtil.withAlpha(accent, 0.5)
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            } finally {
                g2.dispose()
            }
        }
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (status.on) {
                val d = JBUI.scale(6)
                val x = width - d - JBUI.scale(2)
                val y = JBUI.scale(2)
                g2.color = UIUtil.getPanelBackground()
                g2.stroke = BasicStroke(JBUIScale.scale(1.5f))
                g2.drawOval(x, y, d, d)
                g2.color = accent
                g2.fillOval(x, y, d, d)
            }
        } finally {
            g2.dispose()
        }
    }
}

/** 状态图标与刷新按钮之间的一条竖线。 */
private class JComponentSeparator : JComponent() {
    init {
        preferredSize = JBUI.size(9, 24)
    }

    override fun paintComponent(g: Graphics) {
        g.color = JBColor.border()
        val h = JBUI.scale(16)
        g.drawLine(width / 2, (height - h) / 2, width / 2, (height + h) / 2)
    }
}

/**
 * 上下文油表：大字占比 + 精确用量 + 累计 Token，下面一根带 50% / 80% 刻度的品牌色进度条，
 * 大字占比紧跟一个「压缩上下文」图标按钮（[onCompact]）：品牌色的向内收拢箭头，与头部按钮同为 24×24；
 * 会话终端没在运行时置灰，悬停说明会发什么、什么时候不能点。用 ActionButton 而不是自绘，悬停、按下、禁用态都走平台。
 */
internal class ContextGauge(
    private val agentType: AgentType,
    private val onCompact: () -> Unit = {},
) : JPanel(BorderLayout(0, JBUI.scale(8))) {
    private val percent = JBLabel()
    private val usage = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val tokens = SelectableInfoText().apply {
        font = font.deriveFont(Font.BOLD)
        horizontalAlignment = javax.swing.SwingConstants.RIGHT
    }
    internal var fraction: Double? = null
        private set
    private var compactable = false
    private val compactAction = object : DumbAwareAction(
        ImuxBundle.message("session.info.compact"), ImuxBundle.message("session.info.compact.tip", agentType.displayName),
        IconUtil.colorize(AllIcons.General.CollapseComponent, AgentBrand.accent(agentType)),
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = compactable
        }

        override fun actionPerformed(e: AnActionEvent) = requestCompact()
    }
    internal val compactButton = ActionButton(
        compactAction, compactAction.templatePresentation.clone(), HEADER_ACTION_PLACE, JBUI.size(24, 24),
    ).apply {
        setLook(ActionButtonLook.SYSTEM_LOOK)
        isFocusable = false
        presentation.isEnabled = false
    }

    /** 按钮点下去走这里；置灰时（终端没在运行）不发。 */
    internal fun requestCompact() {
        if (compactable) onCompact()
    }
    private val track = object : JComponent() {
        init {
            preferredSize = JBUI.size(100, 28)
        }

        override fun paintComponent(g: Graphics) = paintTrack(g as Graphics2D, width)
    }

    init {
        isOpaque = false
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(percent)
                add(compactButton)
                add(usage)
            }, BorderLayout.WEST)
            add(JPanel(VerticalLayout(0)).apply {
                isOpaque = false
                add(JBLabel(ImuxBundle.message("session.info.total")).apply {
                    foreground = UIUtil.getContextHelpForeground()
                    horizontalAlignment = JBLabel.RIGHT
                })
                add(tokens)
            }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        add(track, BorderLayout.CENTER)
    }

    fun display(header: InfoHeader) {
        fraction = header.contextFraction?.coerceIn(0.0, 1.0)
        percent.text = header.context
        // 没有占比时是一句「未上报占比」，用正文字号，不放大成读数。
        percent.font = if (fraction != null) JBUI.Fonts.label(22f).asBold() else UIUtil.getLabelFont()
        val exact = listOfNotNull(header.lastRequest, header.window)
        usage.text = if (exact.isEmpty()) ImuxBundle.message("session.info.context")
        else ImuxBundle.message("session.info.context") + " · " + exact.joinToString(" / ")
        usage.toolTipText = listOfNotNull(
            header.lastRequest?.let { ImuxBundle.message("session.info.last") + ": " + it },
            header.window?.let { ImuxBundle.message("session.info.window") + ": " + it },
        ).joinToString("\n").ifEmpty { null }
        tokens.text = header.tokens
        tokens.toolTipText = header.tokens
        compactable = header.compactable
        // 悬停说明是固定的一句（含「终端未在运行时不可用」）：运行中改说明会让 ActionButton 重建提示，置灰已足够表达不可用。
        compactButton.presentation.isEnabled = compactable
        track.repaint()
    }

    private fun paintTrack(g: Graphics2D, width: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val h = JBUI.scale(8)
            g2.translate(0, JBUI.scale(3))
            g2.color = JBColor.namedColor("ProgressBar.trackColor", JBColor(0xDFE1E5, 0x393B40))
            g2.fillRoundRect(0, 0, width, h, h, h)
            fraction?.let { f ->
                val (from, to) = AgentBrand.gradient(agentType)
                val w = (width * f).toInt().coerceAtLeast(if (f > 0) h else 0)
                g2.paint = GradientPaint(0f, 0f, from, width.toFloat(), 0f, to)
                g2.fillRoundRect(0, 0, w, h, h, h)
            }
            g2.font = JBUI.Fonts.miniFont()
            val fm = g2.fontMetrics
            val baseline = h + JBUI.scale(4) + fm.ascent
            listOf(0.0 to "0", 0.5 to "50%", 0.8 to "80%", 1.0 to "100%").forEach { (at, label) ->
                val x = (width * at).toInt()
                if (at > 0.0 && at < 1.0) {
                    g2.color = JBColor.border()
                    g2.drawLine(x, -JBUI.scale(3), x, h + JBUI.scale(2))
                }
                g2.color = UIUtil.getContextHelpForeground()
                val textX = when (at) {
                    0.0 -> 0
                    1.0 -> width - fm.stringWidth(label)
                    else -> x - fm.stringWidth(label) / 2
                }
                g2.drawString(label, textX, baseline)
            }
        } finally {
            g2.dispose()
        }
    }
}
