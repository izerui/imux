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
import javax.swing.Box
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

    /**
     * 上下文与缓存的双轨表（设计稿 .design/context-cache-gauge 方向 B「双轨同框」）：一个浅底圆角框里两行，
     * 每行「名字 + 轨道 + 读数」——上面「上下文」粗轨、读数是占比；下面「缓存」细轨、读数是彩色时钟「4:12」，
     * 从满格往左缩，颜色绿→橙→红，估算到期后轨道清空、读数变灰「已到期」。
     * 两行共用 50%（灰）和 80%（橙，建议压缩的门槛）两条分割虚线，框顶上各标百分比。
     * 框下面一行灰字写缓存大约几点到期、按几分钟估的。没有缓存估算时框里只有上下文一行、灰字不显示。弹窗开着时每秒跟着走。
     */
    private var cacheBar: CacheBar? = null
    private var cache: com.github.izerui.imux.session.PromptCacheEstimate? = null
    private var contextValue = ""
    private var contextTip: String? = null
    /** 整个会话（含子代理）累计的命中拆分：有就把上下文轨分成「命中 / 新算」两段。 */
    private var sessionHit: com.github.izerui.imux.session.CacheHit? = null
    private val meter = MeterBox()

    /**
     * 框下面一行图例（设计稿 .design/context-cache-hit v3）：整个会话（含子代理）累计的命中缓存、新算、输出（K / M 简写）
     * 和命中率；完整数字在悬停说明里。还没有用量记录、没有上下文占比时不显示。
     */
    internal val hitLegend = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)).apply {
        isOpaque = false
        isVisible = false
    }
    internal val cacheLine = JBLabel().apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
        isVisible = false
    }

    /** 只在弹窗显示期间跳秒：挂到界面上开始，移除时停下，不留后台计时。 */
    private val cacheTicker = javax.swing.Timer(1000) { updateCacheLine() }

    override fun addNotify() {
        super.addNotify()
        cacheTicker.start()
    }

    override fun removeNotify() {
        cacheTicker.stop()
        super.removeNotify()
    }

    internal fun updateCacheLine(now: java.time.Instant = java.time.Instant.now()) {
        val estimate = cache
        cacheLine.isVisible = estimate != null
        val bar = estimate?.let { promptCacheBar(it, now) }
        if (estimate != null) {
            cacheLine.text = promptCacheStatus(estimate, now)
            cacheLine.toolTipText = promptCacheTooltip(estimate)
        }
        if (bar != cacheBar) {
            val rowsChanged = (cacheBar == null) != (bar == null)
            cacheBar = bar
            if (rowsChanged) meter.revalidate()
            meter.repaint()
        }
    }

    // 没有 /compact 的家按钮一直置灰，提示写明原因，而不是「终端未在运行」
    private val tip =
        if (agentType.hasCompactCommand) ImuxBundle.message("session.info.compact.tip", agentType.displayName)
        else ImuxBundle.message("session.info.compact.unsupported", agentType.displayName)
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
        add(meter)
        add(hitLegend)
        add(cacheLine)
    }

    private fun showLegend(fraction: Double?, sessionHit: com.github.izerui.imux.session.CacheHit?) {
        hitLegend.removeAll()
        fun item(name: String, value: String, swatch: Icon? = null) {
            if (hitLegend.componentCount > 0) hitLegend.add(Box.createHorizontalStrut(JBUI.scale(12)))
            hitLegend.add(JBLabel(name).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
                swatch?.let { icon = it; iconTextGap = 0 }
            })
            hitLegend.add(JBLabel(" $value").apply { font = JBUI.Fonts.smallFont().asBold() })
        }
        val ratio = sessionHit?.ratio
        if (fraction != null && sessionHit != null && ratio != null) {
            val (hitColor, freshColor) = contextHitColors(agentType, fraction)
            item(ImuxBundle.message("session.info.hit.read"), shortTokens(sessionHit.read), LegendSwatch(hitColor))
            item(ImuxBundle.message("session.info.hit.fresh"), shortTokens(sessionHit.fresh), LegendSwatch(freshColor))
            // 输出不占当前上下文，不画进轨道：空心小方块表示「不在条子上」。
            item(ImuxBundle.message("session.info.hit.output"), shortTokens(sessionHit.output), LegendSwatch(UIUtil.getContextHelpForeground(), hollow = true))
            item(ImuxBundle.message("session.info.hit.rate"), hitPercentText(ratio))
        }
        hitLegend.isVisible = hitLegend.componentCount > 0
        hitLegend.toolTipText = sessionHitLine(sessionHit)
    }

    fun display(header: InfoHeader) {
        cache = header.cache
        updateCacheLine()
        fraction = header.contextFraction?.coerceIn(0.0, 1.0)
        sessionHit = header.sessionHit
        showLegend(fraction, header.sessionHit)
        percent.text = header.context
        val near = (fraction ?: 0.0) >= COMPACT_NEAR_LIMIT
        // 过半变橙、过了建议压缩的门槛变红，大字和轨道读数跟轨道同色。
        percent.foreground = levelForeground(fraction)
        val hasReading = fraction != null || header.lastRequest != null
        contextValue = if (hasReading) header.context else "—"
        percent.font = if (hasReading) JBUI.Fonts.label(22f).asBold() else UIUtil.getLabelFont()
        val exact = listOfNotNull(header.lastRequest, header.window ?: "?".takeIf { fraction == null && header.lastRequest != null })
        usage.text = if (exact.isEmpty()) ImuxBundle.message("session.info.context")
        else ImuxBundle.message("session.info.context") + " · " + exact.joinToString(" / ")
        usage.toolTipText = listOfNotNull(
            header.lastRequest?.let { ImuxBundle.message("session.info.last") + ": " + it },
            header.window?.let { ImuxBundle.message("session.info.window") + ": " + it },
            header.windowSource?.let { ImuxBundle.message(it.tip) },
        ).joinToString("\n").ifEmpty { null }
        tokens.text = header.tokens
        tokens.toolTipText = header.tokens
        compactable = header.compactable
        contextTip = listOfNotNull(usage.toolTipText ?: usage.text, sessionHitLine(header.sessionHit)).joinToString("\n")
        percent.toolTipText = contextTip
        compactButton.emphasized = compactable && near
        compactButton.isEnabled = compactable
        revalidate()
        repaint()
    }

    /** 读数颜色：不到一半用正文色，过半与轨道同色（橙、红）。 */
    private fun levelForeground(f: Double?): Color =
        if (f != null && f >= CONTEXT_HALF) contextLevelColor(agentType, f) else UIUtil.getLabelForeground()

    /** 双轨表本体：整块自己画，名字、轨道、读数、分割线按同一套坐标对齐。悬停哪一行就说明哪一行。 */
    private inner class MeterBox : JComponent() {
        init {
            toolTipText = ""
            isOpaque = false
        }

        private fun rows() = if (cacheBar == null) 1 else 2
        private val pad get() = JBUI.scale(10)
        private val rowHeight get() = JBUI.scale(16)
        private val rowGap get() = JBUI.scale(5)
        private fun flagReserve() = getFontMetrics(JBUI.Fonts.miniFont()).height / 2

        override fun getPreferredSize(): Dimension {
            val rows = rows()
            return Dimension(JBUI.scale(200), flagReserve() + JBUI.scale(9) * 2 + rows * rowHeight + (rows - 1) * rowGap)
        }

        /** 读屏念整块的读数，例如「上下文 9%, 缓存 4:12」。 */
        override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
            if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleName() = summary()
                override fun getAccessibleRole() = javax.accessibility.AccessibleRole.LABEL
            }
            return accessibleContext
        }

        /** 往上找第一个不透明的容器取底色（弹窗底色），找不到用面板底色。 */
        private fun background(): java.awt.Color {
            var c: java.awt.Container? = parent
            while (c != null) {
                if (c.isOpaque && c.background != null) return c.background
                c = c.parent
            }
            return UIUtil.getPanelBackground()
        }

        fun summary(): String = listOfNotNull(
            ImuxBundle.message("session.info.meter.context") + " " + contextValue,
            sessionHit?.ratio?.let { ImuxBundle.message("session.info.hit.rate") + " " + hitPercentText(it) },
            cacheBar?.let { ImuxBundle.message("session.info.cache") + " " + it.text },
        ).joinToString(", ")

        override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
            val bar = cacheBar
            val frameTop = flagReserve()
            val secondRow = frameTop + JBUI.scale(9) + rowHeight + rowGap / 2
            return if (bar != null && event.y >= secondRow) bar.tooltip else contextTip
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                UISettings.setupAntialiasing(g2)
                val frameTop = flagReserve()
                val frameH = height - frameTop - 1
                val arc = JBUI.scale(8)
                g2.color = METER_FILL
                g2.fillRoundRect(0, frameTop, width - 1, frameH, arc, arc)
                g2.color = METER_BORDER
                g2.drawRoundRect(0, frameTop, width - 1, frameH, arc, arc)

                val small = JBUI.Fonts.smallFont()
                g2.font = small
                val fm = g2.fontMetrics
                val names = listOf(ImuxBundle.message("session.info.meter.context"), ImuxBundle.message("session.info.cache"))
                val nameW = names.maxOf(fm::stringWidth) + JBUI.scale(10)
                val bar = cacheBar
                val clock = AllIcons.Vcs.History
                // 读数栏按最宽的可能读数（倒数数字或「已到期」）留宽，到期前后轨道长度和 80% 门槛线都不挪动。
                val cacheValueW = bar?.let {
                    clock.iconWidth + JBUI.scale(4) + maxOf(fm.stringWidth(it.widest), fm.stringWidth(ImuxBundle.message("cache.timer.expired")))
                } ?: 0
                val valueW = maxOf(fm.stringWidth(contextValue), cacheValueW, JBUI.scale(36))
                val railX = pad + nameW
                val railW = (width - railX - pad - valueW - JBUI.scale(10)).coerceAtLeast(0)
                val valueRight = width - pad

                fun rowCenter(i: Int) = frameTop + JBUI.scale(9) + i * (rowHeight + rowGap) + rowHeight / 2
                fun text(value: String, x: Int, center: Int, color: java.awt.Color) {
                    g2.color = color
                    g2.drawString(value, x, center - fm.height / 2 + fm.ascent)
                }

                // 上下文：粗轨，品牌色渐变；过 80% 换橙色
                val c0 = rowCenter(0)
                text(names[0], pad, c0, UIUtil.getContextHelpForeground())
                val thick = JBUI.scale(8)
                g2.color = CONTEXT_TRACK
                g2.fillRoundRect(railX, c0 - thick / 2, railW, thick, thick, thick)
                val f = fraction
                if (f != null) paintContextFill(g2, agentType, f, sessionHit, railX, c0 - thick / 2, railW, thick)
                text(contextValue, valueRight - fm.stringWidth(contextValue), c0, levelForeground(f))

                // 缓存：细轨，从满格往左缩；到期后只剩轨道，读数变灰「已到期」
                if (bar != null) {
                    val c1 = rowCenter(1)
                    text(names[1], pad, c1, UIUtil.getContextHelpForeground())
                    val thin = JBUI.scale(3)
                    g2.color = CONTEXT_TRACK
                    g2.fillRoundRect(railX, c1 - thin / 2, railW, thin, thin, thin)
                    if (bar.level != CacheLevel.EXPIRED) paintCacheCountdown(g2, bar, railX, c1 - thin / 2, railW, thin)
                    val color = cacheLevelColor(bar.level)
                    val textX = valueRight - fm.stringWidth(bar.text)
                    val icon = IconUtil.colorize(clock, color)
                    icon.paintIcon(this, g2, textX - JBUI.scale(4) - icon.iconWidth, c1 - icon.iconHeight / 2)
                    text(bar.text, textX, c1, color)
                }

                // 两行共用的分割线：50%（灰）和 80%（橙，建议压缩的门槛），从框顶画到框底，顶上压着框线写百分比。
                paintSharedGrid(g2, railX, railW, frameTop + JBUI.scale(2), frameTop + frameH - JBUI.scale(3))
                g2.font = JBUI.Fonts.miniFont()
                val mini = g2.fontMetrics
                val flags = SHARED_GRID.map { at -> at to "${Math.round(at * 100)}%" }
                val flagW = flags.maxOf { mini.stringWidth(it.second) } + JBUI.scale(6)
                // 两面小旗间隔 0.3 个轨道宽；轨道太窄（弹窗缩窄、长翻译）放不下时不写字，只留虚线。
                if (railW * (SHARED_GRID.last() - SHARED_GRID.first()) >= flagW + JBUI.scale(4)) {
                    // 小旗压在框线上：框内一半用框底色、框外一半用弹窗底色，断开框线又不在框外露出一块深色。
                    val outside = background()
                    flags.forEach { (at, flag) ->
                        val x = railX + (railW * at).toInt()
                        g2.color = outside
                        g2.fillRect(x - flagW / 2, 0, flagW, frameTop)
                        g2.color = METER_FILL
                        g2.fillRect(x - flagW / 2, frameTop, flagW, mini.height - frameTop)
                        g2.color = sharedGridColor(at)
                        g2.drawString(flag, x - mini.stringWidth(flag) / 2, mini.ascent)
                    }
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private companion object {
        /** 双轨表的框底、框线、空轨道：比弹窗底色深一档（浅色主题浅一档），框线与 IDE 组件边框同色。 */
        val METER_FILL = JBColor(0xF5F6F8, 0x1E1F22)
        val METER_BORDER = JBColor.namedColor("Component.borderColor", JBColor(0xD3D5DB, 0x43454A))
    }
}

/**
 * 图例前的小色块（10×8 圆角），和上下文轨上那一段同色；[hollow] 时只描边（输出：不在轨道上）。
 * 平台的 ColorIcon 是带边框的方块，对不上轨道的样子。
 */
private class LegendSwatch(private val color: Color, private val hollow: Boolean = false) : Icon {
    override fun getIconWidth() = JBUI.scale(15)
    override fun getIconHeight() = JBUI.scale(8)
    override fun paintIcon(c: java.awt.Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            if (hollow) {
                g2.stroke = BasicStroke(JBUIScale.scale(1.2f))
                g2.drawRoundRect(x + 1, y + 1, JBUI.scale(10) - 2, iconHeight - 2, JBUI.scale(3), JBUI.scale(3))
            } else {
                g2.fillRoundRect(x, y, JBUI.scale(10), iconHeight, JBUI.scale(3), JBUI.scale(3))
            }
        } finally {
            g2.dispose()
        }
    }
}

/**
 * 压缩上下文的图标按钮（终端右上角图标组和会话信息弹窗两处共用）：大小与圆角都和右上角图标组按钮 [ToolPill] 一样，
 * 平时、悬停、按下、置灰的底色与描边也共用 [toolButtonColors]；[emphasized] 时铺品牌主按钮底色、图标改成按钮前景色，
 * 悬停、按下各再叠一层浅白。平台的 ActionButton 画不出品牌色实底，所以按钮自己画，点击、置灰、悬停提示仍用 JButton 的。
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
        // 不设手型指针：与图标组里其他按钮、平台工具栏按钮一致，悬停只靠浅底提示可点。
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
        })
        // 按下、松开的重画由 JButton 的按钮模型触发（改变 armed/pressed 时会 repaint）。
    }

    /** 鼠标按在按钮上还没松开（移出按钮时不算），与图标组按钮的按下判定一致。 */
    private val pressedDown get() = model.isPressed && model.isArmed

    // 平台按钮外观有最小宽度，会把图标按钮撑成长条；这里固定成方块。
    override fun getPreferredSize(): Dimension = JBUI.size(TOOL_BUTTON_SIZE, TOOL_BUTTON_SIZE)
    override fun getMinimumSize(): Dimension = preferredSize
    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(TOOL_BUTTON_ARC)
            val on = emphasized && isEnabled
            if (on) {
                g2.color = AgentBrand.buttonBackground(agent)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
                val overlay = when {
                    pressedDown -> 0.22
                    hovered -> 0.12
                    else -> 0.0
                }
                if (overlay > 0) {
                    g2.color = ColorUtil.withAlpha(Color.WHITE, overlay)
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                }
            } else {
                g2.paintToolButtonFrame(width, height, toolButtonColors(isEnabled, pressedDown, hovered))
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

    /** 焦点框只在用键盘时画，鼠标点选不画。 */
    private val focusRing = com.github.izerui.imux.icons.KeyboardFocusRing(this)

    init {
        isFocusable = true
        preferredSize = Dimension(JBUI.scale(300), JBUI.scale(32))
        font = JBFont.small().biggerOn(1f)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
                focusRing.pointerPressed()
                indexAt(e.x)?.let(::select)
                requestFocusInWindow()
            }
        })
        listOf(KeyEvent.VK_LEFT to -1, KeyEvent.VK_RIGHT to 1).forEach { (key, step) ->
            val id = "imux.infoSegment.move$step"
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    focusRing.keyboardUsed()
                    select((selectedIndex + step).coerceIn(0, (items.size - 1).coerceAtLeast(0)))
                }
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
            g2.color = if (focusRing.shown) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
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
