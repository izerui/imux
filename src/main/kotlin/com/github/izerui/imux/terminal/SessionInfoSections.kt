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

private const val TOGGLE_ACTION = "imux.sessionInfo.toggleSection"

/** 箭头与后面内容的间隔（未缩放）；服务行与技能、工具那一项共用，两处箭头和名字才能上下对齐。 */
private const val SERVICE_ARROW_GAP = 4

/**
 * 会话信息弹窗的列表：一次显示一个分段（MCP、技能或其他工具）的条目，被上方搜索框筛选。
 * 分段本身没有标题行、始终展开；MCP 服务这一层可折叠，展开后是它的工具。
 *
 * 平台没有「可折叠行 + 跨层筛选」的现成组件（`CollapsiblePanel` 只在 UI DSL 表单里），所以服务行自己拼，
 * 使用 JBLabel、官方 Chevron 图标与主题色；次数和调用条只显示合计（主对话＋子代理），用品牌色 [accent]。
 *
 * 刷新时只重建内容变了的分段，没变的原样保留，里面选中的文字不会丢。
 */
internal class SessionInfoSections(private val accent: Color) : SessionInfoRows() {
    private val sections = linkedMapOf<String, Section>()

    /** 用户亲手展开过的服务（默认收起）。 */
    private val userExpanded = mutableMapOf<String, Boolean>()
    // 搜索中的展开 / 收起只影响当前搜索词；清空后仍恢复搜索前的状态。搜索时命中的服务默认展开。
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

    /** 搜索后这个分段还剩几条（服务按自身或任一工具命中算）；分段按钮上的数量用它。 */
    fun matchingCount(page: InfoPage): Int = page.rows.count(::matches)

    private fun isServiceExpanded(key: String): Boolean =
        if (query.isNotEmpty()) searchExpanded[key] ?: true else userExpanded[key] ?: false

    /** 测试用：某个分段当前显示的条目。 */
    internal fun visibleTitles(name: String): List<String> = sections[name]?.visible().orEmpty().map { it.title }

    internal fun sectionComponent(name: String): JComponent? = sections[name]

    private fun matches(row: InfoRow): Boolean =
        matchesOwn(row) || row.children?.rows.orEmpty().any(::matches)

    private fun matchesOwn(row: InfoRow): Boolean =
        query.isEmpty() || listOf(row.title, row.label.orEmpty(), row.detail, row.status, row.location.orEmpty())
            .any { it.contains(query, ignoreCase = true) }

    /**
     * 一个分段（[service] 为 null，没有标题行、始终展开），或分段里的一个 MCP 服务（有标题行，可折叠，展开后是工具）。
     */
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
        private val numbers = JPanel(BorderLayout()).apply { isOpaque = false }
        private val body = JPanel(VerticalLayout(0)).apply { isOpaque = false }

        /**
         * 服务标题行里名字左边的宽度：箭头、箭头后的空隙、服务图标和图标后的空隙。
         * 展开后的工具缩进这么多，工具名正好与服务名上下对齐（行自身的左内边距与标题行同为 16）。
         */
        private var nameOffset = 0

        // 整行任何一处都能点：标题行和它里面的每个子组件都挂同一个监听，不依赖事件能否冒泡到外层。
        // 次数是每次刷新重建的，重建后也要挂上（见 [rebuild]）。
        private val click = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                header.requestFocusInWindow()
                toggleSection()
            }
        }

        private fun listen(c: Component) {
            c.addMouseListener(click)
            (c as? Container)?.components?.forEach(::listen)
        }

        init {
            isOpaque = false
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
            // 版式与技能那一项一样：箭头贴左内边距 16，箭头后空 4 再接内容（服务图标 + 名字），见 [rowContent]。
            header = JPanel(BorderLayout(JBUI.scale(SERVICE_ARROW_GAP), 0)).apply {
                isOpaque = false
                isFocusable = service != null
                border = JBUI.Borders.empty(12, 16, 12, 16)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                getAccessibleContext().accessibleName = service?.title ?: page.name
                add(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(chevron, BorderLayout.NORTH)
                }, BorderLayout.WEST)
                add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                    isOpaque = false
                    add(JPanel(VerticalLayout(JBUI.scale(5))).apply {
                        isOpaque = false
                        add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                            isOpaque = false
                            if (service?.label == null) add(title)
                            else {
                                add(title, BorderLayout.WEST)
                                add(secondary(service.title).apply { font = JBUI.Fonts.smallFont() })
                            }
                        })
                        service?.calls?.let { add(CallsBar(it, maxCalls, accent)) }
                    })
                    add(count, BorderLayout.EAST)
                })
                add(numbers.apply { border = JBUI.Borders.emptyLeft(4) }, BorderLayout.EAST)
                // 服务行拿到焦点（Tab 过来）时，空格和回车都切换展开。
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), TOGGLE_ACTION)
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), TOGGLE_ACTION)
                actionMap.put(TOGGLE_ACTION, object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = toggleSection()
                })
            }
            if (service != null) {
                nameOffset = AllIcons.General.ChevronDown.iconWidth + JBUI.scale(SERVICE_ARROW_GAP) +
                    (title.icon?.let { it.iconWidth + title.iconTextGap } ?: 0)
                border = JBUI.Borders.customLineTop(JBColor.border())
                listen(header)
                add(header, BorderLayout.NORTH)
            }
            add(body, BorderLayout.CENTER)
            rebuild()
        }

        fun update(next: InfoPage) {
            page = next
            rebuild()
        }

        fun expanded(): Boolean = service == null || isServiceExpanded(key)

        private fun toggleSection() {
            if (service == null) return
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
            if (service != null) {
                chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
                count.text = when {
                    !page.reported -> msg(page.emptyKey)
                    page.historyOnly -> "${msg("session.info.used")} · ${rows.size}"
                    else -> ImuxBundle.message("session.info.items", rows.size)
                }
                count.toolTipText = count.text
                numbers.removeAll()
                if (service.calls == null && service.status.isNotEmpty()) numbers.add(secondary(service.status))
                else numbers.add(callNumbers(service.calls, accent))
                numbers.components.forEach(::listen)
            }
            body.removeAll()
            body.isVisible = expanded
            if (service != null) {
                // 有能展开的工具时，工具名前面先让出展开箭头的位置；箭头往左挂出去，名字仍和服务名对齐。
                val arrow = if (rows.any { expandable(it, page) }) AllIcons.General.ChevronRight.iconWidth + JBUI.scale(4) else 0
                body.border = leftPad(nameOffset - arrow)
            }
            if (expanded) {
                if (service == null && page.historyOnly) {
                    body.add(secondary(msg("session.info.used")).apply { border = JBUI.Borders.empty(6, 16) })
                }
                when {
                    rows.isEmpty() -> body.add(secondary(msg(
                        if (query.isNotEmpty() && page.reported && page.rows.isNotEmpty()) "session.info.noMatches" else page.emptyKey
                    )).apply {
                        border = JBUI.Borders.empty(6, 16, 10, 16)
                    })
                    else -> {
                        val max = rows.mapNotNull(::visibleCalls).maxOfOrNull { it.total }?.coerceAtLeast(1) ?: 1
                        rows.forEach { row ->
                            if (row.children != null) body.add(Section(row.children, "$key/${row.title}",
                                row.copy(calls = visibleCalls(row), status = if (matchesOwn(row)) row.status else ""), max, matchesOwn(row)))
                            else body.add(rowComponent(row, max, page))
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

    private fun rowComponent(row: InfoRow, maxCalls: Int, page: InfoPage): JComponent = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 16))
        // 次数与名字同一行对齐，不随说明、路径的行数往下居中。
        if (page.showCalls && !row.failed) add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(callNumbers(row.calls, accent), BorderLayout.NORTH)
        }, BorderLayout.EAST)
        // 展开 / 收起一项只重建这一项的内容；整段重建会让别的项一起重排、丢掉选中的文字。
        fun fill(content: JComponent? = null) {
            content?.let(::remove)
            lateinit var next: JComponent
            next = rowContent(row, maxCalls, page) { fill(next) }
            add(next, BorderLayout.CENTER)
        }
        fill()
    }

    /** 带路径或长说明的项可以展开。 */
    private fun expandable(row: InfoRow, page: InfoPage) = page.showCalls && (row.location != null || row.detail.length > 100)

    /**
     * 一项的固定版式，每一项都一样：第一行［展开箭头］名字＋原名，第二行说明，第三行文件路径。
     * 能展开的项，箭头一律在最前面、和名字一起是一个按钮（与 MCP 服务行的箭头位置一致）；同一列表里不能展开的项
     * 前面空出箭头的宽度，名字上下对齐。收起时说明截短、不显示路径。没有中文名时名字就是原名；MCP 工具全名在悬停里。
     */
    private fun rowContent(row: InfoRow, maxCalls: Int, page: InfoPage, refresh: () -> Unit) = JPanel(VerticalLayout(JBUI.scale(3))).apply {
        isOpaque = false
        val expandable = expandable(row, page)
        val indent = !expandable && page.rows.any { expandable(it, page) }
        val key = page.name to row.title
        val expanded = if (query.isEmpty()) key in openDetails else searchDetails[key] ?: true
        val mcpTool = row.title.startsWith("mcp__")
        val chevron = AllIcons.General.ChevronRight
        val gap = JBUI.scale(SERVICE_ARROW_GAP)
        // 第一行：［箭头］名字＋原名，右边是状态。
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            // 名字和原名一起排一行，放不下时两者一起收窄，不会被硬裁。
            add(JPanel(ShrinkRowLayout()).apply {
                isOpaque = false
                val name = row.label ?: if (mcpTool && !expandable) null else row.title
                when {
                    expandable -> add(object : javax.swing.JButton(name ?: row.title, if (expanded) AllIcons.General.ChevronDown else chevron) {
                        // 平台按钮外观自带内边距和最小宽度，会让后面的原名比别的行多空一截；按内容算宽度。
                        override fun getPreferredSize(): Dimension {
                            val fm = getFontMetrics(font)
                            return Dimension((icon?.iconWidth ?: 0) + iconTextGap + fm.stringWidth(text) + insets.left + insets.right,
                                maxOf(fm.height, icon?.iconHeight ?: 0) + insets.top + insets.bottom)
                        }
                    }.apply {
                        isContentAreaFilled = false
                        isBorderPainted = false
                        // 与 MCP 服务行一样，能点开的地方鼠标变成手型。
                        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                        border = JBUI.Borders.emptyRight(6)
                        iconTextGap = gap
                        horizontalAlignment = javax.swing.SwingConstants.LEFT
                        foreground = UIUtil.getLabelForeground()
                        font = UIUtil.getLabelFont().deriveFont(Font.BOLD)
                        toolTipText = row.location ?: row.title
                        addActionListener {
                            if (query.isNotEmpty()) searchDetails[key] = !expanded
                            else if (!openDetails.add(key)) openDetails.remove(key)
                            refresh()
                            this@SessionInfoSections.revalidate()
                            this@SessionInfoSections.repaint()
                        }
                    })
                    // 没有中文名的 MCP 工具：名字就是全名，太长时省略，悬停看全。
                    name == null -> add(idLabel(row.title).apply { font = font.deriveFont(Font.BOLD); foreground = UIUtil.getLabelForeground() })
                    // 与能展开那几项的名字按钮同样的字体和右边距，名字和原名之间的空隙一样宽。
                    else -> add(JBLabel(name).apply {
                        font = UIUtil.getLabelFont().deriveFont(Font.BOLD)
                        border = JBUI.Borders.emptyRight(6)
                        toolTipText = name
                    })
                }
                // 有中文名时后面跟原名（MCP 工具去掉「mcp__服务__」前缀）。
                if (row.label != null) add(idLabel(row.title, row.title.substringAfterLast("__")))
            }.apply { if (indent) border = leftPad(chevron.iconWidth + gap) })
            if (row.status.isNotEmpty()) add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                isOpaque = false
                if (row.failed) add(JBLabel(AllIcons.General.Warning), BorderLayout.WEST)
                add(secondary(row.status))
            }, BorderLayout.EAST)
        })
        // 说明和路径与名字左对齐（能展开的项让开箭头的宽度）。
        val textIndent = if (expandable || indent) chevron.iconWidth + gap else 0
        // 第二行：说明。
        val description = if (expandable && !expanded && row.detail.length > 100) row.detail.take(98) + "…" else row.detail
        if (description.isNotEmpty()) add(wrapped(description, wordWrap = true).apply { border = leftPad(textIndent) })
        // 第三行：文件路径（可展开的项展开后才显示）。
        row.location?.takeIf { it.isNotBlank() && (!expandable || expanded) }?.let { path ->
            add(wrapped(path, wordWrap = false).apply {
                font = UIUtil.getLabelFont().deriveFont(UIUtil.getLabelFont().size2D * 0.9f)
                toolTipText = path
                border = leftPad(textIndent)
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


    /** 等宽小字的原名；放不下时显示省略号，悬停看全名。 */
    private fun idLabel(value: String, shown: String = value) = JBLabel(shown).apply {
        toolTipText = value
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.create(Font.MONOSPACED, UIUtil.getLabelFont().size - 1)
    }

    /**
     * 左边空出 [px] 个已缩放的像素。图标宽度和 JBUI.scale 的结果已经按缩放算过，交给 JBUI.Borders.emptyLeft 会再放大一次，
     * 缩放 150%、200% 时缩进就对不齐了。
     */
    private fun leftPad(px: Int) = javax.swing.BorderFactory.createEmptyBorder(0, px.coerceAtLeast(0), 0, 0)

    private fun secondary(value: String) = JBLabel(value).apply { foreground = UIUtil.getContextHelpForeground() }
    private fun msg(key: String) = ImuxBundle.message(key)
}

/** MCP 调用次数横条：一根品牌色的条，长度是合计次数按本组最多的那个服务归一。 */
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
            val filled = (width * calls.total.toDouble() / max).toInt().coerceAtMost(width)
            g2.color = accent
            if (filled > 0) g2.fillRoundRect(0, 0, filled, height, arc, arc)
        } finally {
            g2.dispose()
        }
    }
}
