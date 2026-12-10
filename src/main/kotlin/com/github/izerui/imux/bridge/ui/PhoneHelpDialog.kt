package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.BrandButton
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.PluginLanguage
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.TopGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Component.BaselineResizeBehavior
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.geom.Path2D
import javax.swing.Action
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ScrollPaneConstants
import javax.swing.Scrollable
import javax.swing.SwingConstants

/**
 * 手机上能发什么：停止词、确认怎么回、能直接对会话说的话。
 * 这些都只在手机聊天里生效，IDE 里原本看不到，用户不翻文档就不知道。
 *
 * 从某个会话的手机弹窗打开，所以知道是哪个智能体、连着哪个机器人（[connection]，没连接为 null）：
 * 头部用这个智能体的品牌色条和图标，「回答确认」一节只写这个智能体能用的回法。
 */
internal class PhoneHelpDialog(
    project: Project,
    private val agent: AgentType,
    private val connection: PhoneCard?,
) : DialogWrapper(project) {
    init {
        title = ImuxBundle.message("bridge.help.title")
        init()
    }

    // 头部固定在上面；内容比一屏长，定高加滚动，宽度跟着窗口走，说明随之重新折行
    override fun createCenterPanel(): JComponent =
        JPanel(BorderLayout()).apply {
            add(PhoneHelpHeader(agent, phoneHelpSubtitle(agent, connection)), BorderLayout.NORTH)
            add(
                JBScrollPane(ViewportWidth(phoneHelpPanel(agent = agent))).apply {
                    border = JBUI.Borders.empty()
                    horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                    preferredSize = JBUI.size(600, 456)
                },
                BorderLayout.CENTER,
            )
        }

    /**
     * 底部只有一个品牌色「知道了」。平台按钮画不出各智能体的品牌色（见 [BrandButton]），所以不用 [createActions]
     * 生成的按钮；回车照常关闭（按钮上画着回车键帽），Esc 由 DialogWrapper 自己处理。
     */
    override fun createSouthPanel(): JComponent =
        JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 16))
            add(BrandButton(agent, ImuxBundle.message("bridge.help.ok"), onClick = ::doOKAction))
            registerKeyboardAction({ doOKAction() }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        }

    override fun createActions(): Array<Action> = emptyArray()

    /** 紧凑样式：内容区不加窗口内边距，头部色带才能贴着窗口左上角（与「先聊再做」对话框一致）。 */
    override fun getStyle(): DialogStyle = DialogStyle.COMPACT
}

/** 头部副标题：连着哪个机器人（平台）、发给哪个智能体的会话；没连接时说连上后发给谁。 */
internal fun phoneHelpSubtitle(
    agent: AgentType,
    connection: PhoneCard?,
    language: PluginLanguage = ImuxBundle.currentLanguage(),
): String =
    if (connection != null) {
        ImuxBundle.message(language, "bridge.help.subtitle.bound", connection.name, connection.channel, agent.displayName)
    } else {
        ImuxBundle.message(language, "bridge.help.subtitle.unbound", agent.displayName)
    }

/**
 * 说明内容。要与 TerminalKeys、HookReplies 的实际行为一致（PhoneHelpTest 逐个语言核对）；
 * 1、2 各语言都认，写死在这里，其余要发的词随语言放进资源包，多个用 | 隔开。
 * 分四张卡片：发任务、停止、回答确认、直接对会话说。Claude Code 的权限、提问、计划都能从手机回答（靠它的 hook），
 * 列出回法；Codex 只有 /review 审查菜单能答（菜单发到手机时自带用法），Pi 都答不了，这两个只放一段说明。
 */
internal fun phoneHelpPanel(
    language: PluginLanguage = ImuxBundle.currentLanguage(),
    agent: AgentType = AgentType.CLAUDE,
): JComponent {
    fun msg(key: String): String = ImuxBundle.message(language, key)

    fun words(key: String): List<String> = msg(key).split('|').map(String::trim).filter(String::isNotEmpty)

    // 每张卡片是独立的网格，左列各算各的会参差不齐；统一取最宽一行，说明才对得齐
    val keyColumns = mutableListOf<Chips>()
    val keyColumnWidth by lazy { keyColumns.maxOf { it.naturalWidth } }

    fun Panel.subtitle(key: String, first: Boolean = false) {
        row { label(msg(key)).applyToComponent { foreground = UIUtil.getContextHelpForeground() } }
            .topGap(if (first) TopGap.NONE else TopGap.SMALL)
    }

    fun Panel.keyRow(keys: List<String>, descKey: String) {
        val chips = Chips(keys) { keyColumnWidth }.also(keyColumns::add)
        // 不设 AlignY：同一行按文字基线对齐，标签里的词和说明首行才平齐（标签有底色内边距，顶对齐会错开）
        row {
            cell(chips)
            text(msg(descKey), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL)
        }
    }

    // 卡片竖着排、固定间距；每张卡片里是各自的 UI DSL 网格
    val column = JPanel(VerticalLayout(JBUI.scale(12))).apply { isOpaque = false }

    fun section(icon: Icon, titleKey: String, scope: String? = null, content: Panel.() -> Unit) {
        column.add(SectionCard(SectionTitle(icon, msg(titleKey), scope), panel(content)))
    }

    val confirmSupported = agent == AgentType.CLAUDE
    column.add(panel { row { comment(msg("bridge.help.intro"), MAX_LINE_LENGTH_WORD_WRAP) } }.apply { isOpaque = false })
    run {

        section(AllIcons.Actions.Execute, "bridge.help.section.task") {
            keyRow(words("bridge.help.task.text.keys"), "bridge.help.task.text")
            keyRow(words("bridge.help.task.file.keys"), "bridge.help.task.file")
        }

        section(AllIcons.Actions.Suspend, "bridge.help.section.stop") {
            keyRow(words("bridge.help.stop.keys"), "bridge.help.stop")
        }

        val scope =
            when (agent) {
                AgentType.CLAUDE -> ImuxBundle.message(language, "bridge.help.confirm.scope", agent.displayName)
                AgentType.CODEX -> msg("bridge.help.confirm.codex.scope")
                AgentType.PI -> msg("bridge.help.confirm.unsupported")
            }
        section(AllIcons.Actions.Help, "bridge.help.section.confirm", scope) {
            if (confirmSupported) {
                subtitle("bridge.help.confirm.permission", first = true)
                keyRow(listOf("1") + words("bridge.help.permission.allow.keys"), "bridge.help.permission.allow")
                keyRow(listOf("2") + words("bridge.help.permission.deny.keys"), "bridge.help.permission.deny")
                keyRow(words("bridge.help.other"), "bridge.help.permission.other")

                subtitle("bridge.help.confirm.question")
                keyRow(words("bridge.help.question.number.keys"), "bridge.help.question.number")
                keyRow(words("bridge.help.other"), "bridge.help.question.other")

                subtitle("bridge.help.confirm.plan")
                keyRow(listOf("1"), "bridge.help.plan.first")
                keyRow(listOf("2"), "bridge.help.plan.second")
                keyRow(words("bridge.help.plan.deny.keys"), "bridge.help.plan.deny")
                keyRow(words("bridge.help.other"), "bridge.help.plan.other")

                row { comment(msg("bridge.help.confirm.note"), MAX_LINE_LENGTH_WORD_WRAP) }.topGap(TopGap.SMALL)
            } else {
                // Codex 只有 /review 审查菜单能从手机答（见 CodexReviewMenu），其余框与 Pi 一样答不了
                val note =
                    if (agent == AgentType.CODEX) {
                        msg("bridge.help.confirm.codex.note")
                    } else {
                        ImuxBundle.message(language, "bridge.help.confirm.unsupported.note", agent.displayName)
                    }
                row { cell(DashedNote(note)).align(AlignX.FILL) }
            }
        }

        section(AllIcons.Toolwindows.ToolWindowMessages, "bridge.help.section.ask") {
            // 整句话做气泡，左列放不下，改成上面一句、下面说明
            ASK_ROWS.forEachIndexed { i, id ->
                row { cell(Chips(words("bridge.help.ask.$id.keys"), bubble = true)) }.topGap(if (i == 0) TopGap.NONE else TopGap.SMALL)
                row { comment(msg("bridge.help.ask.$id"), MAX_LINE_LENGTH_WORD_WRAP) }
            }
            row { comment(msg("bridge.help.ask.note"), MAX_LINE_LENGTH_WORD_WRAP) }.topGap(TopGap.SMALL)
        }
    }
    return column
}

private val ASK_ROWS = listOf("file", "pair", "review", "status")
private val CHIP_BACKGROUND = JBColor.namedColor("Tag.background", JBColor(0xE4E6EB, 0x43454A))
private val ICON_TILE_BACKGROUND = JBColor(0xEBECF0, 0x393B40)
private val NOTE_BACKGROUND = JBColor(0xF7F8FA, 0x2F3136)

/** 头部：左侧斜切品牌色条，上面骑一个智能体图标块，右边是标题和副标题。与会话信息、会话轨迹同一套做法。 */
internal class PhoneHelpHeader(private val agent: AgentType, subtitle: String) : JPanel(BorderLayout(JBUI.scale(12), 0)) {
    // 机器人名很长时省略显示，悬停看全文
    val subtitleLabel = JBLabel(subtitle).apply {
        foreground = UIUtil.getContextHelpForeground()
        toolTipText = subtitle
    }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(14, 14, 14, 16))
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                // 标题从色带右边开始：图标块宽 36，后面空出到色带右缘再留一点
                border = JBUI.Borders.emptyRight(HEADER_BAND - 14 - 36 + 14)
                add(AgentTile(AgentIcons.forAgent(agent)), BorderLayout.CENTER)
            },
            BorderLayout.WEST,
        )
        add(
            JPanel(VerticalLayout(JBUI.scale(3))).apply {
                isOpaque = false
                add(JBLabel(ImuxBundle.message("bridge.help.heading")).apply { font = JBFont.label().biggerOn(1f).asBold() })
                add(subtitleLabel)
            },
            BorderLayout.CENTER,
        )
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val band = JBUI.scale(HEADER_BAND)
            val (from, to) = AgentBrand.gradient(agent)
            g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
            g2.fill(Polygon(intArrayOf(0, band, (band * 0.7).toInt(), 0), intArrayOf(0, 0, height, height), 4))
        } finally {
            g2.dispose()
        }
    }
}

private const val HEADER_BAND = 78

/** 骑在色带上的图标块：面板底色的圆角方块，中间是放大的智能体图标。 */
private class AgentTile(icon: Icon) : JComponent() {
    private val scaled = IconUtil.scale(icon, null, 22f / 16f)

    init {
        preferredSize = JBUI.size(36, 36)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(9)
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

/** 卡片标题：灰底小图标块 + 加粗标题，[scope] 给了就灰字靠右（「回答确认」写适用于哪个会话）。 */
internal class SectionTitle(icon: Icon, title: String, scope: String?) : JPanel(BorderLayout(JBUI.scale(8), 0)) {
    val scopeLabel: JBLabel? = scope?.let { JBLabel(it).apply { foreground = UIUtil.getContextHelpForeground(); font = JBFont.small() } }

    init {
        isOpaque = false
        add(
            JPanel(HorizontalLayout(JBUI.scale(8))).apply {
                isOpaque = false
                add(IconTile(IconUtil.colorize(icon, NamedColorUtil.getInactiveTextColor())))
                add(JBLabel(title).apply { font = JBFont.label().asBold() })
            },
            BorderLayout.WEST,
        )
        scopeLabel?.let { add(it, BorderLayout.EAST) }
    }
}

/** 18×18 灰底圆角方块里放一个 12 的图标。 */
private class IconTile(icon: Icon) : JComponent() {
    private val scaled = IconUtil.scale(icon, null, 12f / 16f)

    init {
        preferredSize = JBUI.size(18, 18)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = ICON_TILE_BACKGROUND
            val arc = JBUI.scale(5)
            g2.fillRoundRect(0, 0, width, height, arc, arc)
        } finally {
            g2.dispose()
        }
        scaled.paintIcon(this, g, (width - scaled.iconWidth) / 2, (height - scaled.iconHeight) / 2)
    }
}

/** 一张分组卡片：细边框圆角，标题在上，内容在下。 */
internal class SectionCard(val title: SectionTitle, content: JComponent) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(10, 12)
        add(title, BorderLayout.NORTH)
        add(content.apply { isOpaque = false }, BorderLayout.CENTER)
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = JBColor.border()
            val arc = JBUI.scale(8)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
    }
}

/** 虚线框里的一段说明：这个会话在手机上做不了的事。 */
internal class DashedNote(val text: String) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        border = JBUI.Borders.empty(8, 10)
        // 跟其他说明一样随宽度折行：对话框可以拖窄
        add(panel { row { text(text, MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).applyToComponent { foreground = UIUtil.getContextHelpForeground() } } }.apply { isOpaque = false })
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            g2.color = NOTE_BACKGROUND
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = JBColor.border()
            g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, floatArrayOf(JBUI.scale(4).toFloat(), JBUI.scale(3).toFloat()), 0f)
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** 宽度始终等于可视区域，只在竖直方向滚动。 */
private class ViewportWidth(content: JComponent) : JPanel(BorderLayout()), Scrollable {
    init {
        isOpaque = false
        // 四周留白；右侧多留，文字不贴着滚动条
        border = JBUI.Borders.empty(12, 16, 16, 16)
        add(content)
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/** 一组词并排成标签；给了 [columnWidth] 就按它占宽，作为对齐的左列。[bubble] 画成聊天气泡。 */
internal class Chips(words: List<String>, bubble: Boolean = false, private val columnWidth: (() -> Int)? = null) :
    JPanel(HorizontalLayout(JBUI.scale(if (bubble) 6 else 4))) {
    constructor(words: List<String>, columnWidth: () -> Int) : this(words, false, columnWidth)

    init {
        isOpaque = false
        words.forEach { add(Chip(it, bubble)) }
    }

    val naturalWidth: Int get() = super.getPreferredSize().width

    override fun getPreferredSize(): Dimension =
        super.getPreferredSize().let { natural -> columnWidth?.let { Dimension(it(), natural.height) } ?: natural }

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getBaseline(width: Int, height: Int): Int {
        val first = getComponent(0)
        doLayout()
        return first.y + first.getBaseline(first.width, first.height)
    }

    override fun getBaselineResizeBehavior(): BaselineResizeBehavior = BaselineResizeBehavior.CONSTANT_ASCENT
}

/**
 * 圆角底色的小标签：一眼看出哪些是要原样发的词。
 * [bubble] 为真时画成聊天气泡（左下角尖一些），用于「直接对会话说」的整句话：意思对就行，不是命令。
 */
internal class Chip(text: String, val bubble: Boolean = false) : JBLabel(text) {
    init {
        border = if (bubble) JBUI.Borders.empty(3, 10) else JBUI.Borders.empty(1, 7)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = CHIP_BACKGROUND
            if (bubble) {
                g2.fill(bubbleShape(width.toFloat(), height.toFloat(), JBUI.scale(10).toFloat(), JBUI.scale(3).toFloat()))
            } else {
                val arc = JBUI.scale(8)
                g2.fillRoundRect(0, 0, width, height, arc, arc)
            }
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** 三个角半径 [r]、左下角半径 [tail] 的圆角矩形。 */
private fun bubbleShape(w: Float, h: Float, r: Float, tail: Float): Path2D.Float =
    Path2D.Float().apply {
        moveTo(r, 0f)
        lineTo(w - r, 0f)
        quadTo(w, 0f, w, r)
        lineTo(w, h - r)
        quadTo(w, h, w - r, h)
        lineTo(tail, h)
        quadTo(0f, h, 0f, h - tail)
        lineTo(0f, r)
        quadTo(0f, 0f, r, 0f)
        closePath()
    }
