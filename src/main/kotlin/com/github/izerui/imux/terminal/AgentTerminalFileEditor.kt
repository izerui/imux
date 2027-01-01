package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.clarification.ClarificationService
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.keepalive.CacheKeepaliveService
import com.github.izerui.imux.keepalive.KeepaliveFormat
import com.github.izerui.imux.keepalive.KeepaliveTool
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.peer.PeerOutcome
import com.github.izerui.imux.peer.PeerOutcomeKind
import com.github.izerui.imux.peer.PeerProgressEvent
import com.github.izerui.imux.peer.PeerProgressKind
import com.github.izerui.imux.peer.PeerProgressSnapshot
import com.github.izerui.imux.peer.PeerSegmentKind
import com.github.izerui.imux.peer.PeerSegmentModel
import com.github.izerui.imux.peer.collapseWhitespace
import com.github.izerui.imux.peer.defaultPeerPartner
import com.github.izerui.imux.peer.lastResultLine
import com.github.izerui.imux.peer.pairToolState
import com.github.izerui.imux.peer.peerProgrammingActions
import com.github.izerui.imux.peer.peerSegmentModel
import com.github.izerui.imux.peer.resultTime
import com.github.izerui.imux.settings.ImuxSettings
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.ide.actions.CloseAction
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.actionSystem.ex.ActionButtonLook
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.event.VisibleAreaListener
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.IdeFrame
import com.intellij.ui.GotItTooltip
import com.intellij.ui.components.JBLayeredPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Point
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.beans.PropertyChangeListener
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLayeredPane
import javax.swing.Timer

/**
 * 把终端 view 的组件挂到 editor tab 上，并在标签页关闭时结束会话。
 */
class AgentTerminalFileEditor(
    private val project: Project,
    private val virtualFile: AgentTerminalVirtualFile,
) : UserDataHolderBase(),
    FileEditor {
    /**
     * 把落到面板上的焦点转交给真正的编辑器组件。
     *
     * 输入法候选窗的位置由 AWT 向**焦点所有者**问 `getInputMethodRequests()` 得到。
     * 终端的 EditorComponentImpl 上装有平台自己的输入法支持，外层 TerminalPanel 没有，
     * 因此 FileEditor 获得焦点时仍要把焦点交给当前 terminal editor。
     *
     * Claude 曾经出现的候选窗钉在旧输出处并不是焦点问题，而是 IDEA 262 在真实光标
     * 隐藏时不更新 cursorOffset；该问题由启动时启用 Claude native cursor 模式解决，
     * 见 AgentCommand.kt。
     */
    private val focusForwarder =
        object : FocusAdapter() {
            override fun focusGained(event: FocusEvent) {
                // 必须每次实时取：它解析自 TerminalLayeredPane 的 curEditor，
                // TUI 切 alternate buffer 时会换成另一个 editor 的 content component。
                // 存成字段就会在切 buffer 后把焦点投到已经不显示的旧 editor 上。
                val target = virtualFile.terminalView.preferredFocusableComponent
                if (target !== event.component && target.isShowing) {
                    IdeFocusManager.getInstance(project).requestFocusInProject(target, project)
                }
            }
        }

    /** 已挂上转发器的面板。用它保证只挂一次，也用于 [dispose] 时摘除。 */
    private var focusHost: JComponent? = null

    private var scrollButton: ActionButton? = null
    private var scrollButtonVisible = false
    private var observedEditor: Editor? = null
    private var imeCompositionSupport: AgentImeCompositionSupport? = null
    private val messageNavigator = SessionMessageNavigator(project, virtualFile, this)
    private var terminalLayer: JComponent? = null

    /** 终端顶部叠放的提示条：审查进度与结果、断线、轨迹失败等，平时不占行。 */
    private val noticeOverlay = TerminalNoticeOverlay(this, onChanged = { onNoticesChanged() })
    // 底部语音听写条单独一层，行高与顶部提示条相同
    private val voiceNoticeOverlay = TerminalNoticeOverlay(this, onChanged = { onNoticesChanged() })
    private val pairNotices = noticeOverlay.sink(NoticeSource.PAIR)
    // 启动注入有哪一项不能用了：顶部挂一条提示（没有启动注入的智能体什么也不挂）
    @Suppress("unused")
    private val injectionNotice = InjectionNotice(project, virtualFile, noticeOverlay.sink(NoticeSource.INJECTION), this)

    /** 点到轨迹卡片之外（终端正文、滚动条、叠加控件、提示条）就收起面板。 */
    private val trailOutsideClicks by lazy { TrailOutsideClicks { trailOverlay.collapse() } }
    private val trailOverlay =
        SessionTrailOverlay(
            project,
            virtualFile,
            this,
            focusTerminal = {
                IdeFocusManager.getInstance(project)
                    .requestFocusInProject(virtualFile.terminalView.preferredFocusableComponent, project)
            },
            relayout = {
                toolStrip?.refresh()
                terminalLayer?.revalidate()
                terminalLayer?.repaint()
            },
            notices = noticeOverlay.sink(NoticeSource.TRAIL),
        )
    private val activeModelDispatcher = ActiveModelDispatcher(
        schedule = { runnable ->
            ApplicationManager.getApplication().invokeLater {
                if (!disposed && !project.isDisposed) runnable.run()
            }
        },
        activeModel = { virtualFile.terminalView.outputModels.active.value },
        onActiveModel = { messageNavigator.activeOutputModelChanged(it) },
    )
    private val visibleAreaListener =
        VisibleAreaListener {
            refreshScrollButton()
            messageNavigator.viewportChanged()
        }
    private val editorMouseListener =
        object : EditorMouseListener {
            override fun mousePressed(event: EditorMouseEvent) {
                clearUnread()
            }

            override fun mouseReleased(event: EditorMouseEvent) {
                toolStrip?.component?.isVisible = true
                hoverShortcut?.selectingText(false)
            }
        }

    /** 拖选终端文字时先藏起浮动图标组，免得挡住要选的那几行；松开鼠标再出来。 */
    private val editorDragListener =
        object : EditorMouseMotionListener {
            override fun mouseDragged(event: EditorMouseEvent) {
                toolStrip?.component?.isVisible = false
                hoverShortcut?.selectingText(true)
            }

            // 不按键地移动：不在拖选（大按钮的拖选状态只看最近一次鼠标事件）
            override fun mouseMoved(event: EditorMouseEvent) {
                hoverShortcut?.selectingText(false)
            }
        }
    private var activeModelJob: Job? = null
    private var keyEventsJob: Job? = null
    private var progressJob: Job? = null
    private var cacheJob: Job? = null
    private var followBottomOnActivation = false
    private var disposed = false
    // 审查中用结对图标自己的动画（伙伴终端一闪一现），不用通用转圈：几个功能同时在忙也认得出是谁
    private val peerBusyIcon = AgentIcons.pairBusy
    private var peerSegment = PeerSegmentModel(PeerSegmentKind.IDLE)
    private var peerRefreshed = false
    /** 已经发过一次性提示的审查结果，按完成时间认；打开标签页时已有的结果不再提示。 */
    private var announcedOutcomeAt: Long? = null
    private var discussing: Boolean? = null

    // 右上角浮动图标组：结对编程、先聊再做、会话轨迹，以及其它功能的按钮（例如手机连接）。
    // 开着的功能显示「图标＋短字」并着色（结对显示伙伴名、审查中显示秒数），悬停看说明，点开是各自的菜单。
    private var pairState = ToolState(AgentIcons.pair, "", "")
    private val pairTool =
        object : SessionTool {
            override fun state() = pairState

            override fun perform(anchor: JComponent) = showPeerMenu(anchor)
        }
    private val talkTool =
        object : SessionTool {
            override fun state(): ToolState {
                val open = discussing == true
                return ToolState(
                    icon = if (open) AgentIcons.tinted(AgentIcons.talk, NoticeTone.SUCCESS) else AgentIcons.talk,
                    title = ImuxBundle.message("clarify.action.text"),
                    description = ImuxBundle.message(if (open) "clarify.status.open" else "clarify.action.description"),
                    label = if (open) ImuxBundle.message("clarify.tool.open") else null,
                    tone = if (open) NoticeTone.SUCCESS else null,
                )
            }

            override fun perform(anchor: JComponent) {
                ClarificationService.getInstance(project).open(virtualFile.sessionKey, virtualFile.tabId, virtualFile.agentType)
            }
        }

    /** 上一轮审查结果：结果提示收起后留在图标组左边，直到下一轮审查开始。 */
    private val resultChip = ResultChip { showPeerMenu(it) }
    private var toolStrip: TerminalToolStrip? = null
    /** 终端正文底部正中的大号按钮（语音听写的副本）；没有按钮声明 [HoverShortcut] 时为 null。 */
    private var hoverShortcut: HoverShortcutButton? = null
    // 审查进行时每秒刷新进度；终端不可见时跳过，切回来时由 SHOWING_CHANGED 补一次
    private val peerElapsedTimer =
        Timer(1_000) {
            if (!disposed && terminalLayer?.isShowing == true) refreshPeer()
        }
    private var toolsGotItCreated = false
    private var sessionLinkGotItCreated = false
    /** 结果 chip 上次的内容；没变就不重新布局图标组（审查进行时每秒都会走到这里）。 */
    private var chipShown: List<Any?>? = null

    /**
     * macOS 的 CloseContent（Command+W）从组件 DataContext 取 CloseTarget，平台默认目标
     * 会直接 closeFile、绕过 VirtualFilePreCloseCheck。只在本编辑器组件内覆盖该目标，
     * 让快捷键与标签关闭按钮共享同一份确认规则，并保持只关闭当前分屏的原生语义。
     */
    private val closeTarget =
        CloseAction.CloseTarget {
            val fileEditorManager = FileEditorManagerEx.getInstanceEx(project)
            fileEditorManager.currentWindow?.let { currentWindow ->
                fileEditorManager.closeFileWithChecks(virtualFile, currentWindow)
            }
        }

    private val scrollToBottomAction =
        object : DumbAwareAction(
            ImuxBundle.message("action.scroll.bottom.text"),
            ImuxBundle.message("action.scroll.bottom.description"),
            AllIcons.General.ArrowDown,
        ) {
            override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

            override fun update(event: AnActionEvent) {
                event.presentation.text = ImuxBundle.message("action.scroll.bottom.text")
                event.presentation.description = ImuxBundle.message("action.scroll.bottom.description")
                event.presentation.isEnabledAndVisible = scrollButtonVisible
            }

            override fun actionPerformed(event: AnActionEvent) {
                val host = TerminalHost.getInstance(project)
                host.scrollToBottom(virtualFile.terminalView)
                setScrollButtonVisible(false)
            }
        }

    init {
        ImuxSettings.getInstance().addLanguageListener(this) {
            scrollToBottomAction.templatePresentation.text = ImuxBundle.message("action.scroll.bottom.text")
            scrollToBottomAction.templatePresentation.description =
                ImuxBundle.message("action.scroll.bottom.description")
            scrollButton?.update()
            refreshPeer()
            refreshTalk()
        }
        SessionMonitor.getInstance(project).peerCoordinator.addStateListener(
            this,
        ) { sessionKey ->
            if (sessionKey == virtualFile.sessionKey) refreshPeer()
        }
        ClarificationService.getInstance(project).addOpenListener(this) { sessionKey ->
            ApplicationManager.getApplication().invokeLater({
                if (!disposed && sessionKey == virtualFile.sessionKey) refreshTalk()
            }, project.disposed)
        }
        refreshPeer()
        refreshTalk()

        // 会话装饰变化（例如连上或断开手机）时，让平台重新取本标签的图标。
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            SessionDecorationsListener.TOPIC,
            SessionDecorationsListener {
                if (!disposed && !project.isDisposed) {
                    FileEditorManager.getInstance(project).updateFilePresentation(virtualFile)
                    toolStrip?.refresh()
                    terminalLayer?.revalidate()
                }
            },
        )

        // 终端输出在应用后台仍会为每次光标变化排 EDT 滚动任务。激活时先同步到
        // 最新位置，随后积压任务因不能向上回滚而全部成为 no-op，避免逐次追到底部。
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationDeactivated(ideFrame: IdeFrame) {
                    if (ideFrame.project !== project || disposed) return
                    val manager = FileEditorManager.getInstance(project)
                    if (manager.selectedFiles.none { it === virtualFile }) return

                    val host = TerminalHost.getInstance(project)
                    val editor = host.currentTerminalEditor(virtualFile.terminalView)
                    followBottomOnActivation = editor != null && host.isScrolledToBottom(editor)
                }

                override fun applicationActivated(ideFrame: IdeFrame) {
                    if (ideFrame.project !== project || !followBottomOnActivation || disposed) return
                    followBottomOnActivation = false
                    val manager = FileEditorManager.getInstance(project)
                    if (manager.selectedFiles.none { it === virtualFile }) return

                    TerminalHost.getInstance(project).scrollToBottom(virtualFile.terminalView)
                }
            },
        )

        // 必须是 init 的最后一步：上面以及各字段初始化时发出的提示（例如轨迹已是失败状态）
        // 到这里才画出来，回调里用到的 resultChip、toolStrip 此时都已初始化
        // 收起记录放在会话上：拖动、移动标签重建编辑器后，用户收起的提示不再冒出来
        noticeOverlay.useDismissalStore(virtualFile.dismissedNotices)
        voiceNoticeOverlay.useDismissalStore(virtualFile.dismissedNotices)
        voiceNoticeOverlay.start()
        noticeOverlay.start()
    }

    private val editorComponent: JComponent by lazy(::createEditorComponent)

    override fun getComponent(): JComponent = editorComponent

    private fun createEditorComponent(): JComponent {
        val terminal = virtualFile.terminalView.component
        // getComponent 会被平台反复调用，这里做成幂等的
        if (focusHost !== terminal) {
            focusHost?.removeFocusListener(focusForwarder)
            terminal.addFocusListener(focusForwarder)
            focusHost = terminal
        }

        val scrollButton =
            ActionButton(
                scrollToBottomAction,
                scrollToBottomAction.templatePresentation.clone(),
                SCROLL_ACTION_PLACE,
                ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE,
            ).apply {
                setLook(ActionButtonLook.SYSTEM_LOOK)
                isVisible = scrollButtonVisible
            }
        this.scrollButton = scrollButton
        val navigatorComponent = messageNavigator.component
        val navigatorPreview = messageNavigator.previewComponent
        fun missing() = TerminalHost.getInstance(project).unavailableTools(virtualFile.tabId)
        val warning = ToolPill(object : SessionTool {
            override fun state() = ToolState(
                AllIcons.General.Warning, ImuxBundle.message("terminal.tools.unavailable"), ImuxBundle.message("terminal.tools.retry"),
            )

            override fun perform(anchor: JComponent) {
                val title = ImuxBundle.message("terminal.tools.unavailable")
                val panel = javax.swing.JPanel(java.awt.GridLayout(0, 1, 0, JBUI.scale(4))).apply {
                    border = JBUI.Borders.empty(8, 12)
                    missing().forEach { add(com.intellij.ui.components.JBLabel(ImuxBundle.message(it))) }
                    add(com.intellij.ui.components.JBLabel(ImuxBundle.message("terminal.tools.retry")))
                }
                JBPopupFactory.getInstance().createComponentPopupBuilder(panel, null)
                    .setTitle(title).createPopup().showUnderneathOf(anchor)
            }
        }, shown = { missing().isNotEmpty() })
        val infoTool = SessionInfoTool(project, virtualFile, this) { toolStrip?.component }
        val progressStore = com.github.izerui.imux.progress.TurnProgressStore.getInstance(project)
        val progressNotices = noticeOverlay.sink(NoticeSource.PROGRESS)
        val decorationNotices: (NoticeSource) -> NoticeSink = { source ->
            if (source == NoticeSource.VOICE) voiceNoticeOverlay.sink(NoticeSource.VOICE)
            else noticeOverlay.sink(source)
        }
        // 语音听写排第一；连接手机等其余装饰仍在结对、先聊再做、轨迹之后的原位。
        val leadingTools = SessionDecorations.tools(project, virtualFile, this, decorationNotices, leading = true)
        val decorationTools = SessionDecorations.tools(project, virtualFile, this, decorationNotices, leading = false)
        val leadingButtons = leadingTools.map(::ToolPill)
        val decorationButtons = decorationTools.map(::ToolPill)
        // 声明了大号副本的第一个按钮（语音听写）在终端正文底部正中再放一个大按钮，鼠标进终端时出现
        val hoverShortcut = (leadingTools + decorationTools).firstNotNullOfOrNull { tool ->
            (tool as? GuardedSessionTool)?.hoverShortcut()?.let { shortcut ->
                HoverShortcutButton(tool, shortcut)
            }
        }
        this.hoverShortcut = hoverShortcut
        // 会话保温按钮：支持保温的智能体的标签有（Claude、Freehand；Pi 用自带保温，Codex 不支持），功能按钮里的第一个，一直显示。
        // 保温按标签记，跟着这个标签里的智能体进程走；规则见 keepalive/KeepaliveRules.kt，各家点名的文案见 KeepaliveFormat.texts。
        val keepalive = CacheKeepaliveService.getInstance(project)
        fun running() = virtualFile.terminalView.sessionState.value is com.intellij.terminal.frontend.view.TerminalViewSessionState.Running
        val keepaliveTexts = KeepaliveFormat.forAgent(virtualFile.agentType)?.texts
        val keepaliveButton =
            if (virtualFile.agentType.supportsCacheKeepalive && keepaliveTexts != null) ToolPill(
                KeepaliveTool(
                    texts = keepaliveTexts,
                    view = { keepalive.view(virtualFile.tabId, running()) },
                    tier = { keepalive.tier(virtualFile.tabId) },
                    enable = { duration -> keepalive.enable(virtualFile.tabId, duration, running()) },
                    disable = { keepalive.disable(virtualFile.tabId) },
                ),
            ) else null
        val toolButtons = listOfNotNull(keepaliveButton) + leadingButtons +
            listOf(ToolPill(pairTool, pinned = true), ToolPill(talkTool), ToolPill(trailOverlay.tool)) +
            decorationButtons +
            ToolPill(infoTool) + warning
        // 大按钮跟着图标组一起刷新：图标组什么时候刷新，它就什么时候刷新
        val toolStrip = TerminalToolStrip(
            resultChip, toolButtons, virtualFile.agentType, listOfNotNull(hoverShortcut?.let { it::refresh }),
            compact = if (virtualFile.agentType.hasCompactCommand) { { sendCompact(project, virtualFile) } } else null,
        )
        if (keepaliveButton != null) {
            virtualFile.terminalView.coroutineScope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                keepalive.changes.collect { tabId -> if (tabId == virtualFile.tabId && !disposed) toolStrip.refresh() }
            }
        }
        this.toolStrip = toolStrip
        toolStrip.refresh()
        val notices = noticeOverlay.component
        val voiceNotices = voiceNoticeOverlay.component
        // 标签页里固定不变、不属于轨迹卡片的组件；终端正文与滚动条随编辑器切换另行绑定。
        // 轨迹按钮自己负责展开收起，不挂“点外面收起”，否则按下时先收起、松开又展开。
        trailOutsideClicks.attach(navigatorComponent)
        trailOutsideClicks.attach(navigatorPreview)
        trailOutsideClicks.attach(scrollButton)
        trailOutsideClicks.attach(notices)
        trailOutsideClicks.attach(resultChip)
        hoverShortcut?.let(trailOutsideClicks::attach)
        toolButtons.filter { it.tool !== trailOverlay.tool }.forEach(trailOutsideClicks::attach)
        startScrollTracking()
        startInputTracking()

        val overlays = TerminalOverlayPane(terminal, this).apply {
            add(scrollButton)
            setLayer(scrollButton, JLayeredPane.PALETTE_LAYER)
            add(navigatorComponent)
            setLayer(navigatorComponent, JLayeredPane.PALETTE_LAYER)
            // 悬停卡片压在图标组与轨迹面板之上，位置由导航器自己摆
            add(navigatorPreview)
            setLayer(navigatorPreview, JLayeredPane.POPUP_LAYER)
            // 展开的轨迹卡片是用户主动打开来看的，压在大按钮之上（大按钮又在听写条之上，所以卡片也盖住听写条重叠的那一角）
            add(trailOverlay.card)
            setLayer(trailOverlay.card, JLayeredPane.PALETTE_LAYER + 3)
            add(toolStrip.component)
            setLayer(toolStrip.component, JLayeredPane.PALETTE_LAYER)
            // 大按钮在提示条、听写条、「回到底部」箭头之上：用户把它拖到和它们重叠的地方时照样点得到；
            // 展开的轨迹卡片（PALETTE_LAYER + 3）和提问导航的悬停卡片（POPUP_LAYER）在它上面
            if (hoverShortcut != null) {
                add(hoverShortcut)
                setLayer(hoverShortcut, JLayeredPane.PALETTE_LAYER + 2)
            }
            // 提示条压在提问导航横线之上
            add(notices)
            setLayer(notices, JLayeredPane.PALETTE_LAYER + 1)
            add(voiceNotices)
            setLayer(voiceNotices, JLayeredPane.PALETTE_LAYER + 1)
        }
        val terminalLayer =
            object : JBLayeredPane(), UiDataProvider {
                init {
                    isOpaque = false
                    add(terminal)
                    setLayer(terminal, JLayeredPane.DEFAULT_LAYER)
                    add(overlays)
                    setLayer(overlays, JLayeredPane.PALETTE_LAYER)
                }

                override fun uiDataSnapshot(sink: DataSink) {
                    sink[CloseAction.CloseTarget.KEY] = closeTarget
                }

                override fun addNotify() {
                    super.addNotify()
                    scheduleScrollButtonRefresh()
                    ApplicationManager.getApplication().invokeLater({ showToolsGotIt(); showSessionLinkGotIt() }, project.disposed)
                }

                override fun doLayout() {
                    terminal.setBounds(0, 0, width, height)
                    overlays.setBounds(0, 0, width, height)

                    val horizontalInset = JBUI.scale(SCROLL_ROW_HORIZONTAL_INSET)
                    val minimumButtonSize = ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE
                    val toolbarWidth =
                        maxOf(width - horizontalInset * 2, minimumButtonSize.width)
                            .coerceAtMost(width.coerceAtLeast(0))
                    val toolbarHeight = minimumButtonSize.height
                    val x = ((width - toolbarWidth) / 2).coerceAtLeast(0)
                    val voiceHeight = if (voiceNotices.isVisible) voiceNotices.preferredSize.height.coerceAtMost(height.coerceAtLeast(0)) else 0
                    // 独立覆盖在底部，不改变终端尺寸；回到底部按钮上移避让。
                    voiceNotices.setBounds(0, (height - voiceHeight).coerceAtLeast(0), width, voiceHeight)
                    val y = (height - voiceHeight - toolbarHeight - JBUI.scale(12)).coerceAtLeast(0)
                    scrollButton.setBounds(x, y, toolbarWidth, toolbarHeight)

                    // 提问导航横线在滚动条内侧，盖在终端上层但只有横线本身接收鼠标
                    val navigatorWidth = messageNavigator.preferredWidth
                    val navigatorX =
                        (width - navigatorWidth - JBUI.scale(NAVIGATOR_RIGHT_INSET)).coerceAtLeast(0)
                    navigatorComponent.setBounds(navigatorX, 0, navigatorWidth, height)

                    // 提示条铺满顶部；图标组在它下面、横线列左侧；轨迹面板再往下，横线列始终完整可用
                    val noticeHeight = if (notices.isVisible) notices.preferredSize.height else 0
                    notices.setBounds(0, 0, width, noticeHeight)
                    val rightReserve = navigatorWidth + JBUI.scale(NAVIGATOR_RIGHT_INSET)
                    val margin = JBUI.scale(TOOL_STRIP_MARGIN)
                    // 窄分屏时先保住按钮，结果文字按剩余宽度缩短或只留图标
                    val stripRoom = (width - rightReserve - margin * 2).coerceAtLeast(0)
                    val strip = toolStrip.fit(stripRoom)
                    val stripY = noticeHeight + margin
                    toolStrip.component.setBounds(
                        (width - rightReserve - margin - strip.width).coerceAtLeast(0),
                        stripY,
                        strip.width,
                        strip.height,
                    )
                    trailOverlay.layout(width, height, rightReserve, stripY + strip.height)

                    // 大按钮可放在终端里除右侧提问导航横线以外的任何地方。默认位置让出的底部高度按「听写条出现时」算
                    // （一行听写条＋「回到底部」那一行和它下面的间距），而不是按听写条此刻在不在算：录音开始、结束都不挪动它。
                    if (hoverShortcut != null) {
                        val shortcutArea = java.awt.Rectangle(margin, margin, (width - rightReserve - margin * 2).coerceAtLeast(0), (height - margin * 2).coerceAtLeast(0))
                        // 右上角图标组（连同一圈间距）不让放：大按钮压上去会挡住那排小按钮
                        val toolStripKeepOut = java.awt.Rectangle(toolStrip.component.bounds).apply { grow(margin, margin) }
                        hoverShortcut.place(shortcutArea, JBUI.scale(NOTICE_HEIGHT) + toolbarHeight + JBUI.scale(12), toolStripKeepOut)
                    }
                }
            }
        this.terminalLayer = terminalLayer
        // 鼠标在不在终端里：挂在整个终端区域上，文字区、图标组、大按钮等浮层都算在里面，离开整块区域才算离开。
        // 用平台的 HoverListener（@ApiStatus.Experimental，只是警告级，插件验证不判失败）：平台在事件队列里统一判断进出，
        // 不用自己拼编辑器进出事件、计时复查，终端换缓冲区换了编辑器也不受影响。随本编辑器释放。
        if (hoverShortcut != null) {
            object : com.intellij.ui.hover.HoverListener() {
                override fun mouseEntered(component: java.awt.Component, x: Int, y: Int) = hoverShortcut.terminalEntered()

                override fun mouseMoved(component: java.awt.Component, x: Int, y: Int) = hoverShortcut.terminalEntered()

                override fun mouseExited(component: java.awt.Component) = hoverShortcut.terminalExited()
            }.addTo(terminalLayer, this)
        }
        // 进度条由三个状态流合成：当前会话的进度记录、标签图标所依据的运行态、界面语言。
        // 状态流只保存最新值，中途漏看几次也不会停在旧值；会话换 key 时 collectLatest 改订新 key 的进度。
        val progressKey = MutableStateFlow(virtualFile.sessionKey)
        val languageVersion = MutableStateFlow(0)
        TerminalHost.getInstance(project).addSessionKeyMigratedListener(this) { _, _ ->
            progressKey.value = virtualFile.sessionKey
        }
        ImuxSettings.getInstance().addLanguageListener(this) { languageVersion.update { it + 1 } }
        // 只改提示条、不写模型：开着模态对话框时也照常刷新。
        val codex = TerminalHost.getInstance(project).codexTab(virtualFile.tabId)
        val toolLine = codex?.takeIf { it.tools.useActivityLine }?.let {
            com.intellij.ui.components.JBLabel().apply {
                border = JBUI.Borders.empty(2, 8)
                isVisible = false
            }
        }
        progressJob = virtualFile.terminalView.coroutineScope.launch(
            Dispatchers.EDT + ModalityState.any().asContextElement()
        ) {
            if (toolLine != null) launch {
                codex.tools.line.collect { text ->
                    toolLine.text = text.orEmpty()
                    toolLine.isVisible = text != null
                }
            }
            val running = SessionMonitor.getInstance(project).runningFlow
            val delivery = noticeOverlay.sink(NoticeSource.DELIVERY)
            launch {
                combine(virtualFile.prompts.pending, languageVersion) { pending, _ ->
                    pending.firstOrNull()?.let { first ->
                        Notice(
                            key = "delivery",
                            tone = NoticeTone.INFO,
                            text = ImuxBundle.message("delivery.pending", pending.size, first.source),
                            closable = false,
                            actions = listOf(NoticeAction(ImuxBundle.message("clarify.sending.cancel")) { first.cancel() }),
                        )
                    }
                }.collect { if (!disposed && !project.isDisposed) delivery.persistent(it) }
            }
            progressKey.collectLatest { key ->
                combine(progressStore.state(key), running, languageVersion) { snapshot, runningIds, _ ->
                    sessionProgressNotice(key, snapshot, running = key in runningIds)
                }
                    .distinctUntilChanged()
                    .collect { notice -> if (!disposed && !project.isDisposed) progressNotices.persistent(notice) }
            }
        }
        // 图标组双轨小表里的上下文占比与缓存倒计时、缓存快到期的顶部倒数；与进度条共用会话 key 的变化，编辑器关闭时一起取消。
        cacheJob = virtualFile.terminalView.coroutineScope.watchPromptCache(
            project, virtualFile, progressKey, noticeOverlay.sink(NoticeSource.CACHE), { terminalLayer?.isShowing == true },
            { meter ->
                toolStrip.showMeter(meter)
                // 保温按钮的剩余时间每秒走一格，跟着小表一起刷新。
                if (virtualFile.agentType.supportsCacheKeepalive) toolStrip.refresh()
            },
        )
        if (virtualFile.agentType.detectsInputWaiting) CodexInputWaiting(project, virtualFile, this)
        terminalLayer.addHierarchyListener { event ->
            val showingChanged = event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L
            if (showingChanged && terminalLayer.isShowing && !disposed) refreshPeer()
            if (showingChanged && terminalLayer.isShowing && !disposed) showSessionLinkGotIt()
        }
        if (toolLine == null) return terminalLayer
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = codex.tools.hiding
            }
            override fun actionPerformed(e: AnActionEvent) {
                virtualFile.terminalView.coroutineScope.launch(Dispatchers.EDT) {
                    val text = kotlinx.coroutines.withContext(Dispatchers.IO) { codex.toolDetails() }
                    if (disposed || project.isDisposed) return@launch
                    val title = "Codex · " + ImuxBundle.message("settings.fold.tool.calls.label")
                    if (text == null) {
                        com.intellij.openapi.ui.Messages.showErrorDialog(project, ImuxBundle.message("terminal.codex.detailsFailed"), title)
                        return@launch
                    }
                    val snapshot = com.intellij.testFramework.LightVirtualFile(
                        "$title.txt", com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE,
                        text.ifBlank { ImuxBundle.message("clarify.side.answered.empty") },
                    ).apply { isWritable = false }
                    com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(snapshot, true)
                }
            }
        }.registerCustomShortcutSet(com.intellij.openapi.actionSystem.CustomShortcutSet(
            javax.swing.KeyStroke.getKeyStroke("ctrl O")), terminalLayer, this)
        return javax.swing.JPanel(java.awt.BorderLayout()).apply {
            add(terminalLayer, java.awt.BorderLayout.CENTER)
            add(toolLine, java.awt.BorderLayout.SOUTH)
        }
    }

    /** 第一次看到浮动图标组时说明一次；平台按 id 记住已看过。 */
    private fun showToolsGotIt() {
        val target = toolStrip?.component ?: return
        if (disposed || toolsGotItCreated || !target.isShowing) return
        // 每次切回标签页都会走到这里；一个编辑器只建一次，看过之后平台按 id 不再显示
        toolsGotItCreated = true
        GotItTooltip(TOOLS_GOT_IT_ID, ImuxBundle.message("terminal.tools.gotit.text"), this)
            .withHeader(ImuxBundle.message("terminal.tools.gotit.header"))
            // 平台的 BOTTOM_MIDDLE 挂在 @ApiStatus.Internal 的 Companion 上，这里自己算锚点
            .show(target) { component, _ -> Point(component.width / 2, component.height) }
    }

    /**
     * 工程里第一次同时开着两个以上会话时，在正看着的会话里说明一次：会话之间能互相查看、读对话、传话，对会话说就行
     * （imux_session 的三个会话间工具，没有按钮，不说就不知道有）。气泡指向这个会话的编辑器标签；
     * 不指输入行：刚打开时 CLI 还没画出界面，光标停在第一行，指过去就落在终端顶上。
     * 平台按 id 记住已看过，之后不再出现。右上角图标组的说明还没看过时先让它，免得两个气泡叠在一起，下次显示或切回标签时再出。
     */
    private fun showSessionLinkGotIt() {
        val target = terminalLayer ?: return
        if (disposed || sessionLinkGotItCreated || !target.isShowing) return
        if (TerminalHost.getInstance(project).openTerminalFiles().size < 2) return
        val probe = Disposer.newDisposable()
        val toolsPending = try { GotItTooltip(TOOLS_GOT_IT_ID, "", probe).canShow() } finally { Disposer.dispose(probe) }
        if (toolsPending) return
        sessionLinkGotItCreated = true
        val tooltip = GotItTooltip(SESSION_LINK_GOT_IT_ID, ImuxBundle.message("terminal.sessionlink.gotit.text"), this)
            .withHeader(ImuxBundle.message("terminal.sessionlink.gotit.header"))
        val tabLabel = editorTabLabel(target)
        if (tabLabel != null) {
            tooltip.show(tabLabel) { component, _ -> Point(component.width / 2, component.height) }
        } else {
            // 标签栏隐藏（标签位置设为无）或标签滚出可见区时，指向终端顶边中间
            tooltip.show(target) { component, _ -> Point(component.width / 2, 0) }
        }
    }

    /** 从终端往上找所在的编辑器标签栏，取本会话那一页的标签；标签栏隐藏或标签不可见时返回 null。 */
    private fun editorTabLabel(from: JComponent): JComponent? {
        var child: java.awt.Component = from
        var parent = from.parent
        while (parent != null) {
            if (parent is com.intellij.ui.tabs.JBTabs) {
                val info = parent.findInfo(child) ?: return null
                return (parent.getTabLabel(info) as? JComponent)?.takeIf { it.isShowing && it.width > 0 }
            }
            child = parent
            parent = parent.parent
        }
        return null
    }

    private fun onNoticesChanged() {
        refreshResultChip()
        toolStrip?.refresh()
        terminalLayer?.revalidate()
        terminalLayer?.repaint()
    }

    /**
     * 结对编程的状态落到三处：按钮图标与说明；审查进行中、失败、到达轮数上限暂停时的常驻提示；
     * 新结果的一次性提示（之后收进结果 chip）。
     */
    private fun refreshPeer() {
        val coordinator = SessionMonitor.getInstance(project).peerCoordinator
        val key = virtualFile.sessionKey
        val status = coordinator.status(key)
        val outcome = coordinator.lastOutcome(key)
        val model = peerSegmentModel(status, System.currentTimeMillis(), coordinator.scheduledReview(key))
        peerSegment = model
        val name = model.agentName.orEmpty()
        val progress = status?.progress
        val running = model.kind == PeerSegmentKind.RUNNING
        val failed = outcome?.takeIf { it.kind == PeerOutcomeKind.FAILED && !running }
        val interrupted = outcome?.takeIf { it.kind == PeerOutcomeKind.INTERRUPTED && !running }
        val pausedAtLimit = coordinator.pausedAtLimit(key).takeIf { !running }
        val runningText =
            if (progress != null) progressSummary(name, progress) else ImuxBundle.message("action.peer.status.starting", name)

        pairNotices.persistent(
            when {
                running ->
                    Notice(
                        key = "pair:running:${progress?.startedAtMillis ?: 0}",
                        tone = NoticeTone.INFO,
                        text = runningText,
                        icon = peerBusyIcon,
                        actions = listOf(NoticeAction(ImuxBundle.message("action.peer.segment.cancelRun")) { coordinator.cancelCurrentRun(key) }),
                    )
                failed != null -> failedNotice(failed)
                interrupted != null -> interruptedNotice(interrupted)
                pausedAtLimit != null ->
                    Notice(
                        key = "pair:maxRounds",
                        tone = NoticeTone.WARNING,
                        text = ImuxBundle.message("action.peer.notice.maxRounds", name, pausedAtLimit),
                        actions = listOf(NoticeAction(ImuxBundle.message("action.peer.close")) { coordinator.unbind(virtualFile.sessionKey) }),
                    )
                model.kind == PeerSegmentKind.SCHEDULED ->
                    Notice(
                        key = "pair:scheduled",
                        tone = NoticeTone.INFO,
                        text = ImuxBundle.message("action.peer.scheduled.notice", name),
                        actions = listOf(NoticeAction(ImuxBundle.message("action.peer.scheduled.cancel")) { coordinator.cancelScheduledReview(key) }),
                    )
                else -> null
            },
        )
        if (peerRefreshed) {
            val fresh = outcome?.takeIf { it.isConclusion() && it.finishedAtMillis != announcedOutcomeAt }
            // 结对就绪不再闪提示：结对按钮变绿并显示伙伴名就说明了
            if (fresh != null) pairNotices.flash(resultNotice(fresh))
        }
        announcedOutcomeAt = outcome?.finishedAtMillis
        peerRefreshed = true
        if (running) peerElapsedTimer.start() else peerElapsedTimer.stop()

        pairState =
            pairToolState(
                model,
                failed,
                lastResultLine(outcome, virtualFile.agentType.displayName),
                runningText,
                failed?.let(::failedText),
                peerBusyIcon,
            )
        refreshResultChip()
        toolStrip?.refresh()
    }

    private fun failedText(outcome: PeerOutcome): String =
        ImuxBundle.message(
            "action.peer.notice.failed",
            outcome.targetAgentType.displayName,
            collapseWhitespace(outcome.detail.orEmpty()).let { if (it.length <= MAX_FAILURE_CHARS) it else it.take(MAX_FAILURE_CHARS - 1) + "…" },
        )

    /** 审查失败：「重试」按当时的方式再审一次；还在结对时可以直接停止。 */
    private fun failedNotice(outcome: PeerOutcome): Notice {
        val coordinator = SessionMonitor.getInstance(project).peerCoordinator
        val key = virtualFile.sessionKey
        val bound = coordinator.boundTarget(key) != null
        val retry =
            NoticeAction(ImuxBundle.message("action.peer.notice.retry")) {
                if (coordinator.boundTarget(virtualFile.sessionKey) != null) {
                    coordinator.onTurnCompleted(virtualFile.sessionKey)
                } else {
                    coordinator.reviewOnce(virtualFile.sessionKey, outcome.targetAgentType, outcome.instruction)
                }
            }
        val stop = NoticeAction(ImuxBundle.message("action.peer.close")) { coordinator.unbind(virtualFile.sessionKey) }
        return Notice(
            key = "pair:failed:${outcome.finishedAtMillis}",
            tone = NoticeTone.WARNING,
            text = failedText(outcome),
            actions = if (bound) listOf(retry, stop) else listOf(retry),
        )
    }

    /** 单次审查被新一轮打断。提示在下一次任务开始、重新审查或手动关闭时消失；重新审查怎么审见 [com.github.izerui.imux.peer.PeerCoordinator.retryInterrupted]。 */
    private fun interruptedNotice(outcome: PeerOutcome): Notice {
        val retry =
            NoticeAction(ImuxBundle.message("action.peer.notice.reviewAgain")) {
                SessionMonitor.getInstance(project).peerCoordinator.retryInterrupted(virtualFile.sessionKey)
            }
        return Notice(
            key = "pair:interrupted:${outcome.finishedAtMillis}",
            tone = NoticeTone.WARNING,
            text = ImuxBundle.message("action.peer.notice.interrupted", outcome.targetAgentType.displayName),
            actions = listOf(retry),
        )
    }

    /** 审查给出了结论（通过或提了意见）；失败与被打断都没有结论，不进结果提示与结果 chip。 */
    private fun PeerOutcome.isConclusion(): Boolean = kind == PeerOutcomeKind.PASSED || kind == PeerOutcomeKind.FEEDBACK

    private fun resultNotice(outcome: PeerOutcome): Notice {
        val agent = outcome.targetAgentType.displayName
        return if (outcome.kind == PeerOutcomeKind.PASSED) {
            Notice("pair:passed", NoticeTone.SUCCESS, ImuxBundle.message("action.peer.notice.passed", agent))
        } else {
            Notice(
                "pair:feedback",
                NoticeTone.INFO,
                ImuxBundle.message("action.peer.notice.feedback", agent, virtualFile.agentType.displayName),
                icon = AgentIcons.review,
            )
        }
    }

    /** 结果 chip 只在没有结对提示条时出现：审查中、失败、结果提示还在顶部时不重复显示。 */
    private fun refreshResultChip() {
        val outcome =
            SessionMonitor.getInstance(project).peerCoordinator.lastOutcome(virtualFile.sessionKey)
                ?.takeIf { it.isConclusion() }
        val visible = outcome != null && peerSegment.kind != PeerSegmentKind.RUNNING && !noticeOverlay.isShowing(NoticeSource.PAIR)
        if (outcome != null) {
            val agent = outcome.targetAgentType.displayName
            val time = resultTime(outcome)
            val passed = outcome.kind == PeerOutcomeKind.PASSED
            resultChip.icon = if (passed) AllIcons.Status.Success else AgentIcons.review
            resultChip.setResult(
                visible,
                full = if (passed) ImuxBundle.message("action.peer.chip.passed", time) else ImuxBundle.message("action.peer.chip.feedback", agent, time),
                short = ImuxBundle.message(if (passed) "action.peer.chip.passed.short" else "action.peer.chip.feedback.short"),
            )
            resultChip.toolTipText =
                ImuxBundle.message(
                    "action.peer.chip.tooltip",
                    outcome.round,
                    agent,
                    time,
                    if (passed) ImuxBundle.message("action.peer.chip.passed.detail")
                    else ImuxBundle.message("action.peer.chip.feedback.detail", virtualFile.agentType.displayName),
                )
        } else {
            resultChip.setResult(false, "", "")
        }
        // 文字随语言、结果变化时宽度要重新分配（真正显示哪一种由 doLayout 里的 fit 决定）；没变就不动布局
        val shown = listOf(resultChip.wanted, resultChip.fullText, resultChip.shortText, resultChip.icon)
        if (shown == chipShown) return
        chipShown = shown
        toolStrip?.component?.revalidate()
        terminalLayer?.revalidate()
    }

    /** 先聊再做：讨论窗口开着时按钮显示「讨论中」。聊完交给这个终端的说明写在讨论窗口里，不另弹提示。 */
    private fun refreshTalk() {
        val open = ClarificationService.getInstance(project).isOpen(virtualFile.sessionKey)
        discussing = open
        toolStrip?.refresh()
    }

    /** 结对编程的下拉菜单：第一行是说明，其余按状态给出可做的事。 */
    private fun showPeerMenu(anchor: JComponent) {
        val key = virtualFile.sessionKey
        val coordinator = SessionMonitor.getInstance(project).peerCoordinator
        val targets = ImuxSettings.getInstance().enabledAgentTypes
        val status = coordinator.status(key)
        val group = DefaultActionGroup()
        group.add(Separator.create(ImuxBundle.message("action.peer.segment.hint")))
        // 上一轮结果（包括单次审查跑完自动解绑之后）：结果 chip 在窄屏被收起时，菜单里也看得到
        if (peerSegment.kind != PeerSegmentKind.RUNNING) {
            lastResultLine(coordinator.lastOutcome(key), virtualFile.agentType.displayName)?.let { group.add(Separator.create(it)) }
        }
        when (peerSegment.kind) {
            // 伙伴直接列在第一层，选一次就开启，不用再展开子菜单
            PeerSegmentKind.IDLE -> {
                group.add(Separator.create(ImuxBundle.message("action.peer.enable.hint")))
                group.addAll(*peerProgrammingActions(project, key, targets))
                group.addSeparator()
                group.add(
                    bannerAction(ImuxBundle.message("action.peer.once.hint"), AgentIcons.review, enabled = targets.isNotEmpty()) {
                        showReviewOncePopup(project, virtualFile, anchor)
                    },
                )
            }
            PeerSegmentKind.SCHEDULED -> {
                group.add(Separator.create(ImuxBundle.message("action.peer.scheduled.notice", peerSegment.agentName.orEmpty())))
                group.add(bannerAction(ImuxBundle.message("action.peer.scheduled.cancel")) { coordinator.cancelScheduledReview(key) })
            }
            PeerSegmentKind.RUNNING -> {
                group.add(bannerAction(ImuxBundle.message("action.peer.segment.cancelRun")) { coordinator.cancelCurrentRun(key) })
                group.add(bannerAction(ImuxBundle.message("action.peer.close")) { coordinator.unbind(key) })
            }
            PeerSegmentKind.READY, PeerSegmentKind.PASSED -> {
                val others = targets.filter { it != status?.targetAgentType }
                if (others.isNotEmpty()) {
                    group.add(Separator.create(ImuxBundle.message("action.peer.segment.switch")))
                    group.addAll(*peerProgrammingActions(project, key, others, includeUnbind = false))
                }
                group.addSeparator()
                group.add(bannerAction(ImuxBundle.message("action.peer.close")) { coordinator.unbind(key) })
            }
        }
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
            .showUnderneathOf(anchor)
    }

    private fun bannerAction(
        text: String,
        icon: Icon? = null,
        enabled: Boolean = true,
        run: () -> Unit,
    ) = object : DumbAwareAction(text, null, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = enabled
        }

        override fun actionPerformed(event: AnActionEvent) = run()
    }

    private fun progressSummary(
        agentName: String,
        progress: PeerProgressSnapshot,
    ): String {
        val elapsedSeconds = ((System.currentTimeMillis() - progress.startedAtMillis) / 1_000).coerceAtLeast(0)
        return ImuxBundle.message(
            "action.peer.progress.summary",
            agentName,
            progress.round,
            progress.completedActions,
            progressText(progress.current, MAX_BANNER_SUBJECT_CHARS),
            elapsedSeconds,
        )
    }

    private fun progressText(
        event: PeerProgressEvent,
        subjectLimit: Int = Int.MAX_VALUE,
    ): String {
        val subject =
            event.subject.let {
                if (it.length <= subjectLimit) it else it.take(subjectLimit - 1) + "…"
            }
        return when (event.kind) {
            PeerProgressKind.STARTING -> ImuxBundle.message("action.peer.progress.starting")
            PeerProgressKind.THINKING -> ImuxBundle.message("action.peer.progress.thinking")
            PeerProgressKind.TOOL_STARTED ->
                ImuxBundle.message("action.peer.progress.tool.running", subject.ifBlank { "tool" })

            PeerProgressKind.TOOL_FINISHED ->
                ImuxBundle.message("action.peer.progress.tool.finished", subject.ifBlank { "tool" })

            PeerProgressKind.RETRYING ->
                ImuxBundle.message("action.peer.progress.retrying", subject)

            PeerProgressKind.RESPONDING -> ImuxBundle.message("action.peer.progress.responding")
            PeerProgressKind.COMPLETED -> ImuxBundle.message("action.peer.progress.completed")
            PeerProgressKind.FAILED -> ImuxBundle.message("action.peer.progress.failed", subject)
        }
    }

    private fun startScrollTracking() {
        activeModelJob =
            virtualFile.terminalView.coroutineScope.launch {
                virtualFile.terminalView.outputModels.active.collect {
                    scheduleScrollButtonRefresh()
                    activeModelDispatcher.emission()
                }
            }
    }

    private fun startInputTracking() {
        keyEventsJob =
            virtualFile.terminalView.coroutineScope.launch {
                val monitor = SessionMonitor.getInstance(project)
                virtualFile.terminalView.keyEventsFlow.conflate().collect {
                    if (!monitor.isUnread(virtualFile.sessionKey)) return@collect
                    withContext(Dispatchers.EDT) {
                        if (
                            !disposed &&
                            !project.isDisposed &&
                            monitor.isUnread(virtualFile.sessionKey)
                        ) {
                            monitor.clearUnread(virtualFile.sessionKey)
                        }
                    }
                }
            }
    }

    private fun scheduleScrollButtonRefresh() {
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && !project.isDisposed) {
                refreshScrollButton()
            }
        }
    }

    private fun refreshScrollButton() {
        val host = TerminalHost.getInstance(project)
        val editor = host.currentTerminalEditor(virtualFile.terminalView)
        if (editor !== observedEditor) {
            if (observedEditor?.isDisposed == false) {
                observedEditor?.scrollingModel?.removeVisibleAreaListener(visibleAreaListener)
                observedEditor?.removeEditorMouseListener(editorMouseListener)
                observedEditor?.removeEditorMouseMotionListener(editorDragListener)
            }
            imeCompositionSupport?.dispose()
            imeCompositionSupport = null
            observedEditor = editor
            trailOutsideClicks.bindEditor(editor?.let(::terminalClickTargets).orEmpty())
            editor?.scrollingModel?.addVisibleAreaListener(visibleAreaListener)
            editor?.addEditorMouseListener(editorMouseListener)
            editor?.addEditorMouseMotionListener(editorDragListener)
            messageNavigator.bind(editor)
            if (editor != null && virtualFile.agentType.needsImeCompositionOverlay) {
                imeCompositionSupport =
                    AgentImeCompositionSupport(
                        editor,
                        virtualFile.terminalView,
                    )
            }
        }

        setScrollButtonVisible(editor != null && !host.isScrolledToBottom(editor))
    }

    private fun setScrollButtonVisible(visible: Boolean) {
        scrollButtonVisible = visible
        scrollButton?.isVisible = visible
        scrollButton?.update()
    }

    private fun clearUnread() {
        SessionMonitor
            .getInstance(project)
            .clearUnread(virtualFile.sessionKey)
    }

    /** 只在标签页首次打开时被平台咨询，之后的焦点由 [focusForwarder] 兜住。 */
    override fun getPreferredFocusedComponent(): JComponent = virtualFile.terminalView.preferredFocusableComponent

    override fun getName(): String = virtualFile.displayName

    override fun getFile(): VirtualFile = virtualFile

    override fun setState(state: FileEditorState) = Unit

    override fun getState(level: FileEditorStateLevel): FileEditorState = FileEditorState.INSTANCE

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = true

    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit

    override fun dispose() {
        disposed = true
        peerElapsedTimer.stop()
        activeModelJob?.cancel()
        activeModelJob = null
        keyEventsJob?.cancel()
        keyEventsJob = null
        progressJob?.cancel()
        progressJob = null
        cacheJob?.cancel()
        cacheJob = null
        if (observedEditor?.isDisposed == false) {
            observedEditor?.scrollingModel?.removeVisibleAreaListener(visibleAreaListener)
            observedEditor?.removeEditorMouseListener(editorMouseListener)
            observedEditor?.removeEditorMouseMotionListener(editorDragListener)
        }
        imeCompositionSupport?.dispose()
        imeCompositionSupport = null
        Disposer.dispose(messageNavigator)
        observedEditor = null
        scrollButton = null
        hoverShortcut = null

        // 摘监听器必须在下面的早退之前：拖动标签页会销毁本实例再建一个新的，
        // 早退时不摘就会把已死实例的转发器留在面板上，拖几次叠一串。
        focusHost?.removeFocusListener(focusForwarder)
        focusHost = null
        // 同理：终端编辑器会被新实例沿用，收起监听要摘干净，免得点一下去调已销毁的面板
        trailOutsideClicks.dispose()

        // 拖动标签页等操作会先销毁再重建编辑器，平台用这个标记区分。
        // 分屏已被禁止（见 AgentTerminalVirtualFile），所以走到下面就是这个会话唯一的编辑器在关闭。
        // 漏判会导致拖一下标签页就把会话杀了。
        if (virtualFile.getUserData(FileEditorManagerKeys.CLOSING_TO_REOPEN) == true) return

        val sessionKey = virtualFile.sessionKey
        // 会话真正关闭才取消轨迹生成；拖动标签页重建已在上面早退，任务继续。
        // 按 tabId 而不是当前 sessionKey 清理：/clear、/new 迁移前仍在跑的任务登记在旧 key 下
        com.github.izerui.imux.overview.ProgressOverviewService
            .getInstance(project)
            .trailStore
            .releaseOwner(virtualFile.tabId)
        project.serviceIfCreated<ClarificationService>()?.releaseOwner(virtualFile.tabId)
        TerminalHost.getInstance(project).closeSession(virtualFile)
        com.github.izerui.imux.monitor.SessionMonitor
            .getInstance(project)
            .sessionClosed(sessionKey)
    }

    private companion object {
        const val MAX_BANNER_SUBJECT_CHARS = 48
        const val MAX_FAILURE_CHARS = 160
        const val TOOL_STRIP_MARGIN = 8
        const val TOOLS_GOT_IT_ID = "imux.terminal.tools"
        const val SESSION_LINK_GOT_IT_ID = "imux.terminal.sessionLink"
        const val NAVIGATOR_RIGHT_INSET = 14
        const val SCROLL_ACTION_PLACE = "imuxTerminalEditor"
        const val SCROLL_ROW_HORIZONTAL_INSET = 30
    }
}

/**
 * 「审查一次」的小弹层：挂在 [anchor]（结对按钮，或上一轮结果的提示）下方、右边对齐，回车开始，Esc 或点外面关闭。
 * 原来是模态对话框；随手的一次性动作改成和手机弹窗一样的锚定弹层，不打断手上的事。
 */
internal fun showReviewOncePopup(project: Project, file: AgentTerminalVirtualFile, anchor: JComponent) {
    if (project.isDisposed) return
    val targets = ImuxSettings.getInstance().enabledAgentTypes
    if (targets.isEmpty()) return
    val coordinator = SessionMonitor.getInstance(project).peerCoordinator
    if (coordinator.boundTarget(file.sessionKey) != null) return
    val preferred = defaultPeerPartner(file.agentType, targets, ImuxSettings.getInstance().state.peerDefaultPartner) ?: targets.first()
    lateinit var popup: JBPopup
    val panel = ReviewOncePanel(targets, file.agentType, preferred) { request ->
        popup.cancel()
        if (project.isDisposed) return@ReviewOncePanel
        // 弹层开着时标签页可能关闭或迁移，也可能已经从别处开了结对或预约了审查；确认时重新校验，并使用此刻的会话 key。
        if (TerminalHost.getInstance(project).fileFor(file.terminalView) !== file) return@ReviewOncePanel
        coordinator.reviewOnce(file.sessionKey, request.reviewer, request.instruction, request.keepPairing)
    }
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.instructionField)
        .setRequestFocus(true)
        .setFocusable(true)
        .setCancelOnClickOutside(true)
        .createPopup()
    if (anchor.isShowing) {
        popup.show(RelativePoint(anchor, Point(anchor.width - panel.preferredSize.width, anchor.height + JBUI.scale(4))))
    } else {
        popup.showCenteredInCurrentWindow(project)
    }
}
