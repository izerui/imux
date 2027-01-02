package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.CodexTabServer
import com.github.izerui.imux.launch.BackgroundDelivery
import com.github.izerui.imux.launch.IdeaToolPlan
import com.github.izerui.imux.launch.configuredIdeaTools
import com.github.izerui.imux.launch.configuredAgentGuidance
import com.github.izerui.imux.launch.ideaMcpAttached
import com.github.izerui.imux.launch.configuredIdeaMcpEndpoint
import com.github.izerui.imux.launch.configuredSessionGuidance
import com.github.izerui.imux.launch.launchCommand
import com.github.izerui.imux.launch.launchEnvironment
import com.github.izerui.imux.launch.piIdeaMcpScript
import com.github.izerui.imux.launch.piSessionGuidanceScript
import com.github.izerui.imux.launch.piReporterScript
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.ClaudeRuntimeSession
import com.github.izerui.imux.session.PiReportEndpoint
import com.github.izerui.imux.session.blocksResume
import com.github.izerui.imux.session.deleteTabPidFile
import com.github.izerui.imux.session.imuxTabPidDir
import com.github.izerui.imux.session.tabPidFilePath
import com.github.izerui.imux.shell.resolveShell
import com.github.izerui.imux.turn.TurnNotifier
import com.github.izerui.imux.turn.TurnWatcher
import com.intellij.ide.DataManager
import com.intellij.ide.ui.UISettings
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.impl.EditorWindow
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTab
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import com.intellij.util.EventDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.plugins.terminal.block.util.TerminalDataContextUtils
import org.jetbrains.plugins.terminal.settings.TerminalLocalOptions
import java.nio.file.Files
import java.util.EventListener
import kotlin.coroutines.cancellation.CancellationException

fun interface TerminalSessionsListener : EventListener {
    fun sessionsChanged()
}

fun interface SessionKeyMigratedListener : EventListener {
    fun sessionKeyMigrated(
        from: String,
        to: String,
    )
}

/**
 * 终端换 key 之后，列表里该选中谁。
 *
 * `/clear`、`/new` 不产生标签页切换事件，`selectionChanged` 那条既有通路不会响；
 * 而 [AgentSessionTree.reload] 只会拿重绘前的 id 去 restoreSelection，
 * 等于把选中按死在一个已经不属于这个终端的会话上。所以必须主动挪。
 *
 * 判据是**这个终端是不是用户正看着的那个**（[isActiveTab]），而不是树上眼下选中了什么：
 * 打开终端后焦点就在终端里敲字，树的选中未必还停在那个会话上——中间点过别的会话、
 * 或被某次重绘弄丢，靠它做判据会静默失效。
 *
 * 终端不在前台时退回保守规则：只有选中的正是被迁移的那个会话才跟着走，
 * 免得用户正在列表里翻别的会话却被抢走选中。
 */
internal fun selectionAfterMigration(
    current: String?,
    from: String,
    to: String,
    isActiveTab: Boolean,
): String? =
    when {
        isActiveTab -> to
        current == from -> to
        else -> current
    }

/**
 * 拥有所有活着的终端 view，按 key 索引。
 *
 * 所有权规则：view 归本服务所有，但**关闭 editor tab 即结束会话**。
 *
 * 早期设计是「关标签页不杀进程」，为的是再点回来终端内容还在。实际用下来
 * 进程会不断累积——半天攒下六七个存活的 CLI，用户却没有收拾它们的入口。
 * 因此改为关标签页即终止；要接着聊仍可 resume，只是需要重新加载历史。
 */
@Service(Service.Level.PROJECT)
class TerminalHost(
    private val project: Project,
    private val scope: CoroutineScope,
) : Disposable {
    private val views = mutableMapOf<String, TerminalView>()
    private val pendingOpens = mutableMapOf<String, Job>()
    private val pendingSelections = mutableMapOf<String, Boolean>()
    private val launchContributions = mutableMapOf<String, TerminalLaunchContribution>()
    internal fun codexTab(tabId: String) = launchContributions[tabId]?.codexTab

    /** 后台消息只按标签和会话身份投递。确认、菜单和草稿由 CLI 自己管理。 */
    internal suspend fun sendBackground(file: AgentTerminalVirtualFile, text: String): BackgroundDelivery {
        if (project.isDisposed || files[file.sessionKey] !== file ||
            file.terminalView.sessionState.value !is TerminalViewSessionState.Running) {
            return BackgroundDelivery.UNAVAILABLE
        }
        val sender = launchContributions[file.tabId]?.backgroundSender
            ?: return BackgroundDelivery.UNAVAILABLE
        return sender.send(file.sessionId, text)
    }
    private val toolListings = java.util.concurrent.ConcurrentHashMap<String, IdeaToolPlan>()
    internal fun serverLabelKey(tabId: String, name: String): String? = launchContributions[tabId]?.serverLabels?.get(name)
    internal fun configuredServerNames(tabId: String): List<String> = launchContributions[tabId]?.let { part ->
        part.servers.filterNot { part.serverLabels[it.name] in part.piRegistrationFailures }.map { it.name } +
            listOfNotNull("idea".takeIf { part.ideaEndpoint != null })
    }.orEmpty()
    internal fun toolCatalogs(tabId: String) = launchContributions[tabId]?.toolCatalogs.orEmpty()
    internal fun toolDescriptions(tabId: String) = launchContributions[tabId]?.toolDescriptions.orEmpty()
    internal fun sessionIdeaEndpoint(tabId: String) = launchContributions[tabId]?.ideaEndpoint
    internal fun unavailableTools(tabId: String): Set<String> = launchContributions[tabId]?.let {
        it.unavailableTools + it.piRegistrationFailures
    }.orEmpty()

    internal fun updatePiRegistrationFailures(tabId: String, failed: Set<String>) {
        if (launchContributions[tabId]?.updatePiRegistrationFailures(failed) == true) SessionDecorations.changed()
    }
    internal fun recordPiCapabilities(report: com.github.izerui.imux.session.PiSessionReport) {
        val file = files.values.firstOrNull {
            it.tabId == report.tabId && it.agentType.hasSessionReportChannel
        } ?: return
        file.recordPiCapabilities(report)
    }
    internal fun recordModelEnvironment(tabId: String, sessionId: String, env: Map<String, String>?) {
        files.values.firstOrNull { it.tabId == tabId }?.recordModelEnvironment(sessionId, env)
    }
    private val preparationLock = Mutex()

    /**
     * 每个 key 对应的虚拟文件实例必须缓存并复用。
     * FileEditorManager 以 VirtualFile 实例为标签页身份：传同一个实例是「切到该标签页」，
     * 每次新建实例则会不断开出重复标签页。
     *
     * 必须是并发容器：写在 EDT（开关标签页），但 [openTabKeys] 会被后台轮询线程读，
     * 遍历时撞上写就会抛 ConcurrentModificationException。
     */
    private val files = java.util.concurrent.ConcurrentHashMap<String, AgentTerminalVirtualFile>()

    private val restorationState = SessionTabRestorationState()
    private var projectClosing = false

    /** 最近由用户关闭的会话。再次打开时不能从被强杀留下的半轮恢复为 WORKING。 */
    private val recentlyClosedSessions = LinkedHashSet<String>()

    /** 轮次监控。只有经本插件打开过的会话才纳入，见设计文档的监控范围决策。 */
    private val turnWatcher = TurnWatcher()

    private val sessionsChangedDispatcher = EventDispatcher.create(TerminalSessionsListener::class.java)
    private val keyMigratedDispatcher = EventDispatcher.create(SessionKeyMigratedListener::class.java)

    init {
        project.messageBus.connect(this).subscribe(
            ProjectCloseListener.TOPIC,
            object : ProjectCloseListener {
                override fun projectClosingBeforeSave(project: Project) {
                    if (project !== this@TerminalHost.project) return
                    persistRestorableTabs()
                }

                override fun projectClosing(project: Project) {
                    if (project !== this@TerminalHost.project) return
                    projectClosing = true
                }
            },
        )
    }

    /**
     * 在离开 EDT 扫描会话库之前，原子地取得恢复快照并开启持久化抑制。
     */
    fun beginTabRestoration(): List<RestorableSessionTabs.Tab> {
        ApplicationManager.getApplication().assertIsDispatchThread()
        return restorationState.capture(
            RestorableSessionTabs.getInstance(project).tabs(),
        )
    }

    /**
     * 恢复上次项目关闭前仍打开的标签。只恢复有真实 session id 的会话；pending 会话
     * 没有可传给 CLI 的 resume id，不能可靠重建。
     *
     * 这里只恢复标签状态，不立即启动所有后台 CLI。未选中的标签保留平台默认的
     * initOnShow 懒启动行为，用户首次显示该标签时才恢复进程，避免项目启动时同时
     * 拉起大量暂时不会使用的 agent。
     */
    fun restoreTabs(
        saved: List<RestorableSessionTabs.Tab>,
        sessions: Map<String, AgentSession>,
        runtime: Map<String, ClaudeRuntimeSession>,
    ) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        val resumable = saved.mapNotNull { tab ->
            val agentType = AgentType.entries.firstOrNull { it.cli == tab.agentId } ?: return@mapNotNull null
            val session = sessions[tab.sessionId]?.takeIf { it.agentType == agentType } ?: return@mapNotNull null
            if (runtime[tab.sessionId].blocksResume()) {
                TurnNotifier.notifyBusy(project, session.title)
                return@mapNotNull null
            }
            Triple(tab, agentType, session)
        }
        val editorManager = FileEditorManagerEx.getInstanceEx(project)
        restorationOpenOrder(
            resumable,
            openTabsAtEnd = UISettings.getInstance().openTabsAtTheEnd,
            hasSelectedTab = editorManager.currentWindow?.selectedFile != null,
        ).forEach { (tab, agentType, session) ->
            open(
                key = tab.sessionId,
                agentType = agentType,
                command = { tabId -> resumeCommand(agentType, tab.sessionId, tabId) },
                tabTitle = session.title,
                sessionId = tab.sessionId,
                selectAsCurrent = false,
            )
            turnWatcher.watch(
                tab.sessionId,
                agentType,
                session.filePath,
                inferInitialState = false,
            )
        }
    }

    fun finishTabRestoration(persistCurrentTabs: Boolean) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        restorationState.finish()
        if (persistCurrentTabs) persistRestorableTabs()
    }

    /**
     * 启动一个全新会话（不带 resume）。
     *
     * [key] 必须由调用方给出，且必须与 SessionListModel 的 pending key 一致——
     * 会话落盘后 [rebindKey] 要靠它把终端迁到真实会话 id 下。
     * 若两边各生成各的 key，迁移会静默失败，之后点击该会话就会重开一个
     * `--resume` 终端，与仍在运行的原终端抢同一个会话，CLI 会报
     * 「currently running as a background agent」。
     *
     * [onSettled] 在标签开出来（此刻 CLI 刚开始启动）或没开成时回调：开成给出标签，没开成给 null。可能不止一次，以第一次为准；
     * 没开成的那次不一定在 EDT 上。
     */
    fun openNew(
        agentType: AgentType,
        key: String,
        tabTitle: String,
        sessionId: String? = null,
        initialPrompt: String? = null,
        onSettled: ((AgentTerminalVirtualFile?) -> Unit)? = null,
    ) {
        open(
            key,
            agentType,
            { tabId -> newCommand(agentType, sessionId, initialPrompt, tabId) },
            tabTitle,
            sessionId,
            appendTab = true,
            onSettled = onSettled,
        )
    }

    /**
     * 结束会话：终止进程并清理记账。
     *
     * 由 [AgentTerminalFileEditor] 在标签页真正关闭时调用。
     * 「关标签页 = 结束会话」是明确的产品决策：不这么做，进程会不断累积，
     * 用户半天就能攒下六七个隐形的 CLI 却无从收拾。
     */
    fun closeSession(file: AgentTerminalVirtualFile) {
        file.prompts.discard()
        file.clearPiCapabilities()
        file.recordModelEnvironment(file.sessionKey, null)
        launchContributions.remove(file.tabId)?.close()
        toolListings.remove(file.tabId)
        val key = file.sessionKey
        // key 会在会话迁移时变化，也可能被另一个终端重新占用。只有账上仍然是这个
        // VirtualFile，才允许清掉 key 对应的 view 与 watcher；否则只结束自身的 view。
        if (files.remove(key, file)) {
            com.github.izerui.imux.progress.TurnProgressStore.getInstance(project).forget(key)
            turnWatcher.unwatch(key)
            rememberClosedSession(key)
            if (views[key] === file.terminalView) views.remove(key)
            persistRestorableTabs()
            sessionsChangedDispatcher.multicaster.sessionsChanged()
        }
        // Windows 的 pid 自报文件随标签一起消失。pid 会被系统复用，残留的文件会把一个
        // 毫不相干的新进程认成这个标签的 shell——那正是「认错比不迁移更糟」的那一类错。
        // 认 tabId 而不认 key：key 会随会话迁移而变，tabId 全程不变。
        if (SystemInfo.isWindows) deleteTabPidFile(imuxTabPidDir(), file.tabId)
        file.terminalView.coroutineScope.cancel()
    }

    /** 标签页集合变化（打开或结束）时回调，供界面立即刷新标记。 */
    fun addSessionsChangedListener(
        parentDisposable: Disposable,
        listener: TerminalSessionsListener,
    ) {
        sessionsChangedDispatcher.addListener(listener, parentDisposable)
    }

    /**
     * 当前开着标签页的会话 key。
     *
     * 这是「已打开」标记的唯一依据。不要改用 CLI 运行态文件去推断：那是进程状态，
     * 由 CLI 自己异步落盘，点击后要等它写出来再等下一轮轮询才能读到，标记会明显滞后；
     * 而标签页开没开是本服务自己的账，点击那一刻就是确定的。
     */
    fun openTabKeys(): Set<String> = files.keys.toSet()

    /**
     * 按 session key 关闭已打开的标签页。
     *
     * MCP 关闭和已确认的删除流程共用：直接关闭，不弹手动关闭的确认框。
     * [closeSession] 负责终止进程和清理记账，只有删除流程才另行删除文件。
     *
     * 返回值语义：
     * - `true`：标签页已关闭，或该 key 本就没有打开的标签页
     * - `false`：标签页仍然存在
     *
     * 必须在 EDT 调用。
     */
    fun closeTabBySessionKey(key: String): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        pendingOpens.remove(key)?.let {
            it.cancel()
            pendingSelections.remove(key)
            turnWatcher.unwatch(key)
        }
        val file = files[key] ?: return true
        FileEditorManager.getInstance(project).closeFile(file)
        return !files.containsKey(key)
    }

    /** 打开一个已有会话；若其终端已在运行则切到该标签页而不重启。 */
    fun openResume(
        agentType: AgentType,
        sessionId: String,
        tabTitle: String,
    ) {
        open(
            sessionId,
            agentType,
            { tabId -> resumeCommand(agentType, sessionId, tabId) },
            tabTitle,
            sessionId,
        )
    }

    /**
     * 从完成通知打开会话，并显示最新输出。
     *
     * 普通列表点击仍保留原滚动位置；通知表达的是「查看刚完成的结果」，
     * 因此选中标签页后要明确滚到底部。
     */
    fun openResumeAtBottom(
        agentType: AgentType,
        sessionId: String,
        tabTitle: String,
    ) {
        openResume(agentType, sessionId, tabTitle)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            views[sessionId]?.let(::scrollToBottom)
        }
    }

    fun turnWatcher(): TurnWatcher = turnWatcher

    /** 把会话纳入轮次监控。文件路径来自扫描结果（AgentSession.filePath）。 */
    fun startWatchingTurn(
        sessionId: String,
        agentType: AgentType,
        file: java.nio.file.Path,
    ) {
        val reopenedAfterClose = recentlyClosedSessions.remove(sessionId)
        turnWatcher.watch(sessionId, agentType, file, inferInitialState = !reopenedAfterClose)
    }

    private fun rememberClosedSession(sessionId: String) {
        recentlyClosedSessions += sessionId
        while (recentlyClosedSessions.size > RECENTLY_CLOSED_LIMIT) {
            recentlyClosedSessions.remove(recentlyClosedSessions.first())
        }
    }

    /**
     * 新建的会话在 CLI 落盘后才拿到真实 id，此时要把终端从 openNew 的合成 key
     * 迁到真实 id 下。不做这一步会有两个后果：运行中标识查不到；再次点击该会话
     * 会以真实 id 找不到已有终端，从而重开一个。
     *
     * 虚拟文件实例必须沿用同一个——它是标签页的身份，换实例会开出新标签页。
     */
    fun rebindKey(
        oldKey: String,
        newKey: String,
        newTitle: String,
    ): Boolean {
        if (oldKey == newKey) return true

        val view = views[oldKey]
        val file = files[oldKey]
        if (view == null || file == null) {
            // 不要静默返回：迁移失败意味着之后点击该会话会重开一个 --resume 终端，
            // 与仍在运行的原终端抢同一个会话。曾因两边 key 不一致而静默失败过。
            LOG.warn(
                "换 key 失败：找不到 key=$oldKey 的完整终端，目标 $newKey。" +
                        "view keys=${views.keys}, file keys=${files.keys}",
            )
            return false
        }

        // 探测期间用户可能已经点击了新会话，开出一个注定会 resume 冲突的重复终端。
        // 先按实例摘掉并关闭它，再把真正持有该会话的原终端迁过来。
        val activateMigrated =
            discardDuplicateTarget(newKey, sourceFile = file, sourceView = view)

        views.remove(oldKey)
        files.remove(oldKey)
        views[newKey] = view
        files[newKey] = file
        turnWatcher.unwatch(oldKey)
        com.github.izerui.imux.progress.TurnProgressStore.getInstance(project).migrate(oldKey, newKey)

        // 必须同步：未读标记按 sessionKey 清除，留着旧的 pending key 会清不掉；
        // 终端正文右键复制则读取真实 sessionId，二者要在同一次迁移中更新。
        // 首次拿到正式编号仍是原来的会话。/new、/clear 换了会话则不能把旧消息发过去。
        if (file.sessionId != null && file.sessionId != newKey) file.prompts.discard()
        file.sessionKey = newKey
        file.sessionId = newKey
        val metadata = com.github.izerui.imux.session.SessionMetadata.getInstance(project)
        metadata.bind(oldKey, newKey, file.tabId)
        updateTabTitle(file, metadata.title(newKey) ?: newTitle)
        persistRestorableTabs()
        if (activateMigrated) openSelected(file)

        // 界面得知道 key 变了，否则列表的选中态会一直停在旧会话上——
        // `/clear`、`/new` 不产生标签页切换事件，selectionChanged 那条通路不会响。
        keyMigratedDispatcher.multicaster.sessionKeyMigrated(oldKey, newKey)
        return true
    }

    private fun discardDuplicateTarget(
        key: String,
        sourceFile: AgentTerminalVirtualFile,
        sourceView: TerminalView,
    ): Boolean {
        val duplicateFile = files.remove(key)
        val duplicateView = views.remove(key)
        if (duplicateFile == null && duplicateView == null) return false

        val fileEditorManager = FileEditorManager.getInstance(project)
        val wasSelected =
            duplicateFile != null &&
                    fileEditorManager.selectedFiles.any { it === duplicateFile }
        turnWatcher.unwatch(key)
        if (duplicateFile != null && duplicateFile !== sourceFile) {
            fileEditorManager.closeFile(duplicateFile)
            duplicateFile.terminalView.coroutineScope.cancel()
        }
        if (duplicateView != null && duplicateView !== sourceView) {
            duplicateView.coroutineScope.cancel()
        }
        return wasSelected
    }

    /** 终端换 key 时回调，供界面把选中态一并迁走。在 EDT 调用。 */
    fun addSessionKeyMigratedListener(
        parentDisposable: Disposable,
        listener: SessionKeyMigratedListener,
    ) {
        keyMigratedDispatcher.addListener(listener, parentDisposable)
    }

    /**
     * 让已打开的标签页标题跟上最新的会话标题。
     *
     * 由 [com.github.izerui.imux.monitor.SessionMonitor] 在扫描结果变化时调用，
     * 不放在界面里：标签页开着而工具窗口没展开是常态，标题不该因此停更。
     *
     * 必须在 EDT 调用。
     */
    fun syncTabTitles(latestTitleOf: (String) -> String?) {
        val current = files.mapValues { (_, file) -> file.tabTitle }
        staleTabTitles(current, latestTitleOf).forEach { (key, title) ->
            files[key]?.let { updateTabTitle(it, title) }
        }
    }

    /**
     * 不再同步窗口标题：[com.github.izerui.imux.frame.AgentFrameTitleBuilder] 把文件名段
     * 整个抹掉了，窗口标题只剩项目名与会话状态，没有可跟的那一段。
     */
    internal fun updateTabTitle(
        file: AgentTerminalVirtualFile,
        newTitle: String,
    ) {
        if (file.tabTitle == newTitle) return
        file.tabTitle = newTitle
        // detached 后 backend tab 仍持有同一个 TerminalTitle。只更新 EditorTabTitleProvider
        // 会让终端状态栏等平台位置继续显示创建时名称，因此同步写入公开标题模型。
        file.terminalView.title.change { userDefinedTitle = newTitle }
        FileEditorManager.getInstance(project).updateFilePresentation(file)
        persistRestorableTabs()
    }

    /**
     * 已打开的标签页：tabId -> 它当前记账的会话 id。
     *
     * 供 [com.github.izerui.imux.session.driftOf] 与探测结果比对。tabId 是终端的固有
     * 身份，会话 id 则会随 `/clear`、`/new` 变化，两者必须分开看。
     */
    fun openTabsByTabId(): Map<String, String> = files.values.associate { it.tabId to it.sessionKey }

    /**
     * 选中一个**已打开**的标签并滚到最新输出，供桌面监视器跳转；标签不在时返回 false，绝不新开或恢复会话。
     *
     * 不走 [openResumeAtBottom]：那条路在标签已关时会重新启动会话，而桌面端点下去时
     * 标签可能刚好被关掉。按 tabId 找是因为会话 key 会随落盘、`/clear`、`/new` 改变。
     */
    fun focusOpenTab(tabId: String): Boolean {
        val file = files.values.firstOrNull { it.tabId == tabId } ?: return false
        openSelected(file)
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) scrollToBottom(file.terminalView)
        }
        return true
    }

    /** 此刻开着的所有会话标签（快照）；供会话之间互相查看、发消息（[com.github.izerui.imux.sessionlink.SessionLinkTools]）。 */
    internal fun openTerminalFiles(): List<AgentTerminalVirtualFile> = files.values.toList()

    /** 打开着的标签的标题；标签已关闭时为 null。 */
    fun tabTitleOf(tabId: String): String? = files.values.firstOrNull { it.tabId == tabId }?.tabTitle

    /** 打开着的标签是哪种 agent；标签已关闭时为 null。 */
    fun agentTypeOfTab(tabId: String): AgentType? = files.values.firstOrNull { it.tabId == tabId }?.agentType

    /**
     * 当前开着标签页的 agent 种类。
     *
     * 用来把探测限制在真正需要的范围：codex 那侧要遍历进程表再逐个 `lsof`，
     * 一个 codex 标签页都没开的时候跑这些纯属白费。
     */
    fun openTabAgentTypes(): Set<AgentType> = files.values.mapTo(mutableSetOf()) { it.agentType }

    /** 按 sessionKey 查找终端 view，供结对编程协调器注入文本。 */
    fun terminalViewOf(sessionKey: String): TerminalView? = files[sessionKey]?.terminalView

    internal fun sessionIdentityFor(view: TerminalView): Pair<AgentType, String>? =
        files.values
            .firstOrNull { it.terminalView === view }
            ?.let { file -> file.sessionId?.let { file.agentType to it } }

    /** 结对编程可在会话落盘前使用内部记账 key；不得用于复制、恢复或交接。 */
    internal fun sessionKeyFor(view: TerminalView): String? = fileFor(view)?.sessionKey

    internal fun fileFor(view: TerminalView): AgentTerminalVirtualFile? =
        files.values.firstOrNull { it.terminalView === view }

    /**
     * [command] 收的是 tabId 而不是拼好的命令行：Windows 上启动命令里要嵌入
     * 「把 shell 自己的 pid 写进 `<tabId>.pid`」这一段，而 tabId 恰好在这里才定下。
     * 用函数而不是提前拼好，也顺带保证复用已有 view 时不会白建一次 pid 文件目录。
     */
    private fun open(
        key: String,
        agentType: AgentType,
        command: (tabId: String) -> List<String>,
        tabTitle: String,
        sessionId: String?,
        selectAsCurrent: Boolean = true,
        preparedTabId: String? = null,
        appendTab: Boolean = false,
        onSettled: ((AgentTerminalVirtualFile?) -> Unit)? = null,
    ) {
        discardIfTerminated(key)
        if (preparedTabId == null && !files.containsKey(key) && TerminalLaunchContributions.available()) {
            if (pendingOpens.containsKey(key)) {
                if (selectAsCurrent) pendingSelections[key] = true
                return
            }
            val tabId = newTabId()
            val predecessor = pendingOpens.values.lastOrNull()
            val pending = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val openingJob = kotlinx.coroutines.currentCoroutineContext()[Job]!!
                var contribution: TerminalLaunchContribution? = null
                var attached = false
                try {
                    // IO 调度先后不等于请求顺序，显式等待前一项才能保持恢复标签的插入顺序。
                    // 在排队锁外查询版本和清单，避免串行等待。
                    val plan = configuredIdeaTools(project, projectPath(), agentType)
                    predecessor?.join()
                    // 恢复多标签时也保持调用顺序；等待端口不能阻塞 EDT。
                    preparationLock.withLock {
                        contribution = try {
                            TerminalLaunchContributions.prepare(project, tabId, agentType)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            LOG.warn("终端附加工具未接入：${e.javaClass.simpleName}")
                            TerminalLaunchContribution().also { it.unavailableTools = setOf("terminal.tools.other") }
                        }
                        if (agentType.usesTabAppServer) {
                            contribution.backgroundSender = try {
                                val shell = resolveShell(System.getenv("SHELL"), SystemInfo.isWindows,
                                    configuredShell = TerminalLocalOptions.getInstance().shellPath)
                                ApplicationManager.getApplication().getService(CodexTabServer::class.java)
                                    .acquire(shell, projectPath(), contribution.environment,
                                        display = { com.github.izerui.imux.settings.ImuxSettings.getInstance().state.toolCallDisplay },
                                        bound = { id ->
                                        scope.launch(Dispatchers.EDT) {
                                            if (!project.isDisposed && codexTab(tabId) != null) {
                                                com.github.izerui.imux.monitor.SessionMonitor.getInstance(project)
                                                    .codexThreadBound(tabId, id)
                                            }
                                        }
                                    })
                            } catch (e: java.io.IOException) {
                                LOG.warn("Codex 本地服务无法准备，保留普通终端", e)
                                null
                            }
                        }
                        withContext(Dispatchers.EDT) {
                            if (!pendingOpens.remove(key, openingJob)) return@withContext
                            val select = pendingSelections.remove(key) ?: selectAsCurrent
                            if (project.isDisposed || projectClosing) return@withContext
                            launchContributions[tabId] = contribution
                            toolListings[tabId] = plan
                            open(key, agentType, command, tabTitle, sessionId, select, tabId, appendTab, onSettled)
                            attached = files[key]?.tabId == tabId
                            if (attached) {
                                val lease = checkNotNull(contribution)
                                files[key]!!.terminalView.coroutineScope.coroutineContext[Job]?.invokeOnCompletion { lease.close() }
                            }
                        }
                    }
                } finally {
                    if (!attached) contribution?.close()
                    withContext(NonCancellable + Dispatchers.EDT) {
                        if (pendingOpens.remove(key, openingJob)) pendingSelections.remove(key)
                        if (!attached) {
                            launchContributions.remove(tabId)
                            toolListings.remove(tabId)
                        }
                        if (!project.isDisposed) persistRestorableTabs()
                    }
                }
            }
            pendingOpens[key] = pending
            pendingSelections[key] = selectAsCurrent
            // 准备途中被取消（工程关闭、会话被删）时走不到下面，在这里兜住；开成的那次已经先回调过。
            if (onSettled != null) pending.invokeOnCompletion { onSettled(null) }
            pending.start()
            return
        }
        val file =
            try {
                files.getOrPut(key) {
                    // tabId 必须在建 view 之前定下：它要作为环境变量随进程启动，
                    // 之后从进程 env 里读回来才认得出这个终端。
                    val tabId = preparedTabId ?: newTabId()
                    val view = views.getOrPut(key) { createView(agentType, command(tabId), tabTitle, tabId) }
                    AgentTerminalVirtualFile(tabTitle, view, key, agentType, tabId, sessionId)
                        .also(::closeTabWhenTerminated)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                launchFailed(key, tabTitle, e)
                onSettled?.invoke(null)
                return
            }
        onSettled?.invoke(file)
        if (selectAsCurrent) {
            openSelected(file, appendTab)
        } else {
            openWithoutSelecting(file)
        }
        persistRestorableTabs()
        // 与 closeSession 对称。缺了这一下，标记就只能等下一轮 3 秒轮询才亮。
        sessionsChangedDispatcher.multicaster.sessionsChanged()
    }

    /**
     * 终端没建起来（平台终端 API 变化、环境异常）：原先异常冒出去，只在状态栏留个内部错误，新建的占位行挂到 30 分钟超时，
     * 恢复标签时挂上的轮次监控也不撤。现在当作这个会话已关闭来收拾，并告诉用户哪个会话没开起来、为什么。
     * 异步启动时外层看到没挂上，会照常释放已准备好的附加工具。
     */
    private fun launchFailed(
        key: String,
        tabTitle: String,
        error: Exception,
    ) {
        LOG.warn("会话终端启动失败 key=$key", error)
        turnWatcher.unwatch(key)
        com.github.izerui.imux.monitor.SessionMonitor.getInstance(project).sessionClosed(key)
        NotificationGroupManager.getInstance().getNotificationGroup("imux.terminal")
            .createNotification(
                ImuxBundle.message("terminal.launch.failed", tabTitle, error.message ?: error.javaClass.simpleName),
                NotificationType.ERROR,
            ).notify(project)
    }

    /**
     * 选中并聚焦会话标签；还没打开就在当前编辑器组打开。
     *
     * 已开着时不能经 `openFile`：它打开到活动窗口的当前编辑器组，而会话文件禁止分屏
     * （见 [AgentTerminalVirtualFile]），标签若在另一组或独立窗口，平台会先 `closeFile` 再到当前组重开。
     * 这次关闭不带 `CLOSING_TO_REOPEN`，编辑器会当成真关闭而结束 CLI。
     * 也不能先 `currentWindow = 它所在的组`：那只接受活动窗口里的组，独立窗口里的会抛 IllegalArgumentException。
     * 所以直接在它所在的组里选中，再把那个窗口提到前面——平台复用已开着的独立窗口时也是这三步。
     */
    private fun openSelected(file: AgentTerminalVirtualFile, appendTab: Boolean = false) {
        val manager = FileEditorManagerEx.getInstanceEx(project)
        selectOpenedTab(
            windows = manager.windows.asList(),
            isOpenIn = { it.isFileOpen(file) },
            select = { window ->
                window.setSelectedComposite(file, true)
                window.requestFocus(true)
                window.toFront()
            },
            open = {
                val window = if (appendTab) manager.currentWindow else null
                val opened = window != null && openAtEnd(window.tabCount) { method, options ->
                    method.invoke(manager, file, window, options)
                }
                if (!opened && !manager.isFileOpen(file)) manager.openFile(file, true)
            },
        )
    }

    /**
     * 在后台打开标签：不抢焦点，也不替换当前选中的编辑器。
     *
     * 不用平台的 `FileEditorOpenRequest().withSelectAsCurrent(false)`：它是 Experimental API，
     * 262 → 263 之间换了包（`fileEditor.ex` → `fileEditor`）、构造函数改为私有、
     * 入口改成 `FileEditorManager.requestOpenFile`，同一份字节码不可能两边都解析得到，
     * 插件验证器在 263 上报 Class/Method not found，运行时则是 NoSuchClassError。
     *
     * 改为只用 262 起到 263 都存在的 `openFile(file, focusEditor = false)`：它会选中新标签，
     * 随即把原先选中的文件再选回来。两步在 EDT 上同步完成，中间没有重绘，用户看不到切换。
     * 新标签照旧插在原选中标签之后，[restorationOpenOrder] 的排序前提不变；
     * 窗口里原本没有选中标签时，新标签成为选中标签，也与原先的平台行为一致。
     */
    private fun openWithoutSelecting(file: AgentTerminalVirtualFile) {
        val manager = FileEditorManagerEx.getInstanceEx(project)
        // 已开着就什么都不做（原本两步下来也是原样），也避开 [openSelected] 里说的关闭再重开
        if (manager.isFileOpen(file)) return
        val previous = manager.currentWindow?.selectedFile
        manager.openFile(file, false)
        if (previous != null && previous != file) manager.openFile(previous, false)
    }

    internal fun scrollToBottom(view: TerminalView) {
        val editor = currentTerminalEditor(view) ?: return
        val scrolling = editor.scrollingModel

        scrolling.disableAnimation()
        try {
            scrolling.scrollVertically(Int.MAX_VALUE)
        } finally {
            scrolling.enableAnimation()
        }
    }

    internal fun isScrolledToBottom(editor: Editor): Boolean {
        val visible = editor.scrollingModel.visibleArea
        return isViewportAtBottom(
            visibleTop = visible.y,
            visibleHeight = visible.height,
            contentHeight = editor.contentComponent.height,
        )
    }

    internal fun currentTerminalEditor(view: TerminalView): Editor? {
        val dataContext = DataManager.getInstance().getDataContext(view.component)
        return with(TerminalDataContextUtils) { dataContext.terminalEditor }
    }

    /**
     * CLI 进程一结束就关掉它的标签页。
     *
     * 这里跑的是 claude / codex 本身，底下**没有 shell 兜着**。进程没了，标签页就成了
     * 一个不含任何进程的空壳：敲什么都没反应，也没有提示符接管，看起来就是卡死——
     * 而唯一的出路（回列表再点一次该会话，由 [discardIfTerminated] 重开）没人猜得到。
     * 与既有的「关标签页 = 结束会话」正好对称。
     *
     * 认 [AgentTerminalVirtualFile] 实例而不认 key：新建会话落盘后 [rebindKey] 会换 key，
     * 拿旧 key 到那时已经查不到东西；而虚拟文件实例是标签页的身份，全程不变。
     *
     * 关标签页会触发 [AgentTerminalFileEditor.dispose]，进而走到 [closeSession] 完成记账清理。
     *
     * 已知代价：CLI 启动即失败时（例如 claude 不在 PATH）标签页会一闪而过，来不及看报错。
     */
    private fun closeTabWhenTerminated(file: AgentTerminalVirtualFile) {
        file.watchPrompts(project)
        val view = file.terminalView
        val contribution = launchContributions[file.tabId]
        view.coroutineScope.launch {
            view.sessionState.first { it is TerminalViewSessionState.Terminated }
            contribution?.close()
            // 不能在这里直接关：本协程属于 view 的 scope，而关标签页会取消这个 scope
            ApplicationManager.getApplication().invokeLater {
                FileEditorManager.getInstance(project).closeFile(file)
            }
        }
    }

    /**
     * 丢弃已终止的终端，让本次点击重新起一个。
     *
     * 否则点击一个 CLI 已退出的会话，只会切到一个死掉的标签页，什么也不会发生。
     */
    private fun discardIfTerminated(key: String) {
        val view = views[key] ?: return
        if (view.sessionState.value !is TerminalViewSessionState.Terminated) return

        views.remove(key)
        files.remove(key)?.let { file ->
            FileEditorManager.getInstance(project).closeFile(file)
        }
        persistRestorableTabs()
        view.coroutineScope.cancel()
    }

    /**
     * 创建一个只属于编辑器的终端。
     *
     * 262 内部的 [TerminalToolWindowTabsManager.detachTab] 发生过二进制不兼容变更：
     * 262.8665 / 262.9437 返回 TerminalView，262.10315+ 返回 Unit。JVM 方法描述符包含返回类型，
     * 因此正常调用所生成的字节码不可能同时匹配两组 build。
     *
     * 用户明确要求同一个插件包支持整个 262，故这里按参数反射调用该公开方法：Java 反射查找不把
     * 返回类型作为条件，两组实现都会正确执行自己的完整 detach 生命周期。反射严格封装在此处，
     * 不探测实现类、不访问私有字段，也不增加旧 API 分支；返回值统一从稳定的 [TerminalToolWindowTab.view]
     * 获取。不能改用 shouldAddToToolWindow(false)：它是 Internal，且旧版会把 tab Content 持有到项目关闭。
     */
    private fun createView(
        agentType: AgentType,
        command: List<String>,
        tabTitle: String,
        tabId: String,
    ): TerminalView {
        val ideaMcp = ideaPlanFor(tabId).endpoint
        val ideaMcpGuidance = agentGuidanceFor(agentType, ideaMcp, tabId)
        val sessionGuidance = sessionGuidanceFor(tabId)
        val contribution = launchContributions[tabId]
        val manager = TerminalToolWindowTabsManager.getInstance(project)
        val tab =
            manager
                .createTabBuilder()
                .workingDirectory(projectPath())
                .shellCommand(command)
                .envVariables(
                    launchEnvironment(
                        agentType,
                        tabId,
                        ideaPlanFor(tabId).listing,
                        piReport = if (agentType.hasSessionReportChannel) PiReportEndpoint.current() else null,
                        ideaMcp = ideaMcp,
                        ideaMcpGuidance = ideaMcpGuidance,
                        sessionGuidance = sessionGuidance,
                    ) + contribution?.environment.orEmpty() + contribution?.codexTab?.clientEnvironment.orEmpty(),
                ).tabName(tabTitle)
                .requestFocus(false)
                .createTab()

        detachTabAcross262(manager, tab)
        // detach 只是把 Content 从工具窗口静默移走，没人再释放它；平台只在 view 的 scope 取消后
        // 异步到 EDT 上释放，退出 IDE 时排不上就被报成泄漏。挂到本服务下：标签关闭时平台照常释放
        // 并自动摘除，项目关闭时随本服务同步释放。
        Disposer.register(this, tab.content)
        return tab.view
    }

    private fun detachTabAcross262(
        manager: TerminalToolWindowTabsManager,
        tab: TerminalToolWindowTab,
    ) {
        try {
            TerminalToolWindowTabsManager::class.java
                .getMethod("detachTab", TerminalToolWindowTab::class.java)
                .invoke(manager, tab)
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException(
                "TerminalToolWindowTabsManager.detachTab 签名不兼容，请升级 imux 或报告此问题",
                e,
            )
        }
    }

    private fun projectPath(): String = project.basePath ?: System.getProperty("user.home")

    private fun newCommand(
        agentType: AgentType,
        sessionId: String?,
        initialPrompt: String?,
        tabId: String,
    ): List<String> {
        val ideaMcp = ideaPlanFor(tabId).endpoint
        val ideaMcpGuidance = agentGuidanceFor(agentType, ideaMcp, tabId)
        val sessionGuidance = sessionGuidanceFor(tabId)
        return launchCommand(
            resolveShell(
                System.getenv("SHELL"),
                isWindows = SystemInfo.isWindows,
                configuredShell = TerminalLocalOptions.getInstance().shellPath,
            ),
            agentType,
            ideaPlanFor(tabId).listing,
            resumeId = sessionId,
            piExtensions = piExtensionsFor(agentType, ideaMcp, sessionGuidance, tabId) + launchContributions[tabId]?.piExtensions.orEmpty(),
            ideaMcp = ideaMcp,
            ideaMcpGuidance = ideaMcpGuidance,
            initialPrompt = initialPrompt,
            pidFile = tabPidFileFor(tabId),
            additionalMcpServers = launchContributions[tabId]?.servers.orEmpty(),
            claudeSettings = launchContributions[tabId]?.claudeSettings,
            claudePluginDirs = launchContributions[tabId]?.claudePluginDirs.orEmpty(),
            newSession = true,
            codexTab = codexTab(tabId),
            sessionGuidance = sessionGuidance,
        )
    }

    private fun resumeCommand(
        agentType: AgentType,
        sessionId: String,
        tabId: String,
    ): List<String> {
        val ideaMcp = ideaPlanFor(tabId).endpoint
        val ideaMcpGuidance = agentGuidanceFor(agentType, ideaMcp, tabId)
        val sessionGuidance = sessionGuidanceFor(tabId)
        return launchCommand(
            resolveShell(
                System.getenv("SHELL"),
                isWindows = SystemInfo.isWindows,
                configuredShell = TerminalLocalOptions.getInstance().shellPath,
            ),
            agentType,
            ideaPlanFor(tabId).listing,
            resumeId = sessionId,
            piExtensions = piExtensionsFor(agentType, ideaMcp, sessionGuidance, tabId) + launchContributions[tabId]?.piExtensions.orEmpty(),
            ideaMcp = ideaMcp,
            ideaMcpGuidance = ideaMcpGuidance,
            pidFile = tabPidFileFor(tabId),
            additionalMcpServers = launchContributions[tabId]?.servers.orEmpty(),
            claudeSettings = launchContributions[tabId]?.claudeSettings,
            claudePluginDirs = launchContributions[tabId]?.claudePluginDirs.orEmpty(),
            codexTab = codexTab(tabId),
            sessionGuidance = sessionGuidance,
        )
    }

    /**
     * Windows 上让 shell 自报 pid 的文件路径；其它平台返回 null。
     *
     * macOS 与 Linux 靠 [launchEnvironment] 注入的 IMUX_TAB 认领，命令行一个字都不加；
     * Windows 读不到别的进程的环境变量，只能走这条通道，见
     * [com.github.izerui.imux.session.tabIdByParentChain]。
     *
     * **目录必须先建起来**，否则 PowerShell 的 `Set-Content` 会失败——而失败是静默的
     * （只表现为这个标签认不出会话漂移）。建不起来也不抛：返回 null 退回「不自报」，
     * 会话照常启动，代价只是这一个标签认不出漂移。
     */
    private fun tabPidFileFor(tabId: String): String? {
        if (!SystemInfo.isWindows) return null
        return runCatching {
            val dir = Files.createDirectories(imuxTabPidDir())
            tabPidFilePath(dir, tabId).toString()
        }.getOrElse {
            LOG.warn("建不了 pid 文件目录，本标签不做 pid 自报", it)
            null
        }
    }

    /** pi 的扩展都按能力独立降级：缺哪一个只少哪一项，不能拖垮整个会话。 */
    private fun piExtensionsFor(
        agentType: AgentType,
        ideaMcp: IdeaMcpEndpoint?,
        sessionGuidance: String?,
        tabId: String,
    ): List<java.nio.file.Path> {
        val ideaScript = if (agentType.mcpViaExtension && ideaMcp != null) piIdeaMcpScript() else null
        launchContributions[tabId]?.ideaEndpoint = ideaMcp?.takeIf { ideaEndpointRecorded(agentType, ideaScriptPresent = ideaScript != null) }
        if (!agentType.mcpViaExtension) return emptyList()
        return buildList {
            piReporterScript()?.let(::add)
            ideaScript?.let(::add)
            if (sessionGuidance != null) piSessionGuidanceScript()?.let(::add)
        }
    }

    /**
     * 可注入的 IDEA MCP 端点；仅关闭注入设置时返回 null，端口不可达时仍返回 endpoint。
     *
     * Imux 设置是唯一真相。端口探测只负责提示，不决定是否注入：IDE 启动早期服务可能
     * 尚未监听，若因此删掉启动参数，恢复出来的会话会永久缺少 IDEA 工具。
     */
    // 未安装启动扩展时直接在 EDT 建标签，不在界面线程读取工具清单。
    private fun ideaPlanFor(tabId: String): IdeaToolPlan = toolListings.getOrPut(tabId) {
        IdeaToolPlan(configuredIdeaMcpEndpoint(project, projectPath()), com.github.izerui.imux.model.McpToolListing.EVERY_TOOL)
    }

    /** 按这个标签实际挂上的工具拼引导词：IDEA MCP 看设置，其余由各附加功能在启动配置里声明。 */
    private fun agentGuidanceFor(agentType: AgentType, endpoint: IdeaMcpEndpoint?, tabId: String): String? =
        configuredAgentGuidance(
            ideaMcp = ideaMcpAttached(agentType, endpoint),
            capabilities = launchContributions[tabId]?.guidance.orEmpty(),
            listing = ideaPlanFor(tabId).listing,
        )

    /** 会话工作方式引导，加上这个标签的附加功能声明要带的那部分（如工具折叠要求命令说明按界面语言写）。 */
    private fun sessionGuidanceFor(tabId: String): String? =
        configuredSessionGuidance(launchContributions[tabId]?.guidance.orEmpty())

    private fun persistRestorableTabs() {
        if (pendingOpens.isNotEmpty()) return
        if (!restorationState.canPersist(projectClosing, project.isDisposed)) return
        ApplicationManager.getApplication().assertIsDispatchThread()

        // ConcurrentHashMap.values 没有视觉顺序；EditorWindow.fileList 按标签从左到右排列。
        val tabs =
            FileEditorManagerEx.getInstanceEx(project).windows
                .asSequence()
                .flatMap { it.fileList.asSequence() }
                .mapNotNull { it as? AgentTerminalVirtualFile }
                .filter { files[it.sessionKey] === it }
                .mapNotNull { file ->
                    val sessionId = file.sessionId ?: return@mapNotNull null
                    RestorableSessionTabs.Tab(
                        agentId = file.agentType.cli,
                        sessionId = sessionId,
                        title = file.tabTitle,
                    )
                }.toList()
        RestorableSessionTabs.getInstance(project).replace(tabs)
    }

    /**
     * 项目关闭时终结所有会话。这是唯一该杀进程的地方。
     *
     * 待实机验证：若 tabs manager 会兜底释放 scope，此处的显式 cancel 应改为无操作以免重复取消。
     */
    override fun dispose() {
        pendingOpens.values.forEach { it.cancel() }
        pendingOpens.clear()
        pendingSelections.clear()
        launchContributions.values.forEach { it.close() }
        launchContributions.clear()
        views.values.forEach { it.coroutineScope.cancel() }
        views.clear()
        files.clear()
    }

    /**
     * 终端的身份。
     *
     * 不用 pid：命令是 `shell -l -i -c "cli"`，CLI 是 shell 的子进程，
     * 而 shell 是否 exec 掉自己因 shell 与平台而异，pid 对不对得上没有保证。
     * 自己发一个 id 注入进去，读回来就是确定的。
     */
    private fun newTabId(): String = "imux-" + java.util.UUID.randomUUID()

    companion object {
        private const val RECENTLY_CLOSED_LIMIT = 64
        private val LOG = logger<TerminalHost>()

        fun getInstance(project: Project): TerminalHost = project.getService(TerminalHost::class.java)
    }
}

/**
 * 这个标签要不要记下 IDE 工具端点（会话信息据此显示 IDE 工具）。
 * 靠扩展脚本登记服务的智能体（Pi），脚本缺失就没接上，不能记；其余用启动参数直接带，有端点就记。
 */
internal fun ideaEndpointRecorded(agentType: AgentType, ideaScriptPresent: Boolean): Boolean =
    !agentType.mcpViaExtension || ideaScriptPresent

/**
 * 已打开的标签页里，标题落后于最新扫描结果的那些。
 *
 * 标题不是一次就位的：新建会话绑定的那一刻 CLI 往往还没起好标题，只能先用首条用户
 * 消息，而那常常是注入的系统内容（`# AGENTS.md instructions for …`）。等 CLI 事后
 * 生成了真正的标题，列表会随扫描更新，标签页也该跟上。
 *
 * 两种情况保持原样：查不到会话（新建会话尚未绑定，标签页还记在合成 key 下），
 * 以及新标题为空——那还不如留着旧的。
 */
internal fun staleTabTitles(
    current: Map<String, String>,
    latestTitleOf: (String) -> String?,
): Map<String, String> =
    current
        .mapNotNull { (key, title) ->
            val latest = latestTitleOf(key)
            if (latest.isNullOrEmpty() || latest == title) null else key to latest
        }.toMap()

internal fun isViewportAtBottom(
    visibleTop: Int,
    visibleHeight: Int,
    contentHeight: Int,
): Boolean = visibleTop.toLong() + visibleHeight >= contentHeight.toLong() - 1L

/**
 * 标签已在某个编辑器组（含独立窗口里的组）开着，就在那个组里 [select]；哪儿都没开着才 [open]。
 * 见 [TerminalHost.openSelected]：已开着的会话标签一旦交给 [open]，会被平台关闭再重开，进程随之结束。
 */
internal fun <W> selectOpenedTab(
    windows: List<W>,
    isOpenIn: (W) -> Boolean,
    select: (W) -> Unit,
    open: () -> Unit,
) {
    val window = windows.firstOrNull(isOpenIn)
    if (window != null) select(window) else open()
}

/**
 * 公开的打开请求不能指定位置。内部 FileEditorOpenOptions 在 263 多了一个构造参数，
 * 因此按运行时的 copy 参数保留默认值，只替换唯一的整数 index。接口变化时退回普通打开。
 */
internal fun openAtEnd(tabCount: Int, open: (java.lang.reflect.Method, Any) -> Unit): Boolean {
    return try {
        val type = Class.forName("com.intellij.openapi.fileEditor.impl.FileEditorOpenOptions")
        val defaults = type.getMethod("withRequestFocus").invoke(type.getConstructor().newInstance())
        val copy = type.methods.singleOrNull { it.name == "copy" } ?: return false
        if (copy.parameterTypes.count { it == Int::class.javaPrimitiveType } != 1) return false
        val args = copy.parameterTypes.mapIndexed { i, parameter ->
            if (parameter == Int::class.javaPrimitiveType) tabCount
            else type.getMethod("component${i + 1}").invoke(defaults)
        }
        val options = copy.invoke(defaults, *args.toTypedArray())
        if (type.getField("index").getInt(options) != tabCount) return false
        val method = FileEditorManagerEx::class.java.getMethod("openFile", VirtualFile::class.java, EditorWindow::class.java, type)
        open(method, options)
        true
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: LinkageError) {
        false
    }
}
