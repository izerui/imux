package com.github.izerui.imux.clarification

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.AgentSegment
import com.github.izerui.imux.icons.keyBadge
import com.github.izerui.imux.model.AgentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.ColorUtil
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.BottomGap
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.ui.dsl.builder.TopGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.ItemEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.AbstractButton
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.JViewport
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

/** 视图里用到的文案来源；默认按插件语言取，预览测试可指定语言。 */
internal fun interface ViewMessages {
    fun get(key: String, vararg params: Any): String
}

internal val pluginMessages = ViewMessages { key, params -> ImuxBundle.message(key, *params) }

/** 视图转给对话框的事；对话框底部按钮不在视图里。 */
internal interface ClarificationViewCallbacks {
    /** 这一批的草稿；对话框把它存在流程里，窗口关了再打开时接着用。 */
    fun draftsFor(batch: List<Question>): BatchDrafts

    /** 提问页换了标签（另一题或提交页），按钮栏要跟着换。 */
    fun askingPageChanged()

    /** 输入页换了和谁聊：主按钮的品牌色要跟着换。 */
    fun chatAgentChanged() = Unit

    fun showAgentOutput(raw: String)

    fun resultEdited(text: String)
}

/** 一题还没提交的回答。 */
internal class DraftAnswer {
    val picked = linkedSetOf<String>()
    var other = false
    var otherText = ""
    var text = ""

    /** 填写完整时的回答；什么都没选、或选了"其他"却没写字时为 null（提交时按不回答处理）。 */
    fun toAnswer(question: Question): Answer? {
        if (question.kind == QuestionKind.OPEN) return text.trim().takeIf(String::isNotEmpty)?.let(Answer::OwnWords)
        val own = otherText.trim().takeIf { other && it.isNotEmpty() }
        val ids = question.options.map { it.id }.filter { it in picked }
        return when {
            !question.multiSelect && own != null -> Answer.OwnWords(own)
            !question.multiSelect -> ids.singleOrNull()?.let { Answer.Picked(listOf(it)) }
            ids.isEmpty() -> own?.let(Answer::OwnWords)
            else -> Answer.Picked(ids, own)
        }
    }
}

/** 一批问题的草稿与当前标签（0..n-1 是各题，n 是提交页）。只在 EDT 上读写。 */
internal class BatchDrafts(val batch: List<Question>) {
    val answers: Map<String, DraftAnswer> = batch.associate { it.id to DraftAnswer() }
    var tab = 0

    fun draftOf(question: Question): DraftAnswer = answers.getValue(question.id)

    /** 已填写的回答，按题目 ID；没填写的不在其中。 */
    fun filled(): Map<String, Answer> =
        batch.mapNotNull { q -> draftOf(q).toAnswer(q)?.let { q.id to it } }.toMap()

    val page: AskingPage
        get() =
            when {
                batch.size == 1 -> AskingPage.SINGLE
                tab >= batch.size -> AskingPage.REVIEW
                tab == batch.lastIndex -> AskingPage.LAST_QUESTION
                else -> AskingPage.QUESTION
            }
}

/** 提问页当前停在哪：只有一题、某一题、最后一题、提交页。决定主按钮。 */
internal enum class AskingPage { SINGLE, QUESTION, LAST_QUESTION, REVIEW }

/**
 * 需求澄清窗口的内容区：只依据（状态、澄清记录）构建与更新组件，不依赖 Project 与服务，
 * 底部按钮由对话框按 [buttonBar] 显示。
 *
 * 布局（用户选定的「品牌头 + 左侧题目栏」）：[header] 是滚动区外的品牌色头部（和谁聊、目标、四站进度），由对话框摆在上方；
 * 滚动区里左边是左栏（你答过的、这一批几题、我的回答），右边是当前页。窗口太窄时左栏让出位置。
 *
 * 不反复渲染：头部只在标题、目标、智能体或所在站变化时更新；中间区域只在 [needsCenterRebuild] 为真时重建，
 * 调查进度、已用秒数、发送原因只改各自的标签；提问页里只有当前题目区域随换标签重建，
 * 回答存在 [BatchDrafts] 里，切回来原样恢复。三处重建各有计数，供测试断言。
 */
internal class ClarificationView(
    private val callbacks: ClarificationViewCallbacks,
    private val messages: ViewMessages = pluginMessages,
) {
    /** 品牌色头部；不在滚动区里，色带贴着窗口边缘。 */
    val header = ClarificationHeader(messages)
    private val side = SideColumn()
    // 内边距放在滚动内容上而不是滚动面板上：窗口边缘与内容之间始终留白，滚动条（New UI 下浮在内容上）落在留白里。
    // 左栏贴着窗口左缘、上下通到头部和按钮栏（原型如此），留白各自在左栏和当前页里
    private val body =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(BODY_PADDING_TOP, BODY_PADDING_LEFT, BODY_PADDING_BOTTOM, CONTENT_PADDING_H)
        }
    private val content =
        FillViewportPanel().apply {
            add(body, BorderLayout.CENTER)
        }

    /** 当前页放在滚动面板里：窗口缩小时内容滚动，底部按钮栏始终可见。左栏不在这里面，不跟着滚。 */
    val component: JBScrollPane =
        JBScrollPane(content).apply {
            border = JBUI.Borders.empty()
            viewportBorder = null
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        }

    /** 头部下方的整块：左栏（自己滚动）+ 当前页（[component]）。对话框把它放在头部下面。 */
    val root: JPanel = SplitRoot(side, component)

    // ---- 重建计数（测试用） ----
    internal var headerRebuilds = 0
        private set
    internal var centerRebuilds = 0
        private set
    internal var questionRebuilds = 0
        private set

    private var headerKey: Any? = null
    private var sideKey: Any? = null
    private var renderedState: ClarificationState? = null
    private var renderedRecord: ClarificationRecord = ClarificationRecord("")
    private var chatAgent: AgentType? = null

    // ---- 各页保持的组件，供对话框读取输入与就地更新 ----
    private var inputArea: JBTextArea? = null
    internal var agentSegment: AgentSegment? = null
        private set
    private var enabledAgentTypes: List<AgentType> = emptyList()
    private var defaultAgentType: AgentType? = null
    private var progressLabel: JBLabel? = null
    private var elapsedComment: JEditorPane? = null

    private var investigationKind = InvestigationKind.ROUND
    private var investigationStartedAt = 0L
    private var resultArea: JBTextArea? = null

    // ---- 提问页 ----
    private var drafts: BatchDrafts? = null

    /** 左栏的题目项：这一批每题一项，多题时最后一项是「我的回答」；不在提问页时为 null。 */
    internal var navItems: List<NavItem>? = null
        private set
    private val questionArea = JPanel(BorderLayout()).apply { isOpaque = false }
    internal var options: OptionWidgets? = null
        private set
    private var openAnswerArea: JBTextArea? = null

    /** 当前题目的选项按钮与"其他"。 */
    internal class OptionWidgets(val buttons: List<JToggleButton>, val otherButton: JToggleButton, val otherField: JBTextField)

    init {
        // 数字键选择选项、←/→ 换题：焦点在当前页或左栏任何位置（输入框除外）都可用。
        // 两处都装：焦点在当前页时由当前页接，在左栏题目项上时由外层接
        for (target in listOf(component, root)) {
            val map = target.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
            for (n in 1..9) {
                map.put(KeyStroke.getKeyStroke(KeyEvent.VK_0 + n, 0), "imux.choose$n")
                map.put(KeyStroke.getKeyStroke(KeyEvent.VK_NUMPAD0 + n, 0), "imux.choose$n")
                target.actionMap.put("imux.choose$n", keyAction { if (!typingInText()) choose(n - 1) })
            }
            installTabKeys(target)
        }
    }

    fun render(
        state: ClarificationState,
        record: ClarificationRecord,
        inputPrefill: String,
        chatAgent: AgentType? = null,
    ) {
        this.chatAgent = chatAgent
        renderedRecord = record
        val old = renderedState
        renderedState = state
        renderHeader(state, record)
        if (!needsCenterRebuild(old, state)) {
            updateInPlace(state)
            renderSide(state, record)
            return
        }
        centerRebuilds++
        clearWidgets()
        val page =
            when (state) {
                ClarificationState.Input -> inputPage(inputPrefill)
                is ClarificationState.Investigating -> investigatingPage(state, investigationKind(record))
                is ClarificationState.Asking -> askingPage(state)
                is ClarificationState.Result -> resultPage(state)
                is ClarificationState.Sending -> sendingPage(state)
                is ClarificationState.Failed -> failedPage(state)
            }
        body.removeAll()
        body.add(page, BorderLayout.CENTER)
        renderSide(state, record)
        content.revalidate()
        content.repaint()
        if (state is ClarificationState.Asking) focusCurrent()
    }

    /**
     * 当前页在给定宽度下需要的高度（含内边距）。自动换行的文字的首选高度取决于上一次布局给的宽度，
     * 所以按这个宽度布局几遍再取首选高度；只在打开窗口时算一次初始尺寸用，不需要窗口 peer。
     */
    fun preferredContentHeight(width: Int): Int {
        content.setSize(width, content.height.coerceAtLeast(1))
        repeat(3) { layoutTree(content) }
        return content.preferredSize.height
    }

    private fun layoutTree(c: java.awt.Component) {
        if (c is Container) {
            c.doLayout()
            c.components.forEach(::layoutTree)
        }
    }

    /** 已用秒数：由对话框的计时器每秒调用，只改这一行文字。 */
    fun tick(nowMillis: Long) {
        elapsedComment?.text = elapsedText(nowMillis)
    }

    fun inputText(): String = inputArea?.text.orEmpty()

    /** 用户在输入页选的 Agent 类型；没有 combo（只有一种）或不在输入页时为 null。 */
    fun selectedAgentType(): AgentType? = agentSegment?.selected ?: defaultAgentType

    /** 设置可用的 Agent 类型和默认选中项；由对话框在创建视图后调用。 */
    fun setAgentTypes(enabled: List<AgentType>, default: AgentType) {
        enabledAgentTypes = enabled
        defaultAgentType = default
    }

    fun resultText(): String = resultArea?.text.orEmpty()

    /** 提问页停在哪；不在提问页时为 null。 */
    fun askingPage(): AskingPage? = drafts?.takeIf { renderedState is ClarificationState.Asking }?.page

    /** 这一批已填写的回答。 */
    fun answers(): Map<String, Answer> = drafts?.takeIf { renderedState is ClarificationState.Asking }?.filled().orEmpty()

    /** 下一题，或从最后一题到提交页。 */
    fun nextTab() {
        selectTab((drafts?.tab ?: return) + 1)
    }

    fun previousTab() {
        selectTab((drafts?.tab ?: return) - 1)
    }

    /** 换到第 [index] 题（等于题数时是「我的回答」）；只有一题、或已经停在那里时不动。 */
    fun selectTab(index: Int) {
        val d = drafts ?: return
        val items = navItems ?: return
        if (index !in items.indices || index == d.tab) return
        d.tab = index
        items.forEachIndexed { i, item -> item.selected = i == index }
        rebuildQuestionArea()
        focusCurrent()
        callbacks.askingPageChanged()
    }

    /** 提问页当前停在第几项（测试用）；不在提问页时为 null。 */
    internal fun currentTab(): Int? = drafts?.takeIf { renderedState is ClarificationState.Asking }?.tab

    private fun clearWidgets() {
        inputArea = null
        progressLabel = null
        elapsedComment = null
        resultArea = null
        drafts = null
        navItems = null
        agentSegment = null
        options = null
        openAnswerArea = null
        questionArea.removeAll()
    }

    private fun updateInPlace(state: ClarificationState) {
        when (state) {
            is ClarificationState.Investigating -> progressLabel?.let { setProgress(it, state.progress) }
            else -> Unit
        }
    }

    // ---- 头部：品牌色带 + 和谁聊 + 目标 + 四站进度 ----

    /** 头部显示的智能体：对话已经开始就是选定的那个，输入页是分段切换当前选的。 */
    private fun headerAgent(): AgentType = chatAgent ?: selectedAgentType() ?: AgentType.CLAUDE

    private fun renderHeader(state: ClarificationState, record: ClarificationRecord) {
        val agent = headerAgent()
        val input = state is ClarificationState.Input
        val goal = record.requirement.replace(Regex("\\s+"), " ").trim()
        val result = state is ClarificationState.Result && state.origin == ContentOrigin.AGENT
        val title =
            when {
                input -> messages.get("clarify.action.text")
                result -> messages.get("clarify.header.result")
                else -> messages.get("clarify.header.chat", agent.displayName)
            }
        val subtitle =
            when {
                input -> messages.get("clarify.input.comment")
                result -> messages.get("clarify.header.result.sub", agent.displayName, record.history.size)
                goal.isEmpty() -> messages.get("clarify.action.description")
                else -> goal
            }
        val stage = stageOf(state)
        val key = listOf(title, subtitle, agent, stage)
        if (key == headerKey) return
        headerKey = key
        headerRebuilds++
        header.update(title, subtitle, if (input || goal.isEmpty()) subtitle else requirementTooltip(record.requirement), agent, stage)
    }

    // ---- 左栏：上段这一批（固定）、下段已经定下（自己滚动） ----

    private fun renderSide(state: ClarificationState, record: ClarificationRecord) {
        val answered = record.recordedAnswers()
        val batch = (state as? ClarificationState.Asking)?.batch
        val agentName = headerAgent().displayName
        val key = listOf(state::class, answered, batch, agentName, navItems)
        if (key == sideKey) return
        sideKey = key
        // 上段「这一批」：固定不滚，当前要答的题永远看得见；还没有题时用占位行和一句话说明会出现什么
        side.top.removeAll()
        when {
            state is ClarificationState.Asking && navItems != null -> {
                side.top.add(sideHeading(messages.get("clarify.side.batch", state.batch.size)))
                navItems!!.forEach(side.top::add)
            }
            state is ClarificationState.Input -> sideEmptyBatch(messages.get("clarify.side.batch.empty.input", agentName), pending = false)
            state is ClarificationState.Investigating ->
                sideEmptyBatch(messages.get(if (answered.isEmpty()) "clarify.side.batch.empty.first" else "clarify.side.batch.empty.next", agentName), pending = true)
            state is ClarificationState.Failed -> sideEmptyBatch(messages.get("clarify.side.batch.empty.failed"), pending = false)
        }
        side.top.isVisible = side.top.componentCount > 0
        // 下段「已经定下 · N」：自己滚动；成果页列的是这份成果依据的回答
        val title = messages.get(if (state is ClarificationState.Result || state is ClarificationState.Sending) "clarify.side.basis" else "clarify.side.answered")
        side.bottomHeading.removeAll()
        side.bottomHeading.add(sideHeading(if (answered.isEmpty()) title else "$title · ${answered.size}"))
        side.list.removeAll()
        if (answered.isEmpty()) {
            side.list.add(sideNote(messages.get(if (state is ClarificationState.Input) "clarify.side.answered.empty.input" else "clarify.side.answered.empty")))
        } else {
            side.list.add(
                panel {
                    answered.forEach { line ->
                        row {
                            icon(AllIcons.General.GreenCheckmark).align(AlignY.TOP).gap(RightGap.SMALL)
                            text(html(line), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL)
                                .applyToComponent { font = JBFont.small(); foreground = UIUtil.getContextHelpForeground() }
                        }.layout(RowLayout.PARENT_GRID)
                    }
                }.apply { isOpaque = false }.let(::indented),
            )
        }
        side.refresh()
    }

    /** 上段还没有题时：三行虚线占位（思考中时淡淡带上品牌色）+ 一句说明。 */
    private fun sideEmptyBatch(note: String, pending: Boolean) {
        side.top.add(sideHeading(messages.get("clarify.side.batch.title")))
        listOf(0.58, 0.44, 0.52).forEach { side.top.add(GhostRow(it, if (pending) ::accent else null)) }
        side.top.add(sideNote(note))
    }

    private fun sideNote(text: String): JComponent =
        indented(
            panel { row { comment(html(text), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) } }.apply { isOpaque = false },
        ).apply { border = JBUI.Borders.empty(6, SIDE_TEXT_INDENT, 0, SIDE_TEXT_INDENT) }

    private fun sideHeading(text: String, top: Int = 0, plain: Boolean = false): JComponent =
        indented(
            JBLabel(text).apply {
                font = if (plain) JBFont.label() else JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
            },
        ).apply { border = JBUI.Borders.empty(top, SIDE_TEXT_INDENT, 4, 0) }

    private fun indented(c: JComponent): JPanel =
        JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(SIDE_TEXT_INDENT)
            add(c, BorderLayout.CENTER)
        }

    // ---- 各状态的中间区域 ----

    private fun inputPage(prefill: String): DialogPanel {
        val segment =
            if (enabledAgentTypes.size > 1) {
                AgentSegment(enabledAgentTypes, defaultAgentType ?: enabledAgentTypes.first(), messages.get("clarify.input.agent.label")) {
                    // 换了和谁聊，头部的色带、图标和左栏说明里的名字跟着换
                    renderHeader(ClarificationState.Input, renderedRecord)
                    renderSide(ClarificationState.Input, renderedRecord)
                    callbacks.chatAgentChanged()
                }
            } else null
        agentSegment = segment
        // 说明写在头部副标题里，这里只留一行小标题、输入框和选智能体
        return panel {
            row { cell(fieldLabel(messages.get("clarify.input.title"))) }
            row { inputArea = multiline(prefill, 5).applyToComponent { emptyText.text = messages.get("clarify.input.placeholder") }.component }
                .resizableRow()
            if (segment != null) {
                row { cell(fieldLabel(messages.get("clarify.input.agent.label"))) }.topGap(TopGap.MEDIUM)
                row { cell(segment).align(AlignX.FILL) }
            }
        }
    }

    /** 输入框上方的小标题：小一号的说明色文字。 */
    private fun fieldLabel(text: String) =
        JBLabel(text).apply {
            font = JBFont.small()
            foreground = UIUtil.getContextHelpForeground()
        }

    private fun investigatingPage(state: ClarificationState.Investigating, kind: InvestigationKind): JComponent {
        investigationKind = kind
        investigationStartedAt = state.startedAt
        val label =
            EllipsisLabel("").apply {
                horizontalAlignment = SwingConstants.CENTER
                // 进度多是读哪个文件、跑哪条命令，用等宽字
                font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, JBFont.label().size)
            }
        setProgress(label, state.progress)
        progressLabel = label
        // 居中：和谁聊的图标块带品牌色光圈，下面一行进度、一行已用秒数
        val column =
            panel {
                row { cell(ThinkingTile(::headerAgent)).align(AlignX.CENTER) }.bottomGap(BottomGap.SMALL)
                row { cell(label).resizableColumn().align(AlignX.FILL) }
                row { elapsedComment = comment(elapsedText(System.currentTimeMillis())).align(AlignX.CENTER).component }
            }.apply { isOpaque = false }
        return JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(column, GridBagConstraints().apply { fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 })
        }
    }

    /** 当前一步只占一行：长路径从中间省略，整行放不下再从末尾省略，完整内容看 tooltip。 */
    private fun setProgress(label: JBLabel, progress: String?) {
        label.text = progress?.takeIf(String::isNotBlank)?.let(::shortenPaths) ?: messages.get("clarify.progress.thinking")
        label.toolTipText = progress?.takeIf { it.isNotBlank() }
    }

    private fun elapsedText(nowMillis: Long): String {
        val seconds = ((nowMillis - investigationStartedAt) / 1_000).coerceAtLeast(0)
        val key =
            when (investigationKind) {
                InvestigationKind.FIRST_ROUND -> "clarify.elapsed.first"
                InvestigationKind.ROUND -> "clarify.elapsed.round"
            }
        return messages.get(key, seconds)
    }

    // ---- 提问页：左栏题目项 + 当前题目（或「我的回答」） ----

    private fun askingPage(state: ClarificationState.Asking): JComponent {
        val d = callbacks.draftsFor(state.batch)
        drafts = d
        // 左栏每题一项；多题时最后加「我的回答」，只有一题时直接提交、没有这一项
        val multi = state.batch.size > 1
        d.tab = if (multi) d.tab.coerceIn(0, d.batch.size) else 0
        val questions =
            d.batch.mapIndexed { i, q ->
                NavItem((i + 1).toString(), truncateCodePoints(q.header, MAX_HEADER_CHARS), headerTooltip(q), ::accent) { selectTab(i) }
            }
        val items = if (multi) questions + NavItem("≡", messages.get("clarify.question.review.tab"), null, ::accent) { selectTab(d.batch.size) } else questions
        items.forEachIndexed { i, item -> item.selected = i == d.tab }
        navItems = items
        d.batch.indices.forEach { updateNavItem(d, it) }
        rebuildQuestionArea()
        return questionArea
    }

    private fun accent() = AgentBrand.accent(headerAgent())

    /** 左栏这一题的编号圈与答案预览：答了染品牌色、写答了什么；没答写「默认」。 */
    private fun updateNavItem(d: BatchDrafts, index: Int) {
        val item = navItems?.getOrNull(index) ?: return
        val q = d.batch[index]
        val answer = d.draftOf(q).toAnswer(q)
        item.answered = answer != null
        item.setAnswer(if (answer != null) answerSummary(q, answer) else messages.get("clarify.side.unanswered"))
        item.accessibleContext.accessibleDescription = item.answerLabel.text
    }

    private fun rebuildQuestionArea() {
        val d = drafts ?: return
        questionRebuilds++
        options = null
        openAnswerArea = null
        questionArea.removeAll()
        val panel = if (d.tab >= d.batch.size) reviewPanel(d) else questionPanel(d, d.batch[d.tab])
        questionArea.add(panel, BorderLayout.CENTER)
        questionArea.revalidate()
        questionArea.repaint()
    }

    private fun questionPanel(d: BatchDrafts, question: Question): DialogPanel {
        if (question.kind == QuestionKind.OPEN) return openQuestionPanel(d, question)
        val draft = d.draftOf(question)
        val multi = question.multiSelect
        fun toggle(text: String): JToggleButton = if (multi) JBCheckBox(text) else JBRadioButton(text)
        val buttons =
            question.options.map { option ->
                val label = truncateCodePoints(option.label, LABEL_CHARS)
                toggle(label).apply {
                    if (label != option.label) toolTipText = option.label
                    isSelected = option.id in draft.picked
                    isOpaque = false
                    // 推荐在旁边的小签上，读屏照旧念出来
                    if (option.recommended) accessibleContext.accessibleName = messages.get("clarify.question.recommended", label)
                }
            }
        val otherButton =
            toggle(messages.get("clarify.question.other")).apply {
                isSelected = draft.other
                isOpaque = false
                foreground = UIUtil.getContextHelpForeground()
            }
        // 「其他」的输入框不带框，嵌在虚线卡片里，空着时写提示
        val otherField =
            JBTextField(draft.otherText).apply {
                border = JBUI.Borders.empty()
                isOpaque = false
                emptyText.text = messages.get("clarify.question.other.placeholder")
            }
        // 单选题的互斥：原来由 UI DSL 的按钮组负责，选项改成各自一张卡片后在这里建组
        if (!multi) ButtonGroup().apply { (buttons + otherButton).forEach(::add) }
        val cards =
            question.options.mapIndexed { i, option -> optionCard(buttons[i], option.description, option.recommended, i + 1) } +
                optionCard(otherButton, null, false, question.options.size + 1, otherField)

        fun changed() {
            updateNavItem(d, d.tab)
            cards.forEach(JComponent::repaint)
        }
        buttons.forEachIndexed { i, button ->
            val id = question.options[i].id
            button.addItemListener { e ->
                if (e.stateChange == ItemEvent.SELECTED) {
                    if (!multi) {
                        draft.picked.clear()
                        draft.other = false
                    }
                    draft.picked += id
                } else {
                    draft.picked -= id
                }
                changed()
            }
        }
        otherButton.addItemListener { e ->
            draft.other = e.stateChange == ItemEvent.SELECTED
            if (draft.other && !multi) draft.picked.clear()
            // 选了"其他"就是要写字
            if (draft.other && !otherField.hasFocus()) otherField.requestFocusInWindow()
            changed()
        }
        otherField.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    draft.otherText = otherField.text
                    // 在"其他"里打字就是选了它
                    if (otherField.text.isNotEmpty() && !otherButton.isSelected) otherButton.isSelected = true else changed()
                }
            },
        )
        val all = buttons + otherButton
        all.forEachIndexed { i, button -> installOptionKeys(button, all, i, choosesOnEnter = !multi) }
        options = OptionWidgets(buttons, otherButton, otherField)

        val fallback = question.fallback
        return panel {
            questionHeading(question)
            // 卡片之间留一道窄缝：DSL 的行距最小一档也嫌宽，卡片放进一列竖排
            val column = JPanel(VerticalLayout(JBUI.scale(7))).apply { isOpaque = false }
            cards.forEach(column::add)
            row { cell(column).resizableColumn().align(AlignX.FILL) }.topGap(TopGap.SMALL)
            if (fallback.isNotBlank()) {
                row { comment(html(messages.get("clarify.question.unanswered", fallback)), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) }
                    .topGap(TopGap.SMALL)
            }
        }
    }

    /** 选项按钮里文字的起点：复选框用平台的计算；单选按钮按同样的算法（左内边距 + 图标宽 + 图标与文字间距）。 */
    private fun textOffset(button: JToggleButton): Int =
        if (button is JBCheckBox) UIUtil.getCheckBoxTextHorizontalOffset(button)
        else button.insets.left + (UIManager.getIcon("RadioButton.icon")?.iconWidth ?: JBUI.scale(16)) + button.iconTextGap

    /**
     * 按钮栏左边的键盘提示（键帽 + 说明）：输入页可换智能体时是 ←/→ 换智能体；提问页是数字键选、多题时 ←/→ 换题；
     * 「我的回答」和其他页没有。
     */
    fun keyHints(): List<KeyHint> {
        val state = renderedState
        if (state is ClarificationState.Input) return if (agentSegment != null) listOf(KeyHint(listOf("←", "→"), messages.get("clarify.hint.agent"))) else emptyList()
        val d = drafts?.takeIf { state is ClarificationState.Asking } ?: return emptyList()
        if (d.tab >= d.batch.size) return emptyList()
        val q = d.batch[d.tab]
        val hints = mutableListOf<KeyHint>()
        if (q.kind == QuestionKind.CHOICE) hints += KeyHint(listOf("1–${q.options.size + 1}"), messages.get("clarify.hint.pick"))
        // 开放题在输入框里打字，←/→ 是移动光标，不提示换题
        if (d.batch.size > 1 && q.kind == QuestionKind.CHOICE) hints += KeyHint(listOf("←", "→"), messages.get("clarify.hint.question"))
        return hints
    }

    /**
     * 一个选项的卡片：选中时铺品牌色淡底、描品牌色边；「其他」那张是虚线边、带输入框。
     * 点卡片空白处或说明文字等于点选项本身；右边是它的数字键。
     */
    private fun optionCard(button: JToggleButton, description: String?, recommended: Boolean, key: Int, field: JBTextField? = null): RoundedBox {
        val card =
            RoundedBox(
                tint = { if (button.isSelected) ColorUtil.withAlpha(accent(), 0.13) else null },
                outline = { if (button.isSelected) ColorUtil.withAlpha(accent(), 0.75) else JBColor.border() },
                dashed = field != null,
            )
        card.border = JBUI.Borders.empty(OPTION_PADDING_V, 12, OPTION_PADDING_V, 10)
        // 单选按钮不能放进 UI DSL 的单元格（DSL 要求它属于 DSL 自己的按钮组），卡片用普通布局摆
        val top =
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                add(button, BorderLayout.WEST)
                when {
                    field != null -> add(field, BorderLayout.CENTER)
                    recommended ->
                        add(
                            JPanel(BorderLayout()).apply {
                                isOpaque = false
                                add(
                                    JBLabel(messages.get("clarify.question.recommended.tag")).apply {
                                        font = JBFont.small()
                                        foreground = accent()
                                        border = JBUI.Borders.compound(RoundedLineBorder(ColorUtil.withAlpha(accent(), 0.55), JBUI.scale(6)), JBUI.Borders.empty(0, 5))
                                    },
                                    BorderLayout.WEST,
                                )
                            },
                            BorderLayout.CENTER,
                        )
                }
            }
        val inner =
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(top, BorderLayout.NORTH)
                if (description != null) {
                    add(
                        panel { row { comment(html(description), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) } }.apply {
                            isOpaque = false
                            // 说明与选项文字对齐
                            border = JBUI.Borders.emptyLeft(textOffset(button))
                        },
                        BorderLayout.CENTER,
                    )
                }
            }
        card.add(inner, BorderLayout.CENTER)
        // 右侧数字键帽，竖直居中
        card.add(
            JPanel(GridBagLayout()).apply {
                isOpaque = false
                border = JBUI.Borders.emptyLeft(8)
                add(keyBadge(key.toString(), UIUtil.getContextHelpForeground()))
            },
            BorderLayout.EAST,
        )
        val click =
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (!button.isSelected || button is JBCheckBox) button.doClick()
                }
            }
        tree(card).filter { (it !== button && it !is JTextComponent) || it is JEditorPane }.forEach { it.addMouseListener(click) }
        return card
    }

    private fun Panel.questionHeading(question: Question) {
        if (question.context.isNotBlank()) {
            row { cell(contextNote(question.context)).resizableColumn().align(AlignX.FILL) }.bottomGap(BottomGap.SMALL)
        }
        row { text(html(question.text), MAX_LINE_LENGTH_WORD_WRAP).bold().resizableColumn().align(AlignX.FILL) }
    }

    /** 对话者的看法：一张带它图标的圆角卡片，和下面要你回答的问题分开。 */
    private fun contextNote(context: String): RoundedBox =
        RoundedBox(tint = { SIDE_BACKGROUND }, outline = { JBColor.border() }).apply {
            border = JBUI.Borders.empty(10, 12)
            add(
                panel {
                    row {
                        icon(AgentIcons.forAgent(headerAgent())).align(AlignY.TOP).gap(RightGap.SMALL)
                        text(html(context), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL)
                    }
                }.apply { isOpaque = false },
                BorderLayout.CENTER,
            )
        }

    private fun openQuestionPanel(d: BatchDrafts, question: Question): DialogPanel =
        panel {
            questionHeading(question)
            val draft = d.draftOf(question)
            row {
                openAnswerArea = multiline(draft.text, 6).component.apply {
                    accessibleContext.accessibleName = question.text
                    document.addDocumentListener(object : DocumentAdapter() {
                        override fun textChanged(e: DocumentEvent) {
                            draft.text = text
                            updateNavItem(d, d.tab)
                        }
                    })
                }
            }.resizableRow().topGap(TopGap.SMALL)
            if (question.fallback.isNotBlank()) {
                row {
                    comment(html(messages.get("clarify.question.unanswered", question.fallback)), MAX_LINE_LENGTH_WORD_WRAP)
                        .resizableColumn().align(AlignX.FILL)
                }
            }
        }

    /** 提交页：逐题列出回答，点标签回到那一题修改。 */
    private fun reviewPanel(d: BatchDrafts): DialogPanel =
        panel {
            row { label(messages.get("clarify.review.batch.title")).bold() }
            row { comment(messages.get("clarify.review.comment"), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) }
            d.batch.forEachIndexed { i, q ->
                val answer = d.draftOf(q).toAnswer(q)
                row {
                    // 题目名是品牌色的链接，点了回到那一题
                    link(truncateCodePoints(q.header, MAX_HEADER_CHARS)) { selectTab(i) }
                        .align(AlignY.TOP)
                        .gap(RightGap.SMALL)
                        .applyToComponent {
                            toolTipText = headerTooltip(q)
                            foreground = accent()
                        }
                    if (answer != null) {
                        text(html(answerSummary(q, answer)), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL)
                    } else {
                        comment(html(messages.get("clarify.review.unanswered", q.fallback)), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL)
                    }
                }.layout(RowLayout.PARENT_GRID)
            }
        }

    private fun answerSummary(question: Question, answer: Answer): String =
        when (answer) {
            is Answer.Picked ->
                (question.options.filter { it.id in answer.optionIds }.map { it.label } + listOfNotNull(answer.other?.let { messages.get("clarify.review.other", it) }))
                    .joinToString(" · ")
            is Answer.OwnWords -> if (question.kind == QuestionKind.OPEN) answer.text else messages.get("clarify.review.other", answer.text)
            Answer.Skipped -> ""
        }

    /** 焦点落在当前题选中的选项上（没选就是第一个）；提交页落在标签条上，回车即提交。 */
    private fun focusCurrent() {
        openAnswerArea?.let {
            it.requestFocusInWindow()
            return
        }
        val w = options
        if (w == null) {
            // 「我的回答」页：焦点落在第一个题目链接上，←/→ 和回车照样能用
            (tree(questionArea).firstOrNull { it is AbstractButton && it.isFocusable && it.isShowing } ?: component).requestFocusInWindow()
            return
        }
        ((w.buttons + w.otherButton).firstOrNull { it.isSelected } ?: w.buttons.firstOrNull())?.requestFocusInWindow()
    }

    /** 数字键：第 n 个选项（单选选中、多选勾选或取消）；最后一个数字是"其他"，并把焦点放进输入框。 */
    private fun choose(index: Int) {
        val w = options ?: return
        val multi = w.buttons.firstOrNull() is JBCheckBox
        when {
            index < w.buttons.size -> {
                val button = w.buttons[index]
                button.isSelected = !(multi && button.isSelected)
                button.requestFocusInWindow()
            }
            index == w.buttons.size -> {
                w.otherButton.isSelected = true
                w.otherField.requestFocusInWindow()
            }
        }
    }

    /**
     * 选项按钮上的键：←/→ 换标签，↑/↓ 在选项间移动焦点（不改选择）；单选题回车先选中焦点所在的选项，
     * 再按默认按钮。平台单选按钮自带的方向键行为在这里被覆盖。
     */
    private fun installOptionKeys(button: JToggleButton, all: List<JToggleButton>, index: Int, choosesOnEnter: Boolean) {
        installTabKeys(button)
        val map = button.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        map.put(KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0), "imux.optionUp")
        map.put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0), "imux.optionDown")
        button.actionMap.put("imux.optionUp", keyAction { all.getOrNull(index - 1)?.requestFocusInWindow() })
        button.actionMap.put("imux.optionDown", keyAction { all.getOrNull(index + 1)?.requestFocusInWindow() })
        if (choosesOnEnter) {
            button.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "imux.chooseAndGo")
            button.actionMap.put(
                "imux.chooseAndGo",
                keyAction {
                    button.isSelected = true
                    if (button === options?.otherButton) options?.otherField?.requestFocusInWindow()
                    else SwingUtilities.getRootPane(button)?.defaultButton?.takeIf { it.isShowing }?.doClick()
                },
            )
        }
    }

    private fun installTabKeys(target: JComponent) {
        val map = target.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        map.put(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0), "imux.previousTab")
        map.put(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0), "imux.nextTab")
        target.actionMap.put("imux.previousTab", keyAction { if (!typingInText()) previousTab() })
        target.actionMap.put("imux.nextTab", keyAction { if (!typingInText()) nextTab() })
    }

    private fun typingInText(): Boolean = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner is JTextComponent

    // ---- 结果、发送、失败 ----

    /** UI DSL 自带的多行输入框（带内边距、放在滚动面板里），按宽度换行，填满所在的行。 */
    private fun Row.multiline(text: String, rows: Int) =
        textArea()
            .rows(rows)
            .align(Align.FILL)
            .applyToComponent {
                lineWrap = true
                wrapStyleWord = true
                this.text = text
                caretPosition = 0
                PopupHandler.installPopupMenu(this, IdeActions.GROUP_CUT_COPY_PASTE, ActionPlaces.POPUP)
            }

    private fun resultPage(state: ClarificationState.Result): DialogPanel =
        panel {
            // 讨论成果的标题在头部；待整理的记录不是成果，正文里写明
            if (state.origin == ContentOrigin.NOTES) {
                row { label(messages.get("clarify.notes.title")).bold() }
                row { comment(messages.get("clarify.notes.hint"), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) }
            }
            if (state.comparisonFailed) {
                row { comment(messages.get("clarify.notes.compare.failed"), MAX_LINE_LENGTH_WORD_WRAP).resizableColumn().align(AlignX.FILL) }
            }
            row {
                resultArea = multiline(state.requirement, 8).component.apply {
                    document.addDocumentListener(object : DocumentAdapter() {
                        override fun textChanged(e: DocumentEvent) = callbacks.resultEdited(text)
                    })
                }
            }.resizableRow()
        }

    private fun sendingPage(state: ClarificationState.Sending): DialogPanel =
        panel {
            row {
                icon(AnimatedIcon.Default.INSTANCE).gap(RightGap.SMALL)
                label(messages.get("clarify.sending"))
            }
            row { multiline(state.requirement, 8).applyToComponent { isEditable = false } }.resizableRow()
        }

    private fun failedPage(state: ClarificationState.Failed): DialogPanel {
        val message =
            when (state.reason) {
                FailureReason.CANCELLED -> messages.get("clarify.failed.cancelled")
                FailureReason.TIMEOUT -> messages.get("clarify.failed.timeout", state.detail)
                FailureReason.PROTOCOL -> messages.get("clarify.failed.protocol")
                FailureReason.AGENT_ERROR -> messages.get("clarify.failed.error", state.detail)
            }
        val inner =
            panel {
                row {
                    icon(AllIcons.General.Warning).align(AlignY.TOP).gap(RightGap.SMALL)
                    text(html(message), MAX_LINE_LENGTH_WORD_WRAP)
                        .bold()
                        .resizableColumn()
                        .align(AlignX.FILL)
                        .applyToComponent { foreground = JBUI.CurrentTheme.Label.warningForeground() }
                        .comment(messages.get("clarify.failed.hint.agent", headerAgent().displayName), MAX_LINE_LENGTH_WORD_WRAP)
                }.layout(RowLayout.PARENT_GRID)
                state.raw?.let { raw ->
                    // 第一列留空，链接与上面的文字对齐
                    row {
                        cell()
                        link(messages.get("clarify.failed.raw.agent", headerAgent().displayName)) { callbacks.showAgentOutput(raw) }
                    }.layout(RowLayout.PARENT_GRID)
                }
            }.apply { isOpaque = false }
        // 失败说明放进与平台提示条同色的警告卡片
        return panel {
            row {
                cell(
                    RoundedBox(tint = { JBUI.CurrentTheme.Banner.WARNING_BACKGROUND }, outline = { JBUI.CurrentTheme.Banner.WARNING_BORDER_COLOR }).apply {
                        border = JBUI.Borders.empty(12, 14)
                        add(inner, BorderLayout.CENTER)
                    },
                ).resizableColumn().align(AlignX.FILL)
            }
        }
    }
}

/** 按钮栏左边的一条键盘提示：几个键帽和一句说明。 */
internal data class KeyHint(val keys: List<String>, val text: String)

/** 调查的种类：决定已用时间后面的说明。 */
internal enum class InvestigationKind { FIRST_ROUND, ROUND }

/** 用户还没提交过回答说明是第一轮。 */
internal fun investigationKind(record: ClarificationRecord): InvestigationKind =
    when {
        record.history.isEmpty() -> InvestigationKind.FIRST_ROUND
        else -> InvestigationKind.ROUND
    }

/** 标签与提交页链接的 tooltip：完整的短标签与问句。 */
private fun headerTooltip(q: Question): String = q.header + " — " + q.text

/** 进度里的长路径从中间省略，保留开头与文件名。 */
internal fun shortenPaths(text: String): String =
    text.split(' ').joinToString(" ") { token ->
        if (token.length > MAX_PATH_CHARS && ('/' in token || '\\' in token)) StringUtil.shortenPathWithEllipsis(token, MAX_PATH_CHARS) else token
    }

private const val MAX_PATH_CHARS = 48

/** 内容区的内边距（未缩放）：与原生对话框按钮栏的左右留白一致。 */
internal const val CONTENT_PADDING_H = 16

private fun tree(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::tree) ?: emptyList())

/** 交给 UI DSL 的文字按 HTML 显示：转义并保留换行。 */
private fun html(text: String): String = StringUtil.escapeXmlEntities(text).replace("\n", "<br>")

private fun keyAction(body: () -> Unit) =
    object : AbstractAction() {
        override fun actionPerformed(e: ActionEvent) = body()
    }

/** 宽度不够时省略显示的单行标签：首选宽度不撑大窗口，完整内容看 tooltip。 */
private class EllipsisLabel(text: String) : JBLabel(text) {
    override fun getPreferredSize(): Dimension = super.getPreferredSize().also { it.width = minimumSize.width }

    override fun getMinimumSize(): Dimension = Dimension(JBUI.scale(MIN_ELLIPSIS_WIDTH), super.getMinimumSize().height)

    companion object {
        private const val MIN_ELLIPSIS_WIDTH = 60
    }
}

/**
 * 滚动面板里的内容：宽度始终跟随视口（文字按窗口宽度换行）；视口比内容高时高度也跟随，
 * 让多行输入框随窗口拉伸；比内容矮时按首选高度出现滚动条。
 */
private class FillViewportPanel : JPanel(BorderLayout()), Scrollable {
    init {
        isOpaque = false
    }

    /**
     * 故意给得很小：对话框打开时平台取"pack 尺寸"与初始尺寸的较大者，内容区若按全部内容报首选尺寸，
     * 窗口就会被撑大；初始尺寸由对话框按当前页内容另算（[ClarificationView.preferredContentHeight]）。
     */
    override fun getPreferredScrollableViewportSize(): Dimension = JBUI.size(360, 160)

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        if (orientation == SwingConstants.VERTICAL) visibleRect.height else visibleRect.width

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = (parent as? JViewport)?.let { it.height > preferredSize.height } == true
}

/**
 * 头部下方的整块：左栏 + 当前页的滚动面板。窗口窄于 [SIDE_MIN_CONTENT_WIDTH] 时左栏让出位置。
 * 左栏与当前页各自滚动：当前页往下滚时左栏不动。
 */
private class SplitRoot(private val side: SideColumn, center: JComponent) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        add(side, BorderLayout.WEST)
        add(center, BorderLayout.CENTER)
    }

    override fun doLayout() {
        val show = width == 0 || width >= JBUI.scale(SIDE_MIN_CONTENT_WIDTH)
        if (side.isVisible != show) side.isVisible = show
        super.doLayout()
    }
}

/**
 * 左栏：固定宽度、深一档底色、右边一条分隔线。上段 [top]（这一批）固定不滚、底色浅一档；
 * 下段是 [bottomHeading]（已经定下 · N）加独立滚动的 [list]，内容多时自己出滚动条，底部渐隐提示下面还有。
 */
private class SideColumn : JPanel(BorderLayout()) {
    val top = JPanel(VerticalLayout(JBUI.scale(2))).apply {
        isOpaque = true
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(14, SIDE_PADDING, 14, SIDE_PADDING))
    }
    val bottomHeading = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(12, SIDE_PADDING, 0, SIDE_PADDING)
    }
    val list = ScrollColumn().apply { border = JBUI.Borders.empty(0, SIDE_PADDING, 12, SIDE_PADDING) }
    private val scroll =
        JBScrollPane(list).apply {
            border = JBUI.Borders.empty()
            viewportBorder = null
            isOpaque = false
            viewport.isOpaque = false
            horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            viewport.addChangeListener { this@SideColumn.repaint() }
        }

    init {
        isOpaque = true
        background = SIDE_BACKGROUND
        border = JBUI.Borders.customLineRight(JBColor.border())
        add(top, BorderLayout.NORTH)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(bottomHeading, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }, BorderLayout.CENTER)
    }

    fun refresh() {
        revalidate()
        repaint()
    }

    /** 下段还有没露出来的内容时，在底边画一道渐隐，看得出能往下滚。 */
    override fun paintChildren(g: Graphics) {
        super.paintChildren(g)
        val vp = scroll.viewport
        val view = vp.view ?: return
        if (vp.viewPosition.y + vp.height >= view.height) return
        val r = SwingUtilities.convertRectangle(vp.parent, vp.bounds, this)
        val h = JBUI.scale(30)
        val g2 = g.create() as Graphics2D
        try {
            g2.paint = GradientPaint(0f, (r.y + r.height - h).toFloat(), ColorUtil.withAlpha(SIDE_BACKGROUND, 0.0), 0f, (r.y + r.height).toFloat(), SIDE_BACKGROUND)
            g2.fillRect(r.x, r.y + r.height - h, r.width, h)
        } finally {
            g2.dispose()
        }
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(SIDE_WIDTH), super.getPreferredSize().height)

    override fun getMinimumSize(): Dimension = Dimension(JBUI.scale(SIDE_WIDTH), 0)
}

/** 左栏下段滚动区里的一列：宽度跟随视口，文字按左栏宽度换行。 */
private class ScrollColumn : JPanel(VerticalLayout(JBUI.scale(2))), Scrollable {
    init {
        isOpaque = false
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = visibleRect.height

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/**
 * 左栏宽度与显示它需要的最小内容宽度（未缩放）。左栏两侧留 [SIDE_PADDING]：题目项的选中底色从这里开始，
 * 小标题和回答再缩进一档，与题目项里的编号圈对齐在 16。
 */
private const val SIDE_WIDTH = 206
private const val SIDE_PADDING = 8
private const val SIDE_TEXT_INDENT = 8
internal const val SIDE_MIN_CONTENT_WIDTH = 580

/** 当前页的留白（未缩放）；右边与窗口边缘的留白用 [CONTENT_PADDING_H]。 */
private const val BODY_PADDING_TOP = 18
private const val BODY_PADDING_LEFT = 22
private const val BODY_PADDING_BOTTOM = 12

/** 选项卡片的上下内边距（未缩放）。 */
private const val OPTION_PADDING_V = 9

/** 左栏与看法卡片的底色：比面板深一档，随主题变。 */
private val SIDE_BACKGROUND = JBColor.lazy { ColorUtil.darker(UIUtil.getPanelBackground(), 1) }
