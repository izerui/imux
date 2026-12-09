package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.BrandButton
import com.github.izerui.imux.icons.keyBadge
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.TOKEN_USAGE_DAYS
import com.github.izerui.imux.session.TokenCounts
import com.github.izerui.imux.session.TokenUsageService
import com.github.izerui.imux.session.TokenUsageSnapshot
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.ide.ui.UISettings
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
import java.time.LocalDate
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.KeyStroke
import javax.swing.SwingConstants

/**
 * 一个智能体在本工程里的概况：几个会话、最近一次活动。
 * 每天的 token 用量不在这里：它要在后台读会话文件，算完才有，见 [TokenUsageSnapshot]。
 */
internal data class AgentCard(
    val agentType: AgentType,
    val sessionCount: Int,
    val lastActiveAt: Instant?,
    val lastUsed: Boolean,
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
): LauncherContent {
    val enabled = sessions.filter { it.agentType in agents }
    val cards =
        agents.map { agent ->
            val own = enabled.filter { it.agentType == agent }
            AgentCard(
                agentType = agent,
                sessionCount = own.size,
                lastActiveAt = own.maxOfOrNull { it.lastActiveAt },
                lastUsed = agent == lastUsed,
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

        val usage = TokenUsageService.getInstance()
        val view =
            buildView(content, Instant.now(), usage.cached, onActivate = ::activate, onManage = {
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
        // 先显示上次的统计，后台重算完再换上；弹窗先关了就不换
        usage.refresh(content.cards.map { it.agentType }, { !popup.isDisposed }, view::showTokens)
    }

    /** 弹窗里的内容面板与它的选中状态。 */
    internal class LauncherView(
        val root: JComponent,
        val nav: LauncherNavigation,
        val itemCount: Int,
        private val onRefresh: () -> Unit,
        private val onTokens: (TokenUsageSnapshot) -> Unit,
    ) {
        fun refresh() = onRefresh()

        /** 换上新的 token 统计，正在显示的智能体预览跟着重画。 */
        fun showTokens(snapshot: TokenUsageSnapshot) = onTokens(snapshot)
    }

    /** 只搭内容面板，不弹窗：弹窗外壳、键盘绑定在 [show] 里。拆开也便于离屏渲染出预览图。 */
    internal fun buildView(
        content: LauncherContent,
        now: Instant,
        initialTokens: TokenUsageSnapshot?,
        onActivate: (Int) -> Unit,
        onManage: () -> Unit,
    ): LauncherView {
        var tokens = initialTokens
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
                        agentPreview(content.cards[index], now, tokens) { onActivate(index) }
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
        return LauncherView(root, nav, itemCount, refresh) { snapshot ->
            tokens = snapshot
            shown = -1
            refresh()
        }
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
        tokens: TokenUsageSnapshot?,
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
                    add(smallGray(ImuxBundle.message("new.session.launcher.activity", TOKEN_USAGE_DAYS)), BorderLayout.WEST)
                    add(smallGray(tokenStatus(agent, tokens)), BorderLayout.EAST)
                },
                BorderLayout.NORTH,
            )
            add(TokenBars(daysOf(agent, tokens), AgentBrand.accent(agent)), BorderLayout.CENTER)
            toolTipText = ImuxBundle.message("new.session.launcher.activity.tooltip")
        }
        return PreviewPane(
            agent = agent,
            heading = header(agent, agent.displayName, agent.vendor, titleIsPrimary = true),
            meta = meta,
            extra = activity,
            cta = BrandButton(agent, ImuxBundle.message("new.session.launcher.new", agent.displayName), onClick = onActivate),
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
            cta = BrandButton(agent, ImuxBundle.message("new.session.launcher.resume"), onClick = onActivate),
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

    /** 活动条右上角：统计中 / 读取失败 / 14 天合计。 */
    private fun tokenStatus(
        agent: AgentType,
        tokens: TokenUsageSnapshot?,
    ): String =
        when {
            tokens == null -> ImuxBundle.message("new.session.launcher.activity.loading")
            agent in tokens.failed -> ImuxBundle.message("new.session.launcher.activity.failed")
            else ->
                ImuxBundle.message(
                    "new.session.launcher.activity.total",
                    TokenFormat.long(tokens.perAgent[agent].orEmpty().sumOf { it.counted }),
                )
        }

    /** 每天一格的数据；还没算完或读取失败时为 null，格子画成全空。 */
    private fun daysOf(
        agent: AgentType,
        tokens: TokenUsageSnapshot?,
    ): List<Pair<LocalDate, TokenCounts>>? {
        if (tokens == null || agent in tokens.failed) return null
        val counts = tokens.perAgent[agent] ?: return null
        return tokens.days.zip(counts)
    }

    /**
     * 14 天 token 条：每天一格，高度按当天「输入 + 输出 + 写入缓存」，没有就画一道细灰线。
     * 有量的格子顶上写出简写的数（45M、882K）；鼠标停在某一格上，提示列出那天四类各多少。
     * [days] 为 null（统计中 / 失败）时 14 格都画细灰线。
     */
    private class TokenBars(
        private val days: List<Pair<LocalDate, TokenCounts>>?,
        private val color: Color,
    ) : JComponent() {
        init {
            // 注册后才会回调 getToolTipText(MouseEvent)
            toolTipText = ""
        }

        private val slots get() = days?.size ?: TOKEN_USAGE_DAYS

        private val labelFont get() = JBFont.small()

        private val labelHeight get() = getFontMetrics(labelFont).height

        private val gap get() = JBUI.scale(4)

        private val barWidth get() = (width - gap * (slots - 1)).toFloat() / slots

        override fun getPreferredSize() = Dimension(JBUI.scale(360), JBUI.scale(46) + labelHeight)

        override fun getToolTipText(event: MouseEvent): String? {
            val days = days ?: return null
            val i = (event.x / (barWidth + gap)).toInt().coerceIn(0, days.size - 1)
            val (day, counts) = days[i]
            return TokenFormat.tooltip(day, counts)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                UISettings.setupAntialiasing(g2)
                g2.font = labelFont
                val fm = g2.fontMetrics
                val barArea = height - labelHeight
                val values = days?.map { it.second.counted } ?: List(slots) { 0L }
                val max = values.max().coerceAtLeast(1)
                val arc = JBUI.scale(3).toFloat()
                values.forEachIndexed { i, n ->
                    val x = i * (barWidth + gap)
                    if (n == 0L) {
                        g2.color = JBColor.border()
                        val h = JBUI.scale(3).toFloat()
                        g2.fill(RoundRectangle2D.Float(x, height - h, barWidth, h, arc, arc))
                    } else {
                        val ratio = n.toFloat() / max
                        val h = JBUI.scale(6) + (barArea - JBUI.scale(6)) * ratio
                        g2.color = ColorUtil.withAlpha(color, 0.4 + 0.6 * ratio)
                        g2.fill(RoundRectangle2D.Float(x, height - h, barWidth, h, arc, arc))
                        val text = TokenFormat.short(n)
                        g2.color = NamedColorUtil.getInactiveTextColor()
                        g2.drawString(
                            text,
                            x + (barWidth - fm.stringWidth(text)) / 2,
                            height - h - JBUI.scale(2) - fm.descent,
                        )
                    }
                }
            } finally {
                g2.dispose()
            }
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
            add(JBLabel("", icon, SwingConstants.LEFT).apply {
                // 标题可能来自代码片段，先禁用 HTML，避免赋值时把用户文字解析成富文本。
                putClientProperty("html.disable", true)
                text = title
                iconTextGap = JBUI.scale(10)
            }, BorderLayout.CENTER)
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
}
