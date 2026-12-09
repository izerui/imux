package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.NamedColorUtil
import com.intellij.util.ui.UIUtil
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.time.Instant
import java.time.ZoneId
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingConstants

/** 活动条覆盖几天（含今天）。 */
internal const val ACTIVITY_DAYS = 14

/**
 * 一个智能体在本工程里的概况：几个会话、最近一次活动，以及最近 [ACTIVITY_DAYS] 天每天的活跃会话数。
 *
 * 会话只记最后活动时刻，不记每天有没有聊过，所以 [activity] 的含义是「最后一次活动落在那天的会话有几个」，
 * 由旧到新排列，最后一格是今天。界面上的提示文字照这个意思写，不说成「每天聊了几次」。
 */
internal data class AgentCard(
    val agentType: AgentType,
    val sessionCount: Int,
    val lastActiveAt: Instant?,
    val lastUsed: Boolean,
    val activity: List<Int>,
)

/** 启动器要展示的全部内容。与界面分开，单测直接检查。 */
internal data class LauncherContent(
    val cards: List<AgentCard>,
    val recent: List<AgentSession>,
) {
    /** 默认选中上次用过的智能体；没有记录（或它已被停用）就选第一个。 */
    val initialIndex: Int get() = cards.indexOfFirst { it.lastUsed }.coerceAtLeast(0)
}

/** 「最近会话」最多列几个：智能体 + 最近会话合起来不超过 9 项，数字键 1–9 都够得着。 */
internal const val LAUNCHER_RECENT_LIMIT = 5

internal fun launcherContent(
    agents: List<AgentType>,
    sessions: List<AgentSession>,
    lastUsed: AgentType?,
    now: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
): LauncherContent {
    val enabled = sessions.filter { it.agentType in agents }
    val today = now.atZone(zone).toLocalDate()
    val cards =
        agents.map { agent ->
            val own = enabled.filter { it.agentType == agent }
            val days = own.groupingBy { it.lastActiveAt.atZone(zone).toLocalDate() }.eachCount()
            AgentCard(
                agentType = agent,
                sessionCount = own.size,
                lastActiveAt = own.maxOfOrNull { it.lastActiveAt },
                lastUsed = agent == lastUsed,
                activity = (ACTIVITY_DAYS - 1 downTo 0).map { days[today.minusDays(it.toLong())] ?: 0 },
            )
        }
    val recentLimit = (9 - cards.size).coerceIn(0, LAUNCHER_RECENT_LIMIT)
    return LauncherContent(cards, enabled.sortedByDescending { it.lastActiveAt }.take(recentLimit))
}

/**
 * 左栏是一列：先智能体，后最近会话。上下键逐行走、到头不越界；数字键 1–9 直达对应行。
 */
internal class LauncherNavigation(
    private val total: Int,
    initial: Int,
) {
    var selected: Int = initial.coerceIn(0, (total - 1).coerceAtLeast(0))
        private set

    fun select(index: Int) {
        if (index in 0 until total) selected = index
    }

    fun up() = select(selected - 1)

    fun down() = select(selected + 1)

    /** 数字键 1–9 对应的序号；超出范围返回 null。 */
    fun indexOfDigit(digit: Int): Int? = (digit - 1).takeIf { digit in 1..9 && it < total }
}

/**
 * 各智能体的品牌色：选中行的底色、预览头部的斜切色带、活动条、主按钮都用它。
 *
 * `AllIcons` 和平台 Named Color 里没有第三方品牌色，只能在这里定义；每个颜色都给了亮 / 暗两套
 * （[JBColor]），随 IDE 主题切换。主按钮底色比品牌色深一档，保证白字对比度 ≥ 4.5:1；Pi 的品牌色是银灰，
 * 暗色主题下按钮用浅底深字。
 */
internal object AgentBrand {
    fun accent(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xC96442, 0xD97757)
            AgentType.CODEX -> JBColor(0x0E8A6C, 0x10A37F)
            AgentType.PI -> JBColor(0x5B606B, 0xC9CCD6)
        }

    /** 斜切色带的渐变两端：左上浅、右下深。 */
    fun gradient(agent: AgentType): Pair<Color, Color> =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xE8916F, 0xE8916F) to JBColor(0xA9503A, 0x9C4A35)
            AgentType.CODEX -> JBColor(0x5BC7A6, 0x5BC7A6) to JBColor(0x0B6B53, 0x0B5E4B)
            AgentType.PI -> JBColor(0x9AA0AB, 0xE9EBF0) to JBColor(0x3C404A, 0x6F7480)
        }

    fun buttonBackground(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xA9503A, 0xA9503A)
            AgentType.CODEX -> JBColor(0x0B7A5F, 0x0B7A5F)
            AgentType.PI -> JBColor(0x4A4F5A, 0xC9CCD6)
        }

    fun buttonForeground(agent: AgentType): Color =
        when (agent) {
            AgentType.PI -> JBColor(0xFFFFFF, 0x1E1F22)
            else -> JBColor(0xFFFFFF, 0xFFFFFF)
        }
}

/**
 * 双击 ⌘ / Ctrl / Alt 弹出的「新建会话」启动器。版式：左栏列表（智能体 + 最近会话）、右栏预览选中项，
 * 选中项用该智能体自己的品牌色（三个设计方向里用户选的是「列表 + 预览」的骨架配「斜切品牌色带」的配色）。
 *
 * 平台没有「列表 + 右侧预览」且带品牌色的现成组件，所以行背景、色带、活动条、主按钮自绘；
 * 其余颜色、字体、间距取自 JBUI / NamedColorUtil 的主题值，弹窗本身、标题栏、Esc 关闭、点外面关闭都交给
 * JBPopup，键盘绑定走 Action System。生命周期：所有快捷键以 popup 为 parent Disposable 注册，弹窗一关一起注销。
 */
internal object NewSessionLauncher {
    private const val LIST_WIDTH = 340
    private const val PREVIEW_WIDTH = 440
    private const val BODY_HEIGHT = 430
    private const val BAND_HEIGHT = 92
    private const val RECENT_TITLE_MAX = 40
    private const val PREVIEW_TITLE_MAX = 60

    /** 预览栏里标题的可用宽度：预览宽 − 左右内边距 − 图标方块 − 图标与文字的间距。 */
    private const val TITLE_WIDTH = PREVIEW_WIDTH - 26 * 2 - 56 - 14

    fun show(
        project: Project,
        title: String,
        content: LauncherContent,
        onChosen: (AgentType) -> Unit,
        onManage: () -> Unit,
    ) {
        lateinit var popup: JBPopup

        // 先关弹窗再干活：新建会话会抢焦点开标签，弹窗还开着的话焦点会被它抢回来
        fun activate(index: Int) {
            popup.closeOk(null)
            ApplicationManager.getApplication().invokeLater {
                if (index < content.cards.size) {
                    onChosen(content.cards[index].agentType)
                } else {
                    val session = content.recent[index - content.cards.size]
                    TerminalHost.getInstance(project).openResume(session.agentType, session.id, session.title)
                }
            }
        }

        val view =
            buildView(content, Instant.now(), onActivate = ::activate, onManage = {
                popup.cancel()
                onManage()
            })
        val root = view.root
        val nav = view.nav
        val refresh = view::refresh
        val itemCount = view.itemCount

        popup =
            JBPopupFactory.getInstance()
                .createComponentPopupBuilder(root, root)
                .setTitle(title)
                .setMovable(true)
                .setRequestFocus(true)
                .setFocusable(true)
                .setCancelOnClickOutside(true)
                .setCancelKeyEnabled(true)
                .createPopup()

        fun bind(vararg keys: Int, action: () -> Unit) {
            DumbAwareAction.create { action() }.registerCustomShortcutSet(
                CustomShortcutSet(*keys.map { KeyboardShortcut(KeyStroke.getKeyStroke(it, 0), null) }.toTypedArray<Shortcut>()),
                root,
                popup,
            )
        }
        bind(KeyEvent.VK_UP) { nav.up(); refresh() }
        bind(KeyEvent.VK_DOWN) { nav.down(); refresh() }
        bind(KeyEvent.VK_ENTER) { if (itemCount > 0) activate(nav.selected) }
        for (digit in 1..9) {
            bind(KeyEvent.VK_0 + digit, KeyEvent.VK_NUMPAD0 + digit) { nav.indexOfDigit(digit)?.let(::activate) }
        }

        popup.showCenteredInCurrentWindow(project)
    }

    /** 弹窗里的内容面板与它的选中状态。 */
    internal class LauncherView(
        val root: JComponent,
        val nav: LauncherNavigation,
        val itemCount: Int,
        private val onRefresh: () -> Unit,
    ) {
        fun refresh() = onRefresh()
    }

    /** 只搭内容面板，不弹窗：弹窗外壳、键盘绑定在 [show] 里。拆开也便于离屏渲染出预览图。 */
    internal fun buildView(
        content: LauncherContent,
        now: Instant,
        onActivate: (Int) -> Unit,
        onManage: () -> Unit,
    ): LauncherView {
        val itemCount = content.cards.size + content.recent.size
        val nav = LauncherNavigation(itemCount, content.initialIndex)
        val rows = mutableListOf<ListRow>()
        lateinit var refresh: () -> Unit
        val onHover: (Int) -> Unit = { nav.select(it); refresh() }

        // 宽度固定，高度至少 BODY_HEIGHT、内容更高时跟着撑开：IDE 字号调大时行不会被压扁
        val list = object : JBPanel<JBPanel<*>>() {
            override fun getPreferredSize(): Dimension =
                Dimension(JBUI.scale(LIST_WIDTH), maxOf(JBUI.scale(BODY_HEIGHT), super.getPreferredSize().height))
        }.apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineRight(JBColor.border()),
                JBUI.Borders.empty(4, 8, 8, 8),
            )
        }
        list.add(caption(ImuxBundle.message("new.session.launcher.agents")))
        content.cards.forEachIndexed { index, card ->
            val secondary =
                if (card.lastUsed) ImuxBundle.message("new.session.card.last.used") else card.agentType.vendor
            val row = ListRow(card.agentType, card.agentType.displayName, secondary, index + 1, tall = true, { onHover(index) }, { onActivate(index) })
            rows += row
            list.add(row)
        }
        if (content.recent.isNotEmpty()) {
            list.add(caption(ImuxBundle.message("new.session.popup.recent")))
            content.recent.forEachIndexed { offset, session ->
                val index = content.cards.size + offset
                val row =
                    ListRow(
                        session.agentType,
                        StringUtil.trimMiddle(oneLine(session.title), RECENT_TITLE_MAX),
                        RelativeTime.format(session.lastActiveAt, now),
                        (index + 1).takeIf { it <= 9 },
                        tall = false,
                        onHover = { onHover(index) },
                        onClick = { onActivate(index) },
                    )
                rows += row
                list.add(row)
            }
        }
        list.add(Box.createVerticalGlue())

        val preview = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            preferredSize = JBUI.size(PREVIEW_WIDTH, BODY_HEIGHT)
        }

        val footer = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(8, 14),
            )
            add(
                JBLabel(ImuxBundle.message("new.session.launcher.hint")).apply {
                    font = JBFont.small()
                    foreground = NamedColorUtil.getInactiveTextColor()
                },
                BorderLayout.WEST,
            )
            add(ActionLink(ImuxBundle.message("new.session.popup.manage")) { onManage() }.apply { font = JBFont.small() }, BorderLayout.EAST)
        }

        val root = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isFocusable = true
            add(list, BorderLayout.WEST)
            add(preview, BorderLayout.CENTER)
            add(footer, BorderLayout.SOUTH)
        }

        var shown = -1
        refresh = {
            rows.forEachIndexed { i, row -> row.setSelected(i == nav.selected) }
            if (shown != nav.selected && itemCount > 0) {
                shown = nav.selected
                preview.removeAll()
                val index = nav.selected
                preview.add(
                    if (index < content.cards.size) {
                        agentPreview(content.cards[index], now) { onActivate(index) }
                    } else {
                        sessionPreview(content.recent[index - content.cards.size], now) { onActivate(index) }
                    },
                    BorderLayout.CENTER,
                )
                preview.revalidate()
                preview.repaint()
            }
        }
        refresh()
        return LauncherView(root, nav, itemCount, refresh)
    }

    /** 标题可能取自用户消息，带换行或成串空白；列表和预览都只按一行文字处理。 */
    internal fun oneLine(title: String): String = title.replace(Regex("\\s+"), " ").trim()

    private fun caption(text: String): JComponent =
        JBLabel(text).apply {
            font = JBFont.small()
            foreground = NamedColorUtil.getInactiveTextColor()
            border = JBUI.Borders.empty(10, 10, 4, 10)
            alignmentX = 0f
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
        }

    private fun agentPreview(
        card: AgentCard,
        now: Instant,
        onActivate: () -> Unit,
    ): JComponent {
        val agent = card.agentType
        val meta =
            listOf(
                ImuxBundle.message("new.session.launcher.command") to monoChip("$ ${agent.cli}"),
                ImuxBundle.message("new.session.launcher.project") to
                    valueLabel(
                        if (card.sessionCount == 0) {
                            ImuxBundle.message("new.session.card.no.sessions")
                        } else {
                            ImuxBundle.message("new.session.card.sessions", card.sessionCount)
                        },
                    ),
                ImuxBundle.message("new.session.launcher.last.active") to
                    valueLabel(card.lastActiveAt?.let { RelativeTime.format(it, now) } ?: "—"),
            )
        val activity = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            alignmentX = 0f
            border = JBUI.Borders.emptyTop(20)
            add(
                JBPanel<JBPanel<*>>(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.emptyBottom(6)
                    add(smallGray(ImuxBundle.message("new.session.launcher.activity")), BorderLayout.WEST)
                    add(smallGray(ImuxBundle.message("new.session.launcher.today")), BorderLayout.EAST)
                },
                BorderLayout.NORTH,
            )
            add(ActivityBars(card.activity, AgentBrand.accent(agent)), BorderLayout.CENTER)
            toolTipText = ImuxBundle.message("new.session.launcher.activity.tooltip")
        }
        return PreviewPane(
            agent = agent,
            heading = header(agent, agent.displayName, agent.vendor, titleIsPrimary = true),
            meta = meta,
            extra = activity,
            cta = BrandButton(agent, ImuxBundle.message("new.session.launcher.new", agent.displayName), onActivate),
        )
    }

    private fun sessionPreview(
        session: AgentSession,
        now: Instant,
        onActivate: () -> Unit,
    ): JComponent {
        val agent = session.agentType
        val meta =
            listOf(
                ImuxBundle.message("new.session.launcher.agent") to valueLabel(agent.displayName),
                ImuxBundle.message("new.session.launcher.last.active") to valueLabel(RelativeTime.format(session.lastActiveAt, now)),
            )
        return PreviewPane(
            agent = agent,
            heading =
                header(
                    agent,
                    StringUtil.trimMiddle(oneLine(session.title), PREVIEW_TITLE_MAX),
                    ImuxBundle.message("new.session.launcher.session.of", agent.displayName),
                    titleIsPrimary = false,
                ),
            meta = meta,
            extra = null,
            cta = BrandButton(agent, ImuxBundle.message("new.session.launcher.resume"), onActivate),
        )
    }

    /** 预览头部：图标方块骑在色带下缘，名字（或会话标题）完全落在色带下方，免得压在渐变上看不清。 */
    private fun header(
        agent: AgentType,
        title: String,
        subtitle: String,
        titleIsPrimary: Boolean,
    ): JComponent {
        val logo = object : JComponent() {
            private val icon = IconUtil.scale(AgentIcons.forAgent(agent), null, 2f)

            override fun getPreferredSize() = JBUI.size(56, 56)

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val arc = JBUI.scale(12).toFloat()
                    val shape = RoundRectangle2D.Float(0f, 0f, width - 1f, height - 1f, arc, arc)
                    g2.color = JBColor(0xFFFFFF, 0x1E1F22)
                    g2.fill(shape)
                    g2.color = JBColor.border()
                    g2.draw(shape)
                    icon.paintIcon(this, g2, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
                } finally {
                    g2.dispose()
                }
            }
        }
        val texts = JBPanel<JBPanel<*>>().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.emptyTop(64)
            // 会话标题可能很长：按预览栏宽度折行，而不是一行后面全被截掉
            val main =
                if (titleIsPrimary) {
                    JBLabel(title).apply { font = JBFont.h3().asBold() }
                } else {
                    JBTextArea(title).apply {
                        font = JBFont.h4().asBold()
                        foreground = UIUtil.getLabelForeground()
                        lineWrap = true
                        wrapStyleWord = true
                        isEditable = false
                        isFocusable = false
                        isOpaque = false
                        border = null
                        alignmentX = 0f
                        // 文本框按「当前宽度」算折行后的高度：先给定预览栏里标题能占的宽度，首帧就是折好行的高度
                        setSize(JBUI.scale(TITLE_WIDTH), Short.MAX_VALUE.toInt())
                    }
                }
            val sub = JBLabel(subtitle).apply { foreground = NamedColorUtil.getInactiveTextColor() }
            // 会话预览：先说「谁的会话」，再给标题；智能体预览：先名字后厂商
            if (titleIsPrimary) {
                add(main); add(Box.createVerticalStrut(JBUI.scale(2))); add(sub)
            } else {
                add(sub); add(Box.createVerticalStrut(JBUI.scale(2))); add(main)
            }
        }
        return JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(14), 0)).apply {
            isOpaque = false
            alignmentX = 0f
            border = JBUI.Borders.emptyTop(30)
            add(JBPanel<JBPanel<*>>(BorderLayout()).apply { isOpaque = false; add(logo, BorderLayout.NORTH) }, BorderLayout.WEST)
            add(texts, BorderLayout.CENTER)
        }
    }

    private fun valueLabel(text: String) = JBLabel(text)

    private fun smallGray(text: String) =
        JBLabel(text).apply {
            font = JBFont.small()
            foreground = NamedColorUtil.getInactiveTextColor()
        }

    private fun monoChip(text: String): JComponent =
        JBLabel(text).apply {
            font = JBUI.Fonts.create("JetBrains Mono", JBFont.small().size)
            border = BorderFactory.createCompoundBorder(JBUI.Borders.customLine(JBColor.border(), 1), JBUI.Borders.empty(1, 6))
        }

    /** 右栏：顶部斜切品牌色带 + 头部 + 键值对 + 可选的活动条 + 底部主按钮。 */
    private class PreviewPane(
        private val agent: AgentType,
        heading: JComponent,
        meta: List<Pair<String, JComponent>>,
        extra: JComponent?,
        cta: JComponent,
    ) : JBPanel<PreviewPane>(BorderLayout()) {
        init {
            isOpaque = false
            border = JBUI.Borders.empty(0, 26, 20, 26)
            val body = JBPanel<JBPanel<*>>().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(heading)
                add(
                    JBPanel<JBPanel<*>>(GridBagLayout()).apply {
                        isOpaque = false
                        alignmentX = 0f
                        border = JBUI.Borders.emptyTop(18)
                        meta.forEachIndexed { row, (key, value) ->
                            val c = GridBagConstraints().apply { gridy = row; anchor = GridBagConstraints.WEST; insets = JBUI.insets(4, 0, 4, 18) }
                            add(JBLabel(key).apply { foreground = NamedColorUtil.getInactiveTextColor() }, c.apply { gridx = 0 })
                            add(value, GridBagConstraints().apply { gridy = row; gridx = 1; weightx = 1.0; anchor = GridBagConstraints.WEST; insets = JBUI.insets(4, 0) })
                        }
                        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
                    },
                )
                if (extra != null) add(extra.apply { maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) })
            }
            add(body, BorderLayout.NORTH)
            add(JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(cta) }, BorderLayout.SOUTH)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val band = JBUI.scale(BAND_HEIGHT)
                val (from, to) = AgentBrand.gradient(agent)
                g2.paint = GradientPaint(0f, 0f, from, width.toFloat(), band.toFloat(), to)
                // 左边落到底、右边只到 55%：一条从左下到右上的斜边
                g2.fill(Polygon(intArrayOf(0, width, width, 0), intArrayOf(0, 0, (band * 0.55).toInt(), band), 4))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    /** 14 天活动条：每天一格，高度按当天的数量，没有就画一道细灰线。 */
    private class ActivityBars(
        private val counts: List<Int>,
        private val color: Color,
    ) : JComponent() {
        override fun getPreferredSize() = JBUI.size(360, 46)

        override fun paintComponent(g: Graphics) {
            if (counts.isEmpty()) return
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val gap = JBUI.scale(4)
                val barWidth = (width - gap * (counts.size - 1)).toFloat() / counts.size
                val max = counts.max().coerceAtLeast(1)
                val arc = JBUI.scale(3).toFloat()
                counts.forEachIndexed { i, n ->
                    val x = i * (barWidth + gap)
                    if (n == 0) {
                        g2.color = JBColor.border()
                        val h = JBUI.scale(3).toFloat()
                        g2.fill(RoundRectangle2D.Float(x, height - h, barWidth, h, arc, arc))
                    } else {
                        val ratio = n.toFloat() / max
                        val h = JBUI.scale(8) + (height - JBUI.scale(8)) * ratio
                        g2.color = ColorUtil.withAlpha(color, 0.45 + 0.55 * ratio)
                        g2.fill(RoundRectangle2D.Float(x, height - h, barWidth, h, arc, arc))
                    }
                }
            } finally {
                g2.dispose()
            }
        }
    }

    /** 主按钮：品牌色底 + 回车键帽 + 文字；点了等同按回车。 */
    private class BrandButton(
        private val agent: AgentType,
        text: String,
        onClick: () -> Unit,
    ) : JBPanel<BrandButton>(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)) {
        private var hovered = false

        init {
            isOpaque = false
            border = JBUI.Borders.empty(6, 12)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            val fg = AgentBrand.buttonForeground(agent)
            add(keyBadge("↵", fg))
            add(JBLabel(text).apply { foreground = fg })
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (e.button == MouseEvent.BUTTON1) onClick()
                    }

                    override fun mouseEntered(e: MouseEvent) {
                        hovered = true
                        repaint()
                    }

                    override fun mouseExited(e: MouseEvent) {
                        hovered = false
                        repaint()
                    }
                },
            )
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val base = AgentBrand.buttonBackground(agent)
                // 悬停时朝前景色方向提亮一档：深底按钮变亮、Pi 的浅底按钮变深，两种都看得出来
                g2.color = if (hovered) ColorUtil.mix(base, AgentBrand.buttonForeground(agent), 0.14) else base
                val arc = JBUI.scale(8).toFloat()
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    /** 左栏一行：图标 + 文字 + 右侧灰字 + 数字键；选中时铺该智能体品牌色的淡底并描一圈品牌色。 */
    private class ListRow(
        private val agent: AgentType,
        title: String,
        secondary: String,
        digit: Int?,
        tall: Boolean,
        onHover: () -> Unit,
        onClick: () -> Unit,
    ) : JBPanel<ListRow>(BorderLayout(JBUI.scale(10), 0)) {
        private var selected = false
        private val secondaryLabel = smallLabel(secondary)
        private val badge = digit?.let { keyBadge(it.toString(), NamedColorUtil.getInactiveTextColor()) }

        init {
            isOpaque = false
            alignmentX = 0f
            val h = if (tall) 46 else 38
            border = JBUI.Borders.empty(0, 10)
            preferredSize = JBUI.size(LIST_WIDTH - 16, h)
            maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(h))
            minimumSize = JBUI.size(0, h)
            val icon = AgentIcons.forAgent(agent).let { if (tall) IconUtil.scale(it, null, 1.5f) else it }
            add(JBLabel(title, icon, SwingConstants.LEFT).apply { iconTextGap = JBUI.scale(10) }, BorderLayout.CENTER)
            add(
                JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
                    isOpaque = false
                    add(secondaryLabel)
                    if (badge != null) {
                        add(Box.createHorizontalStrut(JBUI.scale(10)))
                        add(badge)
                    }
                }.let { right ->
                    // FlowLayout 不会垂直居中，外面再包一层 GridBag 让灰字和键帽落在行中线上
                    JBPanel<JBPanel<*>>(GridBagLayout()).apply { isOpaque = false; add(right) }
                },
                BorderLayout.EAST,
            )
            addMouseListener(
                object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) = onHover()

                    override fun mouseClicked(e: MouseEvent) {
                        if (e.button == MouseEvent.BUTTON1) onClick()
                    }
                },
            )
        }

        fun setSelected(value: Boolean) {
            if (selected == value) return
            selected = value
            secondaryLabel.foreground = if (value) UIUtil.getLabelForeground() else NamedColorUtil.getInactiveTextColor()
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            if (selected) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    val accent = AgentBrand.accent(agent)
                    val arc = JBUI.scale(8).toFloat()
                    val shape = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc)
                    g2.color = ColorUtil.mix(UIUtil.getPanelBackground(), accent, 0.22)
                    g2.fill(shape)
                    g2.color = ColorUtil.withAlpha(accent, 0.6)
                    g2.stroke = BasicStroke(JBUI.scale(1).toFloat())
                    g2.draw(shape)
                } finally {
                    g2.dispose()
                }
            }
            super.paintComponent(g)
        }

        private fun smallLabel(text: String) =
            JBLabel(text).apply {
                font = JBFont.small()
                foreground = NamedColorUtil.getInactiveTextColor()
            }
    }

    /** 数字键 / 回车的小键帽。 */
    private fun keyBadge(
        text: String,
        color: Color,
    ): JComponent =
        JBLabel(text, SwingConstants.CENTER).apply {
            font = JBFont.small()
            foreground = color
            border =
                BorderFactory.createCompoundBorder(
                    JBUI.Borders.customLine(ColorUtil.withAlpha(color, 0.6), 1),
                    JBUI.Borders.empty(0, 5),
                )
        }
}
