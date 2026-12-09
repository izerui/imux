package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.ImuxBundle
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.ListSpeedSearch
import com.intellij.ui.components.JBList
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.DefaultListSelectionModel
import javax.swing.JList
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import com.github.izerui.imux.bridge.channel.ConnectionStatus
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.terminal.StatusColors
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.LayoutManager
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.ScrollPaneConstants
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.text.DefaultCaret

private const val BIND_SELECTED = "imux.phone.bindSelected"
private val DISABLED_ROW_MOUSE_EVENTS = setOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)
private const val FOCUS_LIST = "list"
private const val FOCUS_RECONNECT = "reconnect"
private const val FOCUS_DISCONNECT = "disconnect"
private const val FOCUS_LINK = "link:"

/** 列表里状态词最多占的宽度（未缩放），超出省略号截断。 */
private const val STATUS_MAX_WIDTH = 150

/** 机器人列表区的最大高度（未缩放），超出出滚动条，约 8 个机器人。 */
private const val LIST_MAX_HEIGHT = 340

/** 卡片说明文字的换行宽度（未缩放）：弹窗 400 减去两侧留白、图标块与间距。 */
private const val HINT_WIDTH = 290

/** 连接卡上的状态色：在线绿、连接中蓝、异常黄。 */
internal enum class PhoneTone { ONLINE, CONNECTING, PROBLEM }

/** 顶部连接卡：这个会话连着的机器人。 */
internal data class PhoneCard(
    val name: String,
    val channel: String,
    val status: String,
    val tone: PhoneTone,
)

/**
 * 手机弹窗要显示的全部内容。[card] 为 null 表示没连接；[robots] 是下方列表里的机器人，已连接时不含卡片上那一个；
 * [canReconnect] 为 false 时不给「重新连接」（收发受阻重连解决不了）；[canAdd] 只在未连接时为 true，与原菜单一致。
 */
internal data class PhoneMenuContent(
    val card: PhoneCard?,
    val robots: List<PhoneMenuEntry.Robot>,
    val noRobots: Boolean,
    val canReconnect: Boolean,
    val canAdd: Boolean,
)

internal fun phoneMenuContent(
    model: PhoneBindingModel?,
    entries: List<PhoneMenuEntry>,
    onlineText: String,
    connectingText: String,
): PhoneMenuContent {
    val robots = entries.filterIsInstance<PhoneMenuEntry.Robot>()
    val card = model?.let {
        val problem = it.problem
        when {
            it.connecting -> PhoneCard(it.robotName, it.channel, connectingText, PhoneTone.CONNECTING)
            problem != null -> PhoneCard(it.robotName, it.channel, problem, PhoneTone.PROBLEM)
            else -> PhoneCard(it.robotName, it.channel, onlineText, PhoneTone.ONLINE)
        }
    }
    return PhoneMenuContent(
        card = card,
        // 卡片上那个机器人不在列表里重复：既按「本会话」标记排除，也按编号排除（防它同时被标成未配对）。
        robots = if (model == null) robots else robots.filterNot { it.current || it.robotId == model.robotId },
        noRobots = PhoneMenuEntry.NoRobots in entries,
        canReconnect = model != null && model.problemKind != ConnectionStatus.SendFailing::class.simpleName,
        canAdd = model == null,
    )
}

/**
 * 打字筛选按什么匹配：可选机器人的名字和平台。未配对的返回 null 不参与匹配：
 * 否则命中它后，选中项会被选择模型改到方向上最近的可选行，和用户输入毫不相干，回车就连上了它。
 */
internal fun robotSearchText(entry: PhoneMenuEntry.Robot): String? =
    if (entry.enabled) listOfNotNull(entry.label, entry.channel).joinToString(" ") else null

/** 弹窗里每个可点的东西做什么；点完弹窗先关，再执行（换绑可能要弹确认框）。 */
internal interface PhoneMenuHandler {
    fun bind(robotId: RobotId)
    fun reconnect()
    fun disconnect()
    fun help()
    fun manage()
    fun add()
}

/**
 * 手机按钮点开的弹窗（用户在三个设计方向里选的「连接卡＋换绑列表」）：
 *
 * - 顶部连接卡：左侧会话所属智能体的斜切品牌色带上骑着手机图标；机器人名、平台小标签、状态（绿 / 蓝 / 黄），
 *   一句「手机消息会直接提交到这个终端」，以及「重新连接」「断开手机连接」；异常时「重新连接」用平台默认按钮样式突出。
 *   未连接时卡片写「还没连接手机」。
 * - 下方机器人列表：圆点、名字、平台、状态词，连着别的会话的第二行写会话标题；未配对的置灰不可点，选中底色用平台列表自己的。
 * - 底部文字入口：手机上能发什么…、管理通讯机器人…，未连接时还有添加机器人…。
 *
 * 机器人列表用平台的 [JBList]：键盘上下、选中项滚进视野、读屏、打字筛选都由平台提供；
 * 鼠标悬停与键盘选中是同一个选中项，回车连接的就是高亮、读屏念到的那一个。未配对的显示但选不中。
 * 色带与选中底色自绘，其余用 JButton、ActionLink、JBLabel 与主题色。
 */
internal class PhoneMenuPanel(
    private val content: PhoneMenuContent,
    private val agentType: AgentType,
    private val handler: PhoneMenuHandler,
) : JPanel(BorderLayout()) {
    internal val robotList: JBList<PhoneMenuEntry.Robot>
    internal val reconnectButton: JButton?
    internal val disconnectButton: JButton?
    internal val links: List<ActionLink>
    internal val listScroll: JBScrollPane
    private val footer: JComponent

    init {
        isFocusable = true
        border = JBUI.Borders.empty()
        val card = CardPanel()
        reconnectButton = card.reconnect
        disconnectButton = card.disconnect
        add(card, BorderLayout.NORTH)

        robotList = robotList()
        // 机器人多时列表出滚动条，不把弹窗拉得比屏幕还高。
        listScroll = object : JBScrollPane(robotList) {
            override fun getPreferredSize(): Dimension =
                super.getPreferredSize().let { Dimension(it.width, minOf(it.height, JBUI.scale(LIST_MAX_HEIGHT))) }
        }.apply {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            isVisible = content.robots.isNotEmpty()
        }
        val addLink = if (content.canAdd) link("bridge.action.add") { handler.add() } else null
        val section = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(6, 6))
            add(secondary(msg(if (content.card != null) "bridge.banner.rebind" else "bridge.menu.choose")).apply {
                border = JBUI.Borders.empty(4, 10, 6, 10)
            }, BorderLayout.NORTH)
            add(listScroll, BorderLayout.CENTER)
            add(JPanel(VerticalLayout(0)).apply {
                isOpaque = false
                if (content.noRobots) add(secondary(msg("bridge.action.none")).apply { border = JBUI.Borders.empty(4, 10, 8, 10) })
                // 「添加机器人…」放在机器人列表最下面，紧挨着机器人。
                addLink?.let { add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(6, 10, 4, 10); add(it) }) }
            }, BorderLayout.SOUTH)
            // 已连接且没有别的机器人可换时，只剩一个空标题，整块不显示。
            isVisible = content.robots.isNotEmpty() || content.noRobots || content.canAdd
        }
        add(section, BorderLayout.CENTER)

        links = listOfNotNull(
            link("bridge.help.menu") { handler.help() },
            link("bridge.banner.manage") { handler.manage() },
            addLink,
        )
        footer = JPanel(HorizontalLayout(JBUI.scale(16))).apply {
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(9, 16))
            links.take(2).forEach(::add)
        }
        add(footer, BorderLayout.SOUTH)
    }

    /**
     * 宽度只看「至少 400」和底部链接（英文较长）。机器人名、状态、失败原因再长也不撑宽弹窗：
     * 列表里的状态词省略号截断、悬停看全文，卡片上的失败原因按宽度换行。
     */
    override fun getPreferredSize(): Dimension =
        Dimension(maxOf(JBUI.scale(400), footer.preferredSize.width), super.getPreferredSize().height)

    /** 弹窗打开时拿焦点的组件：有可选的机器人就是列表（上下键、回车、打字筛选立即可用），否则是卡片上的按钮。 */
    internal val preferredFocus: JComponent
        get() = if (content.robots.any { it.enabled }) robotList else disconnectButton ?: links.first()

    /** 当前选中的机器人；刷新换面板时据此把选中项接过去。 */
    internal val selectedRobot: RobotId? get() = robotList.selectedValue?.robotId

    /** 刷新后恢复选中：那个机器人还在且可选就选回它。 */
    internal fun restoreSelection(robot: RobotId?) {
        val index = content.robots.indexOfFirst { it.robotId == robot && it.enabled }
        if (index >= 0) robotList.selectedIndex = index
    }

    /** 焦点在弹窗里的哪一个：刷新换面板后据此把焦点交给新面板里对应的那个，而不是一律交给列表。 */
    internal fun focusKeyOf(focused: Component?): String? = when {
        focused == null -> null
        SwingUtilities.isDescendingFrom(focused, robotList) -> FOCUS_LIST
        focused === reconnectButton -> FOCUS_RECONNECT
        focused === disconnectButton -> FOCUS_DISCONNECT
        else -> links.indexOfFirst { it === focused }.takeIf { it >= 0 }?.let { FOCUS_LINK + it }
    }

    /** [focusKeyOf] 的反向：新面板里对应的组件；没有对应的（比如按钮消失了）就给 [preferredFocus]。 */
    internal fun componentFor(key: String?): JComponent = when {
        key == FOCUS_LIST && content.robots.any { it.enabled } -> robotList
        key == FOCUS_RECONNECT -> reconnectButton
        key == FOCUS_DISCONNECT -> disconnectButton
        key?.startsWith(FOCUS_LINK) == true -> links.getOrNull(key.removePrefix(FOCUS_LINK).toIntOrNull() ?: -1)
        else -> null
    } ?: preferredFocus

    private fun activate(index: Int) {
        content.robots.getOrNull(index)?.takeIf { it.enabled }?.let { handler.bind(it.robotId) }
    }

    private fun robotList(): JBList<PhoneMenuEntry.Robot> {
        val robots = content.robots
        val list = object : JBList<PhoneMenuEntry.Robot>(robots) {
            // 行宽跟着视口走：名字太长时由渲染器省略，而不是把列表撑宽后被裁掉。
            override fun getScrollableTracksViewportWidth() = true

            // 按在未配对的行上：整次点击作废，不交给列表的默认处理。否则列表会去选它，被下面的选择模型
            // 改成相邻的可选行，高亮莫名跳到旁边。
            override fun processMouseEvent(e: MouseEvent) {
                val index = locationToIndex(e.point)
                val onDisabled = index >= 0 && getCellBounds(index, index)?.contains(e.point) == true && !robots[index].enabled
                if (onDisabled && e.id in DISABLED_ROW_MOUSE_EVENTS) {
                    e.consume()
                    return
                }
                super.processMouseEvent(e)
            }

            // 拖动同理：按住鼠标拖到未配对的行上时作废，免得列表去选它、高亮被推到第三行。
            override fun processMouseMotionEvent(e: MouseEvent) {
                val index = locationToIndex(e.point)
                val onDisabled = index >= 0 && getCellBounds(index, index)?.contains(e.point) == true && !robots[index].enabled
                if (onDisabled && e.id == MouseEvent.MOUSE_DRAGGED) {
                    e.consume()
                    return
                }
                super.processMouseMotionEvent(e)
            }
        }
        list.isOpaque = false
        // 关掉平台的展开悬浮层：被截断的两行内容浮出一层会盖住相邻的行，全文已经有悬停提示。
        list.setExpandableItemsEnabled(false)
        list.cellRenderer = RobotRenderer()
        list.border = JBUI.Borders.empty()
        // 未配对的机器人显示但选不中：键盘、鼠标、打字筛选落到它上面时，顺着方向找最近的可选项。
        list.selectionModel = object : DefaultListSelectionModel() {
            init {
                selectionMode = SINGLE_SELECTION
            }

            override fun setSelectionInterval(index0: Int, index1: Int) {
                nearestEnabled(index1, leadSelectionIndex)?.let { super.setSelectionInterval(it, it) }
            }

            override fun addSelectionInterval(index0: Int, index1: Int) = setSelectionInterval(index0, index1)

            /** 先顺着移动方向找最近的可选行；那个方向到头了（首尾是未配对的行，按 Home / End 时）再往回找。 */
            private fun nearestEnabled(index: Int, from: Int): Int? {
                if (robots.getOrNull(index)?.enabled == true) return index
                val step = if (from < 0 || index >= from) 1 else -1
                fun scan(dir: Int): Int? {
                    var i = index.coerceIn(0, robots.lastIndex)
                    while (i in robots.indices) {
                        if (robots[i].enabled) return i
                        i += dir
                    }
                    return null
                }
                return if (robots.isEmpty()) null else scan(step) ?: scan(-step)
            }
        }
        list.addListSelectionListener { if (list.selectedIndex >= 0) list.ensureIndexIsVisible(list.selectedIndex) }
        // 鼠标：悬停即选中（与菜单一样），单击连接；点在未配对的行上没有反应。
        val mouse = object : MouseAdapter() {
            private fun indexAt(e: MouseEvent): Int {
                val index = list.locationToIndex(e.point)
                return if (index >= 0 && list.getCellBounds(index, index)?.contains(e.point) == true) index else -1
            }

            override fun mouseMoved(e: MouseEvent) {
                val index = indexAt(e)
                if (index >= 0 && robots[index].enabled) list.selectedIndex = index
            }

            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) activate(indexAt(e))
            }
        }
        list.addMouseListener(mouse)
        list.addMouseMotionListener(mouse)
        // 回车：连接选中的机器人。绑在列表自己身上，焦点在按钮上时回车照常按按钮。
        list.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), BIND_SELECTED)
        list.actionMap.put(BIND_SELECTED, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = activate(list.selectedIndex)
        })
        // 打字筛选：按名字和平台。打字筛选需要 IDE 在运行（单元测试里没有），没有时跳过，其余功能不受影响。
        if (ApplicationManager.getApplication() != null) {
            ListSpeedSearch.installOn(list, ::robotSearchText)
        }
        return list
    }

    private inner class CardPanel : JPanel(BorderLayout(JBUI.scale(14), 0)) {
        val reconnect: JButton?
        val disconnect: JButton?

        init {
            border = JBUI.Borders.empty(16, 16, 14, 16)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                // 名字从色带右边开始：图标块宽 40，后面留到色带右缘。
                border = JBUI.Borders.emptyRight(22)
                add(PhoneTile(), BorderLayout.NORTH)
            }, BorderLayout.WEST)
            val card = content.card
            val body = JPanel(VerticalLayout(JBUI.scale(5))).apply { isOpaque = false }
            if (card == null) {
                body.add(JBLabel(msg("bridge.menu.unbound")).apply { font = JBFont.label().biggerOn(2f).asBold() })
                body.add(hint())
                reconnect = null
                disconnect = null
            } else {
                body.add(JPanel(NameTagLayout(JBUI.scale(8))).apply {
                    isOpaque = false
                    add(JBLabel(card.name).apply { font = JBFont.label().biggerOn(2f).asBold(); toolTipText = card.name })
                    add(ChannelTag(card.channel))
                })
                val color = when (card.tone) {
                    PhoneTone.ONLINE -> StatusColors.ONLINE
                    PhoneTone.CONNECTING -> JBUI.CurrentTheme.Link.Foreground.ENABLED
                    PhoneTone.PROBLEM -> StatusColors.PROBLEM
                }
                // 状态一行：圆点 + 文字。失败原因可能很长，按宽度换行，不撑宽弹窗。
                body.add(JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                    isOpaque = false
                    add(JPanel(BorderLayout()).apply {
                        isOpaque = false
                        add(JBLabel(DotIcon(color)), BorderLayout.NORTH)
                    }, BorderLayout.WEST)
                    add(WrappedHint(card.status, HINT_WIDTH - 15).apply {
                        foreground = if (card.tone == PhoneTone.ONLINE) UIUtil.getLabelForeground() else color
                    })
                })
                body.add(hint())
                reconnect = if (content.canReconnect) JButton(msg("bridge.settings.reconnect")).apply {
                    // 连接异常时这是最该点的那个，用平台的默认按钮样式突出。
                    if (card.tone == PhoneTone.PROBLEM) putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
                    addActionListener { handler.reconnect() }
                } else null
                disconnect = JButton(msg("bridge.action.disconnect")).apply { addActionListener { handler.disconnect() } }
                body.add(JPanel(HorizontalLayout(JBUI.scale(8))).apply {
                    isOpaque = false
                    border = JBUI.Borders.emptyTop(6)
                    reconnect?.let(::add)
                    add(disconnect)
                })
            }
            add(body)
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val band = JBUI.scale(78)
                val (from, to) = AgentBrand.gradient(agentType)
                g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
                g2.fill(Polygon(intArrayOf(0, band, (band * 0.7).toInt(), 0), intArrayOf(0, 0, height, height), 4))
            } finally {
                g2.dispose()
            }
        }

        /** 说明文字按固定宽度换行，见 [WrappedHint]。 */
        private fun hint() = WrappedHint(msg("bridge.banner.hint"))
    }

    /**
     * 列表一行的画法：圆点、名字 + 平台标签（标签始终完整，名字放不下时省略）、靠右的状态词（最多
     * [STATUS_MAX_WIDTH]，超出省略）、连着别的会话时第二行写会话标题；未配对的置灰。
     * 悬停提示与读屏名字都给完整的名字、平台、状态、会话。
     */
    private inner class RobotRenderer : ListCellRenderer<PhoneMenuEntry.Robot> {
        private val dotLabel = JBLabel()
        private val nameLabel = JBLabel()
        private val tagLabel = ChannelTag("")
        private val statusLabel = object : JBLabel() {
            override fun getPreferredSize(): Dimension =
                super.getPreferredSize().let { Dimension(minOf(it.width, JBUI.scale(STATUS_MAX_WIDTH)), it.height) }
        }.apply {
            font = JBFont.small()
            horizontalAlignment = JBLabel.RIGHT
        }
        private val sessionLabel = JBLabel().apply { font = JBFont.small() }
        private val root = JPanel(BorderLayout(JBUI.scale(10), 0))

        init {
            root.isOpaque = false
            root.border = JBUI.Borders.empty(6, 10)
            root.add(JPanel(BorderLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.emptyTop(4)
                add(dotLabel, BorderLayout.NORTH)
            }, BorderLayout.WEST)
            root.add(JPanel(VerticalLayout(JBUI.scale(3))).apply {
                isOpaque = false
                add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    isOpaque = false
                    add(JPanel(NameTagLayout(JBUI.scale(7))).apply {
                        isOpaque = false
                        add(nameLabel)
                        add(tagLabel)
                    }, BorderLayout.CENTER)
                    add(statusLabel, BorderLayout.EAST)
                })
                add(sessionLabel)
            })
        }

        override fun getListCellRendererComponent(
            list: JList<out PhoneMenuEntry.Robot>,
            value: PhoneMenuEntry.Robot,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean,
        ): Component {
            val muted = UIUtil.getContextHelpForeground()
            dotLabel.icon = DotIcon(dotColor(value.state), filled = value.state.filled())
            nameLabel.text = value.label
            nameLabel.foreground = if (value.enabled) UIUtil.getLabelForeground() else UIUtil.getLabelDisabledForeground()
            tagLabel.text = value.channel.orEmpty()
            tagLabel.isVisible = value.channel != null
            tagLabel.isEnabled = value.enabled
            statusLabel.text = value.status
            statusLabel.foreground = if (value.enabled) muted else UIUtil.getLabelDisabledForeground()
            sessionLabel.text = value.session.orEmpty()
            sessionLabel.icon = value.agent?.let { IconUtil.scale(AgentIcons.forAgent(it), null, 0.75f) }
            sessionLabel.foreground = muted
            sessionLabel.isVisible = value.session != null
            // 选中底色交给平台列表画（与 IDE 其他列表一致）；未配对的永远选不中，见 robotList() 的选择模型。
            val full = listOfNotNull(value.label, value.channel, value.status, value.session).joinToString(", ")
            root.toolTipText = full
            // 读屏软件从渲染组件的可用状态判断这一项能不能选：未配对的报为不可用，而不只是文字变灰。
            root.isEnabled = value.enabled
            root.getAccessibleContext().accessibleName = full
            // 同一个渲染组件轮流画每一行：文字变了但某些子面板没被标记为需要重排时，会沿用上一行的排版
            //（例如平台标签停在上一行长名字截断后的位置）。每次都整棵标记为需要重排，画之前按这一行重新排。
            // 单元测试里复现不出（与主题、字体有关）；实现时在深色主题下按真实绘制流程出图对比过修复前后。
            invalidateTree(root)
            return root
        }
    }

    private fun invalidateTree(c: Component) {
        c.invalidate()
        (c as? Container)?.components?.forEach(::invalidateTree)
    }

    private fun dotColor(state: RobotMenuState): Color =
        when (state) {
            RobotMenuState.CONNECTED -> StatusColors.ONLINE
            RobotMenuState.PROBLEM -> StatusColors.PROBLEM
            RobotMenuState.OFFLINE, RobotMenuState.IDLE, RobotMenuState.UNPAIRED -> StatusColors.OFFLINE
        }

    private fun RobotMenuState.filled() = this == RobotMenuState.CONNECTED || this == RobotMenuState.PROBLEM || this == RobotMenuState.OFFLINE

    /** 只挂普通监听：要执行的操作由 [PhoneMenuHandler] 的实现排到 IDE 事件队列里，不依赖链接组件自己的包装。 */
    private fun link(key: String, run: () -> Unit) = ActionLink(msg(key)).apply { addActionListener { run() } }

    private fun secondary(value: String) = JBLabel(value).apply { foreground = UIUtil.getContextHelpForeground() }
    private fun msg(key: String) = ImuxBundle.message(key)

    /** 骑在色带上的手机图标块。 */
    private class PhoneTile : JComponent() {
        private val icon = IconUtil.scale(AgentIcons.phone, null, 22f / 16f)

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
            icon.paintIcon(this, g, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        }
    }

    /**
     * 固定宽度换行的只读说明。自动换行的文字框在第一次布局前会按一整行报首选宽度，把弹窗撑宽；
     * 这里把首选宽度钉在 [HINT_WIDTH]，并按这个宽度算出换行后的高度。不用定宽 HTML：CSS 像素在
     * 非 100% 缩放下是否还会被再缩放一次没有可靠依据。光标跟随在填文字前关掉，免得自动滚动。
     */
    internal class WrappedHint(text: String, private val wrapWidth: Int = HINT_WIDTH) : JBTextArea() {
        init {
            (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
            this.text = text
            isEditable = false
            isFocusable = false
            lineWrap = true
            wrapStyleWord = true
            isOpaque = false
            border = null
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }

        override fun getPreferredSize(): Dimension {
            val w = JBUI.scale(wrapWidth)
            // 文字框按当前宽度算换行后的高度，所以先把宽度设成目标宽度再问高度。
            if (width != w) setSize(w, Short.MAX_VALUE.toInt())
            return Dimension(w, super.getPreferredSize().height)
        }
    }

    /**
     * 名字 + 平台标签排成一行：标签始终按首选宽度完整显示、紧跟名字；放不下时只压缩名字，
     * JLabel 在宽度不足时自己画省略号。平台没有「一项可压缩、一项不压缩且紧挨着」的现成布局。
     */
    internal class NameTagLayout(private val gap: Int) : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) = Unit
        override fun removeLayoutComponent(comp: Component?) = Unit

        override fun preferredLayoutSize(parent: Container): Dimension = size(parent) { it.preferredSize }

        override fun minimumLayoutSize(parent: Container): Dimension {
            val tag = parent.components.filter { it.isVisible }.getOrNull(1)?.preferredSize?.width?.plus(gap) ?: 0
            val i = parent.insets
            return Dimension(tag + i.left + i.right, size(parent) { it.preferredSize }.height)
        }

        override fun layoutContainer(parent: Container) {
            val i = parent.insets
            val avail = parent.width - i.left - i.right
            val h = parent.height - i.top - i.bottom
            val visible = parent.components.filter { it.isVisible }
            val name = visible.getOrNull(0) ?: return
            val tag = visible.getOrNull(1)
            val tagW = tag?.preferredSize?.width ?: 0
            val nameW = minOf(name.preferredSize.width, avail - (if (tag != null) tagW + gap else 0)).coerceAtLeast(0)
            fun place(c: Component, x: Int, w: Int) {
                val ch = minOf(c.preferredSize.height, h)
                c.setBounds(x, i.top + (h - ch) / 2, w, ch)
            }
            place(name, i.left, nameW)
            tag?.let { place(it, i.left + nameW + gap, tagW) }
        }

        private fun size(parent: Container, of: (Component) -> Dimension): Dimension {
            val sizes = parent.components.filter { it.isVisible }.map(of)
            val i = parent.insets
            val w = sizes.sumOf { it.width } + gap * (sizes.size - 1).coerceAtLeast(0)
            return Dimension(w + i.left + i.right, (sizes.maxOfOrNull { it.height } ?: 0) + i.top + i.bottom)
        }
    }

    /** 平台小标签：细边框圆角，小字。 */
    private class ChannelTag(text: String) : JBLabel(text) {
        init {
            font = JBFont.small()
            border = JBUI.Borders.compound(JBUI.Borders.customLine(JBColor.border()), JBUI.Borders.empty(0, 5))
        }
    }

    /** 8px 状态圆点；[filled] 为 false 画空心圈（空闲、未配对）。 */
    private class DotIcon(private val color: Color, private val filled: Boolean = true) : Icon {
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = color
                val d = JBUI.scale(8)
                val top = y + (iconHeight - d) / 2
                if (filled) g2.fillOval(x, top, d, d) else g2.drawOval(x, top, d - 1, d - 1)
            } finally {
                g2.dispose()
            }
        }

        override fun getIconWidth() = JBUI.scale(8)
        override fun getIconHeight() = JBUI.scale(12)
    }
}

/**
 * 弹窗的外壳：开着期间机器人或连接状态一变，[refresh] 重新取内容，真的变了才换上新的 [PhoneMenuPanel]，
 * 卡片上的状态（连接中 → 在线、出了问题、被别处断开）因此不会停在打开那一刻。
 * 换面板时把选中的机器人和焦点所在的组件（列表、某个按钮、某个链接）都接到新面板里对应的那个上。
 */
internal class PhoneMenuHost(
    private val load: () -> PhoneMenuContent,
    private val build: (PhoneMenuContent) -> PhoneMenuPanel,
) : JPanel(BorderLayout()) {
    lateinit var content: PhoneMenuContent
        private set
    lateinit var panel: PhoneMenuPanel
        private set

    init {
        show(load())
    }

    /** 重新取一次内容；变了就换面板并返回 true，没变返回 false。 */
    fun refresh(): Boolean {
        val next = load()
        if (next == content) return false
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            ?.takeIf { SwingUtilities.isDescendingFrom(it, this) }
        refreshWith(next, focused)
        return true
    }

    /**
     * 换上 [next] 对应的新面板。焦点原来在哪个按钮 / 链接 / 列表上，就交给新面板里对应的那个；
     * 只看列表的话，焦点在「断开」上时一刷新就跑到机器人上，回车从断开变成了换绑。
     * 返回新面板里应拿焦点的组件（[focused] 为 null 时返回 null），测试据此核对。
     */
    internal fun refreshWith(next: PhoneMenuContent, focused: Component?): JComponent? {
        val focusKey = focused?.let(panel::focusKeyOf)
        val keep = panel.selectedRobot
        show(next)
        panel.restoreSelection(keep)
        return focused?.let { panel.componentFor(focusKey).also(JComponent::requestFocusInWindow) }
    }

    private fun show(next: PhoneMenuContent) {
        content = next
        panel = build(next)
        removeAll()
        add(panel)
        revalidate()
        repaint()
    }
}
