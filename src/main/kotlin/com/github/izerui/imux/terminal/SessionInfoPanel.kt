package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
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
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent

private const val CONTENT_INSET = 16

/** 弹窗按钮共用的 ActionPlace。 */
private const val HEADER_ACTION_PLACE = "imuxSessionInfoHeader"

/** 会话信息、用量、搜索与图例固定在分组上方，底栏显示读取状态和刷新入口。 */
internal class SessionInfoPanel(
    title: String,
    subtitle: String,
    agentType: AgentType,
    refresh: () -> Unit,
    close: () -> Unit,
    compact: () -> Boolean = { false },
) : JPanel(BorderLayout()) {
    private val accent = AgentBrand.accent(agentType)
    private val titleValue = SelectableInfoText(title).apply { font = JBUI.Fonts.label(16f).asBold() }
    private val cwdValue = metaText()
    private val branchValue = metaText()
    private val modelValue = metaText()
    internal val branchItem = metaItem(AllIcons.Vcs.Branch, branchValue, "session.info.branch")
    internal val modelItem = metaItem(null, modelValue, "session.info.model")
    private val statusRow = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(5), 0)).apply { isOpaque = false }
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
        readStatus.text = msg("session.info.reading")
    }

    fun readFailed() {
        readStatus.text = msg("session.info.readFailed")
    }

    init {
        preferredSize = JBUI.size(500, 736)
        val header = JPanel(VerticalLayout(JBUI.scale(10))).apply {
            border = JBUI.Borders.empty(12, CONTENT_INSET)
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(JBLabel(IconUtil.scale(AgentIcons.forAgent(agentType), null, 2f)), BorderLayout.WEST)
                add(JPanel(VerticalLayout(JBUI.scale(2))).apply {
                    isOpaque = false
                    add(titleValue)
                    add(secondary(subtitle).apply { toolTipText = subtitle })
                })
                add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(3), 0)).apply {
                    isOpaque = false
                    add(statusRow)
                    add(headerButton(msg("action.peer.close"), AllIcons.Actions.Close, close))
                }, BorderLayout.EAST)
            })
            // 换行之外还要约束单个字段的宽度，否则长分支的光标末尾仍会落到窗口外。
            add(JPanel(WrapLayout(FlowLayout.LEFT, 0, 0).apply { fillWidth = true }).apply {
                isOpaque = false
                add(metaItem(null, cwdValue, "session.info.cwd"))
                add(branchItem)
                add(modelItem)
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
                    JBUI.Borders.empty(9, CONTENT_INSET, 12, CONTENT_INSET),
                )
            })
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(0, CONTENT_INSET, 10, CONTENT_INSET)
                add(search)
            })
            add(sessionCallsLegend(agentType != AgentType.PI))
        }, BorderLayout.NORTH)
        add(scroll)
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(6, CONTENT_INSET),
            )
            readStatus.addPropertyChangeListener("text") { readStatus.toolTipText = readStatus.text }
            add(readStatus, BorderLayout.CENTER)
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

    private fun metaItem(icon: Icon?, value: SelectableInfoText, key: String) = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.emptyRight(12)
        toolTipText = msg(key)
        if (icon != null) add(JBLabel(icon).apply { toolTipText = msg(key) }, BorderLayout.WEST)
        add(value)
    }

    private fun secondary(value: String) = JBLabel(value).apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
    }
    private fun msg(key: String) = ImuxBundle.message(key)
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

/** 用量和累计 Token 优先同排；窄窗口或较长的翻译让累计值移到下一行。 */
internal class ContextGauge(
    private val agentType: AgentType,
    private val onCompact: () -> Unit = {},
) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    private val percent = JBLabel()
    private val usage = JBLabel().apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
    }
    private val tokens = SelectableInfoText().apply {
        font = JBUI.Fonts.smallFont()
        foreground = UIUtil.getContextHelpForeground()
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
            preferredSize = JBUI.size(100, 5)
        }

        override fun paintComponent(g: Graphics) = paintTrack(g as Graphics2D, width)
    }

    init {
        isOpaque = false
        val total = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(JBLabel(ImuxBundle.message("session.info.total")).apply {
                font = JBUI.Fonts.smallFont()
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.WEST)
            add(tokens)
        }
        val current = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyRight(8)
            add(percent, BorderLayout.WEST)
            add(compactButton, BorderLayout.EAST)
            add(usage)
        }
        add(object : JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)) {
            override fun doLayout() {
                super.doLayout()
                // 让平台决定换行，只限制过长的单项，并让累计值靠右。
                current.setSize(minOf(width, current.preferredSize.width), current.height)
                val totalWidth = minOf(width, total.preferredSize.width)
                total.setBounds(width - totalWidth, total.y, totalWidth, total.height)
            }
        }.apply {
            isOpaque = false
            add(current)
            add(total)
        }, BorderLayout.CENTER)
        add(track, BorderLayout.SOUTH)
    }

    fun display(header: InfoHeader) {
        fraction = header.contextFraction?.coerceIn(0.0, 1.0)
        percent.text = header.context
        // 没有占比时是一句「未上报占比」，用正文字号，不放大成读数。
        percent.font = if (fraction != null) JBUI.Fonts.label(22f).asBold() else UIUtil.getLabelFont()
        val exact = listOfNotNull(header.lastRequest, header.window)
        usage.text = if (exact.isEmpty()) ImuxBundle.message("session.info.context")
        else ImuxBundle.message("session.info.context") + " " + exact.joinToString(" / ")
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
            val h = track.height
            g2.color = JBColor.namedColor("ProgressBar.trackColor", JBColor(0xDFE1E5, 0x393B40))
            g2.fillRoundRect(0, 0, width, h, h, h)
            fraction?.let { f ->
                val w = (width * f).toInt().coerceAtLeast(if (f > 0) 1 else 0)
                g2.color = AgentBrand.accent(agentType)
                g2.fillRoundRect(0, 0, w, h, h, h)
            }
        } finally {
            g2.dispose()
        }
    }
}
