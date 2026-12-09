package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.icons.AllIcons
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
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
 * 但只用 JBLabel、官方 Chevron 图标与主题色；数量徽章和调用条用 [accent] 品牌色自绘。
 *
 * 刷新时只重建内容变了的分组，没变的分组原样保留，里面选中的文字不会丢。
 */
internal class SessionInfoSections(private val accent: Color) : SessionInfoRows() {
    private val sections = linkedMapOf<String, Section>()

    /** 用户亲手展开 / 折叠过的分组；没碰过的按条数决定（见 [SECTION_COLLAPSE_THRESHOLD]）。 */
    private val userExpanded = mutableMapOf<String, Boolean>()
    // 搜索中的折叠只影响当前搜索词；清空后仍恢复搜索前的状态。
    private val searchExpanded = mutableMapOf<String, Boolean>()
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
        sections.values.forEach { it.rebuild() }
        revalidate()
        repaint()
    }

    fun isExpanded(name: String): Boolean = sections[name]?.page?.let(::isExpanded) ?: false

    /** 按分组本身判断，不经 [sections] 查表：分组构造时自己还没登记进去。 */
    private fun isExpanded(page: InfoPage): Boolean =
        if (query.isNotEmpty()) searchExpanded[page.name] ?: true
        else userExpanded[page.name] ?: (page.rows.size <= SECTION_COLLAPSE_THRESHOLD)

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
        query.isEmpty() || listOf(row.title, row.detail, row.status, row.location.orEmpty())
            .any { it.contains(query, ignoreCase = true) }

    private inner class Section(page: InfoPage) : JPanel(BorderLayout()) {
        var page: InfoPage = page
            private set
        private val chevron = JBLabel()
        val header: JPanel
        private val count = CountBadge(accent)
        private val summary = secondary("")
        private val body = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(18)
        }

        init {
            isOpaque = false
            border = JBUI.Borders.customLineTop(JBColor.border())
            // 标题用普通 JBLabel：可选中的文字框会把鼠标点击吃掉，点名字就展不开了。
            val title = JBLabel(page.name).apply { font = font.deriveFont(Font.BOLD) }
            header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                isFocusable = true
                border = JBUI.Borders.empty(8, 0)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                getAccessibleContext().accessibleName = page.name
                add(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                    isOpaque = false
                    add(chevron)
                    add(title)
                    add(count)
                }, BorderLayout.WEST)
                add(summary, BorderLayout.CENTER)
                // 标题行拿到焦点（Tab 过来）时，空格和回车都切换展开。
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), TOGGLE_ACTION)
                inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), TOGGLE_ACTION)
                actionMap.put(TOGGLE_ACTION, object : AbstractAction() {
                    override fun actionPerformed(e: ActionEvent) = toggle(this@Section.page.name)
                })
            }
            // 整行任何一处都能点：标题行和它里面的每个子组件都挂同一个监听，不依赖事件能否冒泡到外层。
            val click = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    header.requestFocusInWindow()
                    toggle(this@Section.page.name)
                }
            }
            fun listen(c: Component) {
                c.addMouseListener(click)
                (c as? Container)?.components?.forEach(::listen)
            }
            listen(header)
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
            rebuild()
        }

        fun update(next: InfoPage) {
            page = next
            rebuild()
        }

        fun visible(): List<InfoRow> = page.rows.filter(::matches)

        fun rebuild() {
            val expanded = isExpanded(page)
            val rows = visible()
            chevron.icon = if (expanded) AllIcons.General.ChevronDown else AllIcons.General.ChevronRight
            count.text = if (page.reported) rows.size.toString() else ""
            count.isVisible = page.reported
            summary.text = if (expanded) "" else page.rows.joinToString(" · ") { it.title }
            summary.horizontalAlignment = JBLabel.RIGHT
            body.removeAll()
            body.isVisible = expanded
            if (expanded) {
                when {
                    rows.isEmpty() -> body.add(secondary(msg(if (query.isNotEmpty()) "session.info.noMatches" else page.emptyKey)).apply {
                        border = JBUI.Borders.empty(2, 0, 10, 0)
                    })
                    page.chips -> body.add(JPanel(WrapLayout(FlowLayout.LEFT, JBUI.scale(6), JBUI.scale(6))).apply {
                        isOpaque = false
                        border = JBUI.Borders.emptyBottom(6)
                        rows.forEach { add(chip(it.title)) }
                    })
                    else -> {
                        val max = page.rows.mapNotNull { it.calls }.maxOfOrNull { it.main + it.sub }?.coerceAtLeast(1) ?: 1
                        rows.forEach { body.add(rowComponent(it, max)) }
                    }
                }
            }
            body.revalidate()
            body.repaint()
        }
    }

    private fun rowComponent(row: InfoRow, maxCalls: Int): JComponent = JPanel(VerticalLayout(JBUI.scale(3))).apply {
        isOpaque = false
        border = JBUI.Borders.emptyBottom(10)
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(bold(row.title))
            if (row.status.isNotEmpty()) add(JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
                isOpaque = false
                if (row.failed) add(JBLabel(AllIcons.General.Warning), BorderLayout.WEST)
                add(secondary(row.status))
            }, BorderLayout.EAST)
        })
        row.location?.takeIf { it.isNotBlank() }?.let { path ->
            add(wrapped(path, wordWrap = false).apply {
                font = UIUtil.getLabelFont().deriveFont(UIUtil.getLabelFont().size2D * 0.9f)
                toolTipText = path
            })
        }
        if (row.detail.isNotEmpty()) add(wrapped(row.detail, wordWrap = true))
        row.calls?.let { add(CallsBar(it, maxCalls, accent)) }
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

    private fun chip(text: String) = JBLabel(text).apply {
        font = JBUI.Fonts.create(Font.MONOSPACED, UIUtil.getLabelFont().size - 1)
        border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border()), JBUI.Borders.empty(1, 7))
    }

    private fun bold(value: String) = SelectableInfoText(value).apply { font = font.deriveFont(Font.BOLD) }
    private fun secondary(value: String) = JBLabel(value).apply { foreground = UIUtil.getContextHelpForeground() }
    private fun msg(key: String) = ImuxBundle.message(key)
}

/** 分组标题旁的数量：品牌色淡底的小圆角徽章。 */
private class CountBadge(private val accent: Color) : JBLabel() {
    init {
        border = JBUI.Borders.empty(0, 6)
        font = JBUI.Fonts.smallFont()
        foreground = ColorUtil.mix(accent, UIUtil.getLabelForeground(), 0.35)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = ColorUtil.withAlpha(accent, 0.22)
            g2.fillRoundRect(0, 0, width, height, height, height)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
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
            g2.color = ColorUtil.withAlpha(accent, 0.45)
            if (sub > 0) g2.fillRoundRect(0, 0, main + sub, height, arc, arc)
            g2.color = accent
            if (main > 0) g2.fillRoundRect(0, 0, main, height, arc, arc)
        } finally {
            g2.dispose()
        }
    }
}
