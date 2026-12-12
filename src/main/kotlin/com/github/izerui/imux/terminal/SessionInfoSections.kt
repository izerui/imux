package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.icons.AllIcons
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.github.izerui.imux.icons.AgentIcons
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.text.DefaultCaret

/** 分组超过这么多条时默认折起来，免得一个长清单把下面的分组挤出窗口（实际上是 Claude 的技能，常有十几个）。 */
internal const val SECTION_COLLAPSE_THRESHOLD = 6

private const val TOGGLE_ACTION = "imux.sessionInfo.toggleSection"

/**
 * 会话信息下半部分：一列可折叠分组，被顶上的一个搜索框同时筛选。
 *
 * 平台没有「可折叠分组 + 跨组筛选」的现成组件（`CollapsiblePanel` 只在 UI DSL 表单里），所以分组标题行自己拼，
 * 使用 JBLabel、官方 Chevron 图标与主题色，调用条按图例分成主对话与子代理两段。
 *
 * 刷新时只重建内容变了的分组，没变的分组原样保留，里面选中的文字不会丢。
 */
internal class SessionInfoSections(private val accent: Color) : SessionInfoRows() {
    private val sections = linkedMapOf<String, Section>()

    /** 用户亲手展开 / 折叠过的分组；没碰过的按条数决定（见 [SECTION_COLLAPSE_THRESHOLD]）。 */
    private val userExpanded = mutableMapOf<String, Boolean>()
    // 搜索中的折叠只影响当前搜索词；清空后仍恢复搜索前的状态。
    private val searchExpanded = mutableMapOf<String, Boolean>()
    private val openDetails = mutableSetOf<Pair<String, String>>()
    private val searchDetails = mutableMapOf<Pair<String, String>, Boolean>()
    var query: String = ""
        private set

    fun display(pages: List<InfoPage>) {
        val names = pages.map { it.name }
        sections.keys.filter { it !in names }.forEach { sections.remove(it) }
        pages.forEach { page ->
            val existing = sections[page.name]
            if (existing == null) sections[page.name] = Section(page)
            else if (existing.page != page) existing.update(page)
        }
        if (components.toList() != names.map { sections.getValue(it) }) {
            removeAll()
            names.forEach { add(sections.getValue(it)) }
        }
        revalidate()
        repaint()
    }

    fun filter(value: String) {
        if (query == value.trim()) return
        query = value.trim()
        searchExpanded.clear()
        searchDetails.clear()
        sections.values.forEach { it.rebuild() }
        revalidate()
        repaint()
    }

    fun isExpanded(name: String): Boolean = sections[name]?.expanded() ?: false

    /** 按分组本身判断，不经 [sections] 查表：分组构造时自己还没登记进去。 */
    private fun isExpanded(page: InfoPage, key: String, nested: Boolean): Boolean =
        if (query.isNotEmpty()) searchExpanded[key] ?: true
        else userExpanded[key] ?: (!nested && (page.initiallyOpen ?: (page.rows.size <= SECTION_COLLAPSE_THRESHOLD)))

    fun toggle(name: String) {
        val expanded = if (query.isNotEmpty()) searchExpanded else userExpanded
        expanded[name] = !isExpanded(name)
        sections[name]?.rebuild()
        revalidate()
        repaint()
    }

    /** 测试用：某个分组当前显示的行标题。 */
    internal fun visibleTitles(name: String): List<String> = sections[name]?.visible().orEmpty().map { it.title }

    internal fun sectionComponent(name: String): JComponent? = sections[name]

    /** 测试用：分组的标题行。 */
    internal fun headerOf(name: String): JPanel? = sections[name]?.header

    private fun matches(row: InfoRow): Boolean =
        matchesOwn(row) || row.children?.rows.orEmpty().any(::matches)

    private fun matchesOwn(row: InfoRow): Boolean =
        query.isEmpty() || listOf(row.title, row.label.orEmpty(), row.detail, row.status, row.location.orEmpty())
            .any { it.contains(query, ignoreCase = true) }

    private inner class Section(
        page: InfoPage,
        private val key: String = page.name,
        private val service: InfoRow? = null,
        private val maxCalls: Int = 1,
        private val parentMatches: Boolean = false,
    ) : JPanel(BorderLayout()) {
        var page: InfoPage = page
            private set
        private val chevron = JBLabel()
        val header: JPanel
        private val count = secondary("").apply { font = JBUI.Fonts.smallFont() }
        private val summary = secondary("")
        private val numbers = JPanel(BorderLayout()).apply { isOpaque = false }
        private val body = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            if (service != null) border = JBUI.Borders.emptyLeft(22)
        }

        init {
            isOpaque = false
            border = JBUI.Borders.customLineTop(JBColor.border())
            // 标题用普通 JBLabel：可选中的文字框会把鼠标点击吃掉，点名字就展不开了。
            val title = JBLabel(service?.label ?: service?.title ?: page.name).apply {
                font = font.deriveFont(Font.BOLD)
                if (service != null) icon = when (service.title) {
                    "imux_mobile" -> AgentIcons.phone
                    "imux_session" -> AgentIcons.talk
                    "idea" -> AllIcons.Toolwindows.ToolWindowProject
                    else -> AllIcons.Toolwindows.ToolWindowStructure
                }
            }
            header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = service == null
                background = JBColor(0xE8EAED, 0x2E3034)
                isFocusable = true
                border = JBUI.Borders.empty(12, if (service == null) 10 else 16, 12, 16)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                getAccessibleContext().accessibleName = service?.title ?: page.name
                toolTipText = page.description
                add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(chevron)
                }, BorderLayout.WEST)
                add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                    isOpaque = false
                    if (service == null) {
                        add(title, BorderLayout.WEST)
                        add(count)
                        add(summary, BorderLayout.EAST)
                    } else {
                        add(JPanel(VerticalLayout(JBUI.scale(5))).apply {
                            isOpaque = false
                            add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                                isOpaque = false
                                if (service.label == null) add(title)
                                else {
                                    add(title, BorderLayout.WEST)
                                    add(secondary(service.title).apply { font = JBUI.Fonts.smallFont() })
                                }
                            })
                            service.calls?.let { add(CallsBar(it, maxCalls, mainCallsColor)) }
                        })
                        add(count, BorderLayout.EAST)
                    }
                })
                add(numbers, BorderLayout.EAST)
                // 标题行拿到焦点（Tab 过来）时，空格和回车都切换展开。
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), TOGGLE_ACTION)
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), TOGGLE_ACTION)
                actionMap.put(TOGGLE_ACTION, object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = toggleSection()
                })
            }
            // 整行任何一处都能点：标题行和它里面的每个子组件都挂同一个监听，不依赖事件能否冒泡到外层。
            val click = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    header.requestFocusInWindow()
                    toggleSection()
                }
            }
            fun listen(c: Component) {
                c.addMouseListener(click)
                (c as? JComponent)?.toolTipText = page.description
                (c as? Container)?.components?.forEach(::listen)
            }
            listen(header)
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
            rebuild()
        }

        fun update(next: InfoPage) {
            page = next
            header.toolTipText = next.description
            rebuild()
        }

        fun expanded(): Boolean = isExpanded(page, key, service != null)

        private fun toggleSection() {
            val states = if (query.isNotEmpty()) searchExpanded else userExpanded
            states[key] = !expanded()
            rebuild()
            this@SessionInfoSections.revalidate()
            this@SessionInfoSections.repaint()
        }

        fun visible(): List<InfoRow> = if (parentMatches) page.rows else page.rows.filter(::matches)

        fun rebuild() {
            val expanded = expanded()
            val rows = visible()
            chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
            val catalogs = rows.mapNotNull { it.children }
            count.text = when {
                !page.reported -> if (service != null) msg(page.emptyKey) else ""
                !page.showCalls -> rows.size.toString()
                catalogs.isNotEmpty() && catalogs.all { it.reported && !it.historyOnly } ->
                    ImuxBundle.message("session.info.catalog", catalogs.size, rows.sumOf { row ->
                        row.children?.rows.orEmpty().count { matchesOwn(row) || matchesOwn(it) }
                    })
                catalogs.isNotEmpty() -> ImuxBundle.message("session.info.servers", catalogs.size)
                page.historyOnly -> "${msg("session.info.used")} · ${rows.size}"
                else -> ImuxBundle.message("session.info.items", rows.size)
            }
            count.toolTipText = count.text
            numbers.removeAll()
            if (page.showCalls && (service != null || rows.isNotEmpty())) {
                val calls = if (service != null) service.calls
                    else sumCalls(rows.filterNot { it.failed }.map(::visibleCalls))
                if (service != null && service.calls == null && service.status.isNotEmpty())
                    numbers.add(secondary(service.status))
                else numbers.add(callNumbers(calls, page.hasSubagents))
            }
            summary.text = when {
                expanded || service != null -> ""
                page.showCalls && page.reported -> ""
                !page.reported || page.rows.isEmpty() -> msg(page.emptyKey)
                else -> rows.joinToString(" · ") { it.title }
            }
            summary.horizontalAlignment = JBLabel.RIGHT
            body.removeAll()
            body.isVisible = expanded
            if (expanded) {
                when {
                    rows.isEmpty() -> body.add(secondary(msg(
                        if (query.isNotEmpty() && page.reported && page.rows.isNotEmpty()) "session.info.noMatches" else page.emptyKey
                    )).apply {
                        border = JBUI.Borders.empty(6, 16, 10, 16)
                    })
                    else -> {
                        val max = rows.mapNotNull(::visibleCalls).maxOfOrNull { it.main + it.sub }?.coerceAtLeast(1) ?: 1
                        rows.forEach { row ->
                            if (row.children != null) body.add(Section(row.children, "$key/${row.title}",
                                row.copy(calls = visibleCalls(row), status = if (matchesOwn(row)) row.status else ""), max, matchesOwn(row)))
                            else body.add(rowComponent(row, max, page, ::rebuild))
                        }
                    }
                }
            }
            body.revalidate()
            body.repaint()
        }
    }

    private fun visibleCalls(row: InfoRow): InfoCalls? =
        if (row.children == null || matchesOwn(row)) row.calls
        else sumCalls(row.children.rows.filter(::matchesOwn).map { it.calls })

    private fun sumCalls(values: List<InfoCalls?>): InfoCalls? {
        if (values.isEmpty() || values.any { it == null }) return null
        return InfoCalls(values.sumOf { it!!.main }, values.sumOf { it!!.sub })
    }

    private fun rowComponent(row: InfoRow, maxCalls: Int, page: InfoPage, refresh: () -> Unit): JComponent = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 16))
        if (page.showCalls && !row.failed) add(callNumbers(row.calls, page.hasSubagents), BorderLayout.EAST)
        add(rowContent(row, maxCalls, page, refresh))
    }

    private fun rowContent(row: InfoRow, maxCalls: Int, page: InfoPage, refresh: () -> Unit) = JPanel(VerticalLayout(JBUI.scale(3))).apply {
        isOpaque = false
        val expandable = page.showCalls && (row.location != null || row.detail.length > 100)
        val headerToggle = expandable && row.label == null && !row.title.startsWith("mcp__")
        if (!headerToggle) add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(bold(row.label ?: if (row.title.startsWith("mcp__")) row.title.substringAfterLast("__") else row.title))
            if (row.status.isNotEmpty()) add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                isOpaque = false
                if (row.failed) add(JBLabel(AllIcons.General.Warning), BorderLayout.WEST)
                add(secondary(row.status))
            }, BorderLayout.EAST)
        })
        val key = page.name to row.title
        val expanded = if (query.isEmpty()) key in openDetails else searchDetails[key] ?: true
        val description = if (expandable && !expanded && row.detail.length > 100) row.detail.take(98) + "…" else row.detail
        if (description.isNotEmpty()) add(wrapped(description, wordWrap = true))
        if (expandable) {
            val toggle = javax.swing.JButton(row.title, if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight).apply {
                isContentAreaFilled = false
                isBorderPainted = false
                border = JBUI.Borders.empty()
                horizontalAlignment = javax.swing.SwingConstants.LEFT
                foreground = if (headerToggle) UIUtil.getLabelForeground() else subCallsColor
                font = if (headerToggle) UIUtil.getLabelFont().deriveFont(Font.BOLD) else JBUI.Fonts.smallFont()
                toolTipText = row.location ?: row.title
                addActionListener {
                    if (query.isNotEmpty()) searchDetails[key] = !expanded
                    else if (!openDetails.add(key)) openDetails.remove(key)
                    refresh()
                    this@SessionInfoSections.revalidate()
                    this@SessionInfoSections.repaint()
                }
            }
            if (headerToggle) add(toggle, 0) else add(toggle)
        } else if (row.label != null || row.title.startsWith("mcp__")) add(JBLabel(row.title).apply {
            toolTipText = row.title
            foreground = subCallsColor
            font = JBUI.Fonts.create(Font.MONOSPACED, UIUtil.getLabelFont().size - 1)
        })
        row.location?.takeIf { it.isNotBlank() && (!expandable || expanded) }?.let { path ->
            add(wrapped(path, wordWrap = false).apply {
                font = UIUtil.getLabelFont().deriveFont(UIUtil.getLabelFont().size2D * 0.9f)
                toolTipText = path
            })
        }
        if (!page.showCalls) row.calls?.let { add(CallsBar(it, maxCalls, accent)) }
    }

    private fun wrapped(text: String, wordWrap: Boolean) = JBTextArea().apply {
        // 文字框一填入文字，光标就移到末尾，并排队「稍后把外层滚动视图拽到光标处」；一展开一长串技能，
        // 最后一个框在列表最底下，整个列表就跳到了底部。所以先关掉光标跟随、再填文字（构造时直接传文字就晚了）。
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
        this.text = text
        isEditable = false
        lineWrap = true
        wrapStyleWord = wordWrap
        isOpaque = false
        border = null
        font = UIUtil.getLabelFont()
        foreground = UIUtil.getContextHelpForeground()
    }

    private fun bold(value: String) = SelectableInfoText(value).apply { font = font.deriveFont(Font.BOLD) }
    private fun secondary(value: String) = JBLabel(value).apply { foreground = UIUtil.getContextHelpForeground() }
    private fun msg(key: String) = ImuxBundle.message(key)
}

/** MCP 调用次数横条：主对话实色、子代理淡色，长度按本组最多的那个服务归一。 */
internal class CallsBar(val calls: InfoCalls, private val max: Int, private val accent: Color) : JComponent() {
    init {
        preferredSize = Dimension(JBUI.scale(100), JBUI.scale(4))
        minimumSize = Dimension(0, JBUI.scale(4))
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = height
            g2.color = JBColor.namedColor("ProgressBar.trackColor", JBColor(0xDFE1E5, 0x393B40))
            g2.fillRoundRect(0, 0, width, height, arc, arc)
            val main = (width * calls.main.toDouble() / max).toInt()
            val sub = (width * calls.sub.toDouble() / max).toInt()
            g2.color = subCallsColor
            if (sub > 0) g2.fillRoundRect(0, 0, main + sub, height, arc, arc)
            g2.color = accent
            if (main > 0) g2.fillRoundRect(0, 0, main, height, arc, arc)
        } finally {
            g2.dispose()
        }
    }
}
