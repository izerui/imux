package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.intellij.icons.AllIcons
import com.intellij.ide.ui.UISettings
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
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.AbstractAction
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private const val CONTENT_INSET = 16

/**
 * 头部尺寸照同一排工具按钮里的「手机」弹层（PhoneMenuPanel.CardPanel）：色带 78、图标块 40、
 * 内边距上 16 下 14、图标块后留 22、文字与图标块间隔 14、标题大两号加粗；头部只有标题和一行信息，色带不会被撑高。别单独改。
 */
private const val BAND_WIDTH = 78

/** 图标块边长（未缩放）。 */
private const val TILE = 40

/** 弹窗按钮共用的 ActionPlace。 */
private const val HEADER_ACTION_PLACE = "imuxSessionInfoHeader"

/** 占比到这里算「快满了」：压缩图标按钮铺上品牌主按钮底色。与油表上的 80% 刻度一致。 */
internal const val COMPACT_NEAR_LIMIT = 0.8

/**
 * 「会话信息」弹窗，沿用插件统一的弹层样式（定稿见 .design/compact-context/v2/final-1.html）：
 *
 * - 头部两行：左侧斜切品牌色带上骑着智能体图标块（悬停看「智能体 · 工程」）；标题与右上角结对 / 审查一次 / 手机状态图标和关闭，
 *   下一行目录、分支、模型。
 * - 上下文油表：大字占比、用量、「压缩上下文」图标按钮、累计 Token；下面一根带 50% / 80% 刻度的品牌色条。
 * - MCP / 技能 / 其他工具 分段切换（与「审查一次」选智能体同一种分段样式），分段上写搜索后的条数；下面是搜索框和这一段的列表。
 *   列表每项只写合计次数（主对话＋子代理），不加额外说明。
 * - 底栏：读取中 / 失败 / 压缩没发出时的说明；右边更新时间和刷新。
 *
 * 色带、图标块、刻度油表、压缩图标按钮和分段控件平台没有现成组件，自绘；其余用 JBLabel、SearchTextField、ActionButton 与主题色。
 * 生命周期：本面板不注册任何外部监听，随弹窗一起丢弃。
 */
internal class SessionInfoPanel(
    title: String,
    subtitle: String,
    private val agentType: AgentType,
    refresh: () -> Unit,
    close: () -> Unit,
    compact: () -> Boolean = { false },
) : JPanel(BorderLayout()) {
    private val accent = AgentBrand.accent(agentType)
    private val titleValue = SelectableInfoText(title).apply { font = JBFont.label().biggerOn(2f).asBold() }
    private val cwdValue = metaText()
    private val branchValue = metaText()
    private val modelValue = metaText()
    internal val branchItem = metaItem(AllIcons.Vcs.Branch, branchValue, "session.info.branch")
    internal val modelItem = metaItem(AllIcons.Nodes.Plugin, modelValue, "session.info.model")
    private val statusRow = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply { isOpaque = false }
    internal val readStatus = secondary("")
    internal val compactStatus = secondary(msg("session.info.compact.failed")).apply {
        foreground = warningColor()
        toolTipText = text
        isVisible = false
    }
    internal val gauge = ContextGauge(agentType) {
        compactStatus.isVisible = !compact()
    }
    internal val sections = SessionInfoSections(accent)
    internal val tabs = InfoTabSegment(accent, msg("session.info.title")) { showSelected(resetScroll = true) }
    private var pages = emptyList<InfoPage>()

    /**
     * 弹窗打开时拿焦点的组件：内容滚动区，不默认激活搜索框（打开只是看一眼，不该先亮起输入光标）。
     * 方向键、翻页键照常滚动，直接打字则转进搜索框开始筛选（见 [scroll] 的按键监听）。
     */
    val preferredFocus: JComponent get() = scroll
    /** 在内容区或分段上直接打字：转进搜索框开始筛选。 */
    private val typeToSearch = object : KeyAdapter() {
        override fun keyTyped(e: KeyEvent) {
            val c = e.keyChar
            if (c == KeyEvent.CHAR_UNDEFINED || Character.isISOControl(c) || Character.isWhitespace(c)) return
            if (e.isControlDown || e.isMetaDown || e.isAltDown) return
            search.textEditor.requestFocusInWindow()
            search.text += c
            e.consume()
        }
    }
    private val scroll = SessionInfoScrollPane(sections).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        isFocusable = true
        addKeyListener(typeToSearch)
    }
    internal val search: SearchTextField
    private val time = secondary("")
    private var displayed: Pair<InfoHeader, List<InfoPage>>? = null
    private var scrollRevision = 0

    fun updateTitle(value: String) {
        titleValue.text = value
        titleValue.toolTipText = value
    }

    /**
     * 刷新 / 关闭：与状态图标同为 24×24 一格，图标统一着成次要文字的灰，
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
        readStatus.foreground = UIUtil.getContextHelpForeground()
        readStatus.text = msg("session.info.reading")
    }

    fun readFailed() {
        readStatus.foreground = warningColor()
        readStatus.text = msg("session.info.readFailed")
    }

    private fun warningColor() = JBColor.namedColor("Label.warningForeground", JBColor(0x9E6A00, 0xD9A343))

    init {
        preferredSize = JBUI.size(500, 736)
        tabs.addKeyListener(typeToSearch)
        val header = BrandHeader(agentType).apply {
            layout = BorderLayout(JBUI.scale(14), 0)
            border = JBUI.Borders.empty(16, 16, 14, 10)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                // 标题从色带右边开始：图标块宽 40，后面留到色带右缘（同手机弹层）。
                border = JBUI.Borders.emptyRight(22)
                add(AgentTile(AgentIcons.forAgent(agentType)).apply { toolTipText = subtitle }, BorderLayout.NORTH)
            }, BorderLayout.WEST)
            val commands = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
                isOpaque = false
                add(statusRow)
                add(VerticalRule())
                add(headerButton(msg("action.peer.close"), AllIcons.Actions.Close, close))
            }
            add(JPanel(VerticalLayout(JBUI.scale(5))).apply {
                isOpaque = false
                add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(titleValue)
                    add(commands, BorderLayout.EAST)
                })
                // 目录、分支、模型固定一行，不换行（换行会把色带撑高）；放不下时各自收窄，框里可拖动看末尾，悬停看全文。
                add(JPanel(ShrinkRowLayout()).apply {
                    isOpaque = false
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
                    scrollRevision++
                    sections.filter(text)
                    scroll.verticalScrollBar.value = 0
                    updateCounts()
                }
            })
        }
        add(JPanel(VerticalLayout(0)).apply {
            add(header)
            add(gauge.apply {
                border = JBUI.Borders.compound(
                    JBUI.Borders.customLine(JBColor.border(), 1, 0, 1, 0),
                    JBUI.Borders.empty(12, CONTENT_INSET, 10, CONTENT_INSET),
                )
            })
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(10, CONTENT_INSET, 8, CONTENT_INSET)
                add(tabs)
            })
            add(JPanel(BorderLayout()).apply {
                // 列表第一项自带上边线，这里不再画线。
                border = JBUI.Borders.empty(0, CONTENT_INSET, 8, CONTENT_INSET)
                add(search)
            })
        }, BorderLayout.NORTH)
        add(scroll)
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(5, CONTENT_INSET, 5, 10),
            )
            readStatus.addPropertyChangeListener("text") { readStatus.toolTipText = readStatus.text }
            add(JPanel(VerticalLayout(0)).apply {
                isOpaque = false
                add(compactStatus)
                add(readStatus)
            }, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(time)
                add(headerButton(msg("action.refresh.text"), AllIcons.Actions.Refresh, refresh), BorderLayout.EAST)
            }, BorderLayout.EAST)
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
        this.pages = pages
        tabs.setItems(pages.map { it.name })
        showSelected(resetScroll = false)
    }

    /** 列表只放当前分段那一组。 */
    private fun showSelected(resetScroll: Boolean) {
        // 延迟恢复只属于这次刷新；切页、搜索或再次刷新后，旧位置就作废。
        val revision = ++scrollRevision
        val offset = scroll.verticalScrollBar.value
        sections.display(listOfNotNull(pages.getOrNull(tabs.selectedIndex)))
        if (resetScroll) scroll.verticalScrollBar.value = 0
        else if (offset > 0) SwingUtilities.invokeLater {
            if (revision == scrollRevision && scroll.verticalScrollBar.value == 0) scroll.verticalScrollBar.value = offset
        }
        updateCounts()
    }

    /** 分段上的数量：没搜索时是条数，搜索时是命中条数。 */
    private fun updateCounts() {
        // 还没读到清单的分段不写数字（不把「未知」当成「0」）。
        tabs.setCounts(pages.map { page ->
            if (!page.reported) null else if (sections.query.isEmpty()) page.rows.size else sections.matchingCount(page)
        })
    }

    private fun metaText() = SelectableInfoText().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    /** 一项元信息（图标＋可选中的小字）；高度按小字行高算，不吃文字框的默认最小高度，否则头部被撑高。 */
    private fun metaItem(icon: Icon?, value: SelectableInfoText, key: String) = object : JPanel(BorderLayout(JBUI.scale(4), 0)) {
        override fun getPreferredSize(): Dimension = super.getPreferredSize().apply {
            height = maxOf(value.getFontMetrics(value.font).height + JBUI.scale(2), JBUI.scale(16))
        }
    }.apply {
        isOpaque = false
        border = JBUI.Borders.emptyRight(12)
        toolTipText = msg(key)
        if (icon != null) add(JBLabel(IconUtil.colorize(icon, UIUtil.getContextHelpForeground())).apply { toolTipText = msg(key) }, BorderLayout.WEST)
        add(value)
    }

    private fun secondary(value: String) = JBLabel(value).apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
    }

    private fun msg(key: String) = ImuxBundle.message(key)
}

/** 头部背景：左侧一块左上浅、右下深的品牌色渐变，右边缘斜切，与「结对」「审查一次」「手机」弹层的头部同一套。 */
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
            g2.fill(Polygon(intArrayOf(0, band, (band * 0.7).toInt(), 0), intArrayOf(0, 0, height, height), 4))
        } finally {
            g2.dispose()
        }
    }
}

/** 骑在色带上的图标块：面板底色的圆角方块，中间是放大到 22 的智能体图标（同 BrandDialogHeader）。 */
private class AgentTile(icon: Icon) : JComponent() {
    private val scaled = IconUtil.scale(icon, null, 22f / 16f)

    init {
        preferredSize = JBUI.size(TILE, TILE)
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
 * 一行排开的布局：放得下时按各自的首选宽度从左排；放不下时把超出的宽度按比例从各项里扣掉（每项至少留一点），
 * 从不换行。平台的 FlowLayout / WrapLayout 只会换行或裁掉末尾，做不到「一起收窄」，所以自己写。
 */
internal class ShrinkRowLayout : java.awt.LayoutManager {
    override fun addLayoutComponent(name: String?, comp: java.awt.Component?) = Unit
    override fun removeLayoutComponent(comp: java.awt.Component?) = Unit

    private fun visible(parent: java.awt.Container) = parent.components.filter { it.isVisible }

    override fun preferredLayoutSize(parent: java.awt.Container): Dimension {
        val items = visible(parent)
        val insets = parent.insets
        return Dimension(
            items.sumOf { it.preferredSize.width } + insets.left + insets.right,
            (items.maxOfOrNull { it.preferredSize.height } ?: 0) + insets.top + insets.bottom,
        )
    }

    override fun minimumLayoutSize(parent: java.awt.Container) = Dimension(0, preferredLayoutSize(parent).height)

    override fun layoutContainer(parent: java.awt.Container) {
        val items = visible(parent)
        val insets = parent.insets
        val available = parent.width - insets.left - insets.right
        val wanted = items.map { it.preferredSize.width }
        val total = wanted.sum()
        val floor = JBUI.scale(40)
        val widths = if (total <= available) wanted else {
            val extra = total - available
            val shrinkable = wanted.sumOf { (it - floor).coerceAtLeast(0) }.coerceAtLeast(1)
            wanted.map { w -> (w - extra * (w - floor).coerceAtLeast(0) / shrinkable).coerceAtLeast(minOf(w, floor)) }
        }
        val height = parent.height - insets.top - insets.bottom
        var x = insets.left
        items.forEachIndexed { i, c ->
            val w = minOf(widths[i], (insets.left + available - x).coerceAtLeast(0))
            c.setBounds(x, insets.top, w, height)
            x += w
        }
    }
}

/** 状态图标与关闭按钮之间的一条竖线。 */
private class VerticalRule : JComponent() {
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


/**
 * 上下文油表：第一行大字占比、用量（最近一次请求 / 上下文窗口），右边累计 Token；
 * 用量后面紧跟「压缩上下文」图标按钮（只有图标，名字和说明在悬停提示里）；第二行是带 50% / 80% 刻度的品牌色渐变条。
 *
 * 按钮平时是描边的图标按钮；占比到 [COMPACT_NEAR_LIMIT] 且终端在运行时铺品牌主按钮底色（与「开始审查」同色）；
 * 终端没在运行时置灰。
 */
internal class ContextGauge(
    private val agentType: AgentType,
    private val onCompact: () -> Unit = {},
) : JPanel(VerticalLayout(JBUI.scale(8))) {
    private val percent = JBLabel()
    private val usage = JBLabel().apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
    }
    private val tokens = SelectableInfoText().apply {
        font = font.deriveFont(java.awt.Font.BOLD)
        horizontalAlignment = javax.swing.SwingConstants.RIGHT
    }
    internal var fraction: Double? = null
        private set
    private var compactable = false
    private val tip = ImuxBundle.message("session.info.compact.tip", agentType.displayName)
    private val compactIcon = IconUtil.colorize(AllIcons.General.CollapseComponent, AgentBrand.accent(agentType))

    /** 压缩上下文：只有图标的按钮，读屏念「压缩上下文」。 */
    internal val compactButton = CompactIconButton(agentType, compactIcon).apply {
        getAccessibleContext().accessibleName = ImuxBundle.message("session.info.compact")
        toolTipText = tip
        isEnabled = false
        addActionListener { requestCompact() }
    }

    /** 按钮点下去走这里；置灰时（终端没在运行）不发。 */
    internal fun requestCompact() {
        if (compactable) onCompact()
    }

    private val track = object : JComponent() {
        override fun getPreferredSize(): Dimension {
            val fm = getFontMetrics(JBUI.Fonts.miniFont())
            return Dimension(JBUI.scale(100), TRACK_TOP + JBUI.scale(8) + JBUI.scale(4) + fm.height)
        }

        override fun paintComponent(g: Graphics) = paintTrack(g as Graphics2D, width)
    }

    init {
        isOpaque = false
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            // 压缩按钮紧跟在用量后面（最初加按钮时就在这里）；窄窗口或长翻译时整行换行，不把用量裁掉。
            add(JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(percent)
                add(usage)
                add(compactButton)
            })
            add(JPanel(VerticalLayout(0)).apply {
                isOpaque = false
                add(JBLabel(ImuxBundle.message("session.info.total")).apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = UIUtil.getContextHelpForeground()
                    horizontalAlignment = JBLabel.RIGHT
                })
                add(tokens)
            }, BorderLayout.EAST)
        })
        add(track)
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
        val near = (fraction ?: 0.0) >= COMPACT_NEAR_LIMIT
        compactButton.emphasized = compactable && near
        compactButton.isEnabled = compactable
        revalidate()
        repaint()
    }

    private fun paintTrack(g: Graphics2D, width: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            UISettings.setupAntialiasing(g2)
            val h = JBUI.scale(8)
            g2.translate(0, TRACK_TOP)
            g2.color = JBColor.namedColor("ProgressBar.trackColor", JBColor(0xDFE1E5, 0x555555))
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
            // 两端的 0 和 100% 先占位；中间的刻度字放不下（会和别的字压在一起）就只画竖线不写字。
            val drawn = mutableListOf<IntRange>()
            listOf(0.0 to "0", 1.0 to "100%", 0.5 to "50%", COMPACT_NEAR_LIMIT to "80%").forEach { (at, label) ->
                val x = (width * at).toInt()
                if (at > 0.0 && at < 1.0) {
                    g2.color = JBColor.border()
                    g2.drawLine(x, -JBUI.scale(3), x, h + JBUI.scale(2))
                }
                val textX = when (at) {
                    0.0 -> 0
                    1.0 -> width - fm.stringWidth(label)
                    else -> x - fm.stringWidth(label) / 2
                }
                val span = (textX - JBUI.scale(4))..(textX + fm.stringWidth(label) + JBUI.scale(4))
                if (drawn.any { it.first <= span.last && span.first <= it.last }) return@forEach
                drawn += span
                g2.color = UIUtil.getContextHelpForeground()
                g2.drawString(label, textX, baseline)
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        /** 刻度竖线比条子高出的那一截。 */
        val TRACK_TOP get() = JBUI.scale(3)
    }
}

/**
 * 压缩上下文的图标按钮：28×28 圆角方块，平时描边、悬停加浅底；[emphasized] 时铺品牌主按钮底色、图标改成按钮前景色；
 * 置灰时图标变灰。平台的 ActionButton 画不出品牌色实底，所以按钮自己画，点击、置灰、悬停提示仍用 JButton 的。
 */
internal class CompactIconButton(private val agent: AgentType, private val base: Icon) : JButton() {
    var emphasized: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }
    private var hovered = false

    init {
        isFocusable = false
        isContentAreaFilled = false
        isBorderPainted = false
        border = JBUI.Borders.empty()
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
        })
    }

    // 平台按钮外观有最小宽度，会把图标按钮撑成长条；这里固定成方块。
    override fun getPreferredSize(): Dimension = JBUI.size(28, 28)
    override fun getMinimumSize(): Dimension = preferredSize
    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            val on = emphasized && isEnabled
            when {
                on -> {
                    g2.color = AgentBrand.buttonBackground(agent)
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                    if (hovered) {
                        g2.color = ColorUtil.withAlpha(Color.WHITE, 0.12)
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    }
                }
                else -> {
                    if (hovered && isEnabled) {
                        g2.color = JBUI.CurrentTheme.ActionButton.hoverBackground()
                        g2.fillRoundRect(0, 0, width, height, arc, arc)
                    }
                    g2.color = JBColor.border()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
            }
            val icon = when {
                !isEnabled -> IconLoader.getDisabledIcon(base)
                on -> IconUtil.colorize(base, AgentBrand.buttonForeground(agent))
                else -> base
            }
            icon.paintIcon(this, g2, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        } finally {
            g2.dispose()
        }
    }
}

/**
 * 分段切换：一排等宽的「名字 + 数量」，选中的铺品牌色淡底并描边。画法与 [com.github.izerui.imux.icons.AgentSegment]
 * （审查一次选智能体）一致；那个控件只认智能体，这里是任意文字分段，所以单独一个。
 *
 * 整排是一个可获得焦点的组件：左右键切换（停在两端）、点击切换，读屏念「[label]: MCP」。选中变化时调 [onSelect]。
 */
internal class InfoTabSegment(
    private val accent: Color,
    private val label: String,
    private val onSelect: (Int) -> Unit,
) : JComponent() {
    private var items = emptyList<String>()
    private var counts = emptyList<Int?>()
    var selectedIndex: Int = 0
        private set

    init {
        isFocusable = true
        preferredSize = Dimension(JBUI.scale(300), JBUI.scale(32))
        font = JBFont.small().biggerOn(1f)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
                indexAt(e.x)?.let(::select)
                requestFocusInWindow()
            }
        })
        addFocusListener(object : FocusListener {
            override fun focusGained(e: FocusEvent) = repaint()
            override fun focusLost(e: FocusEvent) = repaint()
        })
        listOf(KeyEvent.VK_LEFT to -1, KeyEvent.VK_RIGHT to 1).forEach { (key, step) ->
            val id = "imux.infoSegment.move$step"
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = select((selectedIndex + step).coerceIn(0, (items.size - 1).coerceAtLeast(0)))
            })
        }
    }

    fun setItems(names: List<String>) {
        if (names == items) return
        items = names
        selectedIndex = selectedIndex.coerceIn(0, (names.size - 1).coerceAtLeast(0))
        isVisible = names.size > 1
        refreshAccessibleName()
        repaint()
    }

    fun setCounts(values: List<Int?>) {
        if (values == counts) return
        counts = values
        repaint()
    }

    internal fun countOf(index: Int): Int? = counts.getOrNull(index)

    fun select(index: Int) {
        if (index !in items.indices || index == selectedIndex) return
        selectedIndex = index
        refreshAccessibleName()
        repaint()
        onSelect(index)
    }

    private fun cellWidth() = (width - JBUI.scale(6)) / items.size.coerceAtLeast(1)

    private fun indexAt(x: Int): Int? = ((x - JBUI.scale(3)) / cellWidth().coerceAtLeast(1)).takeIf { it in items.indices }

    private fun refreshAccessibleName() {
        getAccessibleContext().accessibleName = "$label: ${items.getOrNull(selectedIndex).orEmpty()}"
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleRole() = AccessibleRole.PAGE_TAB_LIST
            }
        }
        return accessibleContext
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            val outer = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc)
            g2.color = UIUtil.getTextFieldBackground()
            g2.fill(outer)
            g2.color = if (isFocusOwner) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
            g2.draw(outer)
            val pad = JBUI.scale(3)
            val w = cellWidth()
            val small = JBUI.Fonts.miniFont()
            items.forEachIndexed { i, name ->
                val x = pad + i * w
                val selected = i == selectedIndex
                if (selected) {
                    val cell = RoundRectangle2D.Float(x.toFloat(), pad.toFloat(), w.toFloat(), (height - 2 * pad).toFloat(), arc - 2, arc - 2)
                    g2.color = ColorUtil.withAlpha(accent, 0.22)
                    g2.fill(cell)
                    g2.color = ColorUtil.withAlpha(accent, 0.7)
                    g2.draw(cell)
                }
                g2.font = font
                val fm = g2.fontMetrics
                val cfm = g2.getFontMetrics(small)
                val room = w - JBUI.scale(8)
                // 窄到放不下「名字＋数量」时先省掉数量，还放不下就把名字截短加省略号，不画进相邻分段。
                var count = counts.getOrNull(i)?.toString()
                fun badgeWidth(c: String?) = c?.let { maxOf(cfm.stringWidth(it) + JBUI.scale(10), JBUI.scale(18)) } ?: 0
                if (count != null && fm.stringWidth(name) + JBUI.scale(6) + badgeWidth(count) > room) count = null
                val shown = if (fm.stringWidth(name) <= room) name
                    else StringUtil.trimMiddle(name, maxOf(1, name.length * room / maxOf(1, fm.stringWidth(name)) - 1))
                val badgeW = badgeWidth(count)
                val gap = if (count != null) JBUI.scale(6) else 0
                val total = fm.stringWidth(shown) + gap + badgeW
                val startX = x + maxOf(0, (w - total) / 2)
                g2.color = if (selected) UIUtil.getLabelForeground() else UIUtil.getLabelInfoForeground()
                g2.drawString(shown, startX, (height - fm.height) / 2 + fm.ascent)
                if (count != null) {
                    val bh = JBUI.scale(16)
                    val bx = startX + fm.stringWidth(shown) + gap
                    val by = (height - bh) / 2
                    g2.color = if (selected) ColorUtil.withAlpha(accent, 0.32) else ColorUtil.withAlpha(UIUtil.getLabelInfoForeground(), 0.18)
                    g2.fillRoundRect(bx, by, badgeW, bh, bh, bh)
                    g2.font = small
                    g2.color = if (selected) UIUtil.getLabelForeground() else UIUtil.getLabelInfoForeground()
                    g2.drawString(count, bx + (badgeW - cfm.stringWidth(count)) / 2, by + (bh - cfm.height) / 2 + cfm.ascent)
                }
            }
        } finally {
            g2.dispose()
        }
    }
}
