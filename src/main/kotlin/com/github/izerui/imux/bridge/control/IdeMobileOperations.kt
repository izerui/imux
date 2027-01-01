package com.github.izerui.imux.bridge.control

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.BindingService
import com.github.izerui.imux.bridge.SessionTitles
import com.github.izerui.imux.bridge.TerminalBridgeService
import com.github.izerui.imux.bridge.control.MobileOperations.Result
import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.BindingRegistry
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.bridge.core.SessionTarget
import com.github.izerui.imux.bridge.terminal.bindingSessionAvailable
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.progress.TurnProgressStore
import com.github.izerui.imux.session.PromptCacheEstimate
import com.github.izerui.imux.session.blocksResume
import com.github.izerui.imux.session.projectGitBranch
import com.github.izerui.imux.session.readPromptCacheEstimate
import com.github.izerui.imux.session.readSessionUsage
import com.github.izerui.imux.session.reading
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.terminal.keepaliveWarmedAt
import com.github.izerui.imux.terminal.promptCacheBar
import com.github.izerui.imux.terminal.startNewSession
import com.github.izerui.imux.terminal.withKeepalive
import com.intellij.ide.RecentProjectListActionProvider
import com.intellij.ide.ReopenProjectAction
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class IdeMobileOperations(private val bindings: BindingRegistry) : MobileOperations {
    private val readEdt = Dispatchers.EDT + ModalityState.any().asContextElement()
    private val closeLock = Mutex()
    private val date = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    private val agents get() = ImuxSettings.getInstance().enabledAgentTypes

    override suspend fun online(binding: Binding) = withContext(readEdt) {
        bindingSessionAvailable(binding) && projects().any { it.basePath == binding.target.projectPath }
    }

    override suspend fun activeTurn(binding: Binding) = withContext(readEdt) {
        val project = projects().find { it.basePath == binding.target.projectPath } ?: return@withContext null
        val key = TerminalHost.getInstance(project).openTabsByTabId()[binding.target.tabId] ?: return@withContext null
        TurnProgressStore.getInstance(project).activeGeneration(key)
    }

    private fun projects() = ProjectManager.getInstance().openProjects.filter {
        it.isOpen && !it.isDisposed && it.isInitialized && it.basePath != null &&
            TrustedProjects.isProjectTrusted(it) && !TerminalBridgeService.getInstance(it).isClosing()
    }

    private fun recent(): Map<String, String> {
        val open = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath }.toSet()
        return RecentProjectListActionProvider.getInstance().getActions(false, false, false)
            .filterIsInstance<ReopenProjectAction>().filter { it.projectPath !in open }
            .associate { it.projectPath to (it.projectName ?: it.projectPath.substringAfterLast('/')).menuLine() }
    }

    private fun target(path: String, file: AgentTerminalVirtualFile) =
        SessionTarget(path, file.tabId, file.agentType, file.sessionId)

    private fun projectData(project: Project, robot: RobotId? = null, historyLimit: Int = 0): MobileProject {
        val path = checkNotNull(project.basePath)
        val store = TurnProgressStore.getInstance(project)
        val monitor = SessionMonitor.getInstance(project)
        val files = TerminalHost.getInstance(project).openTerminalFiles()
        val tabs = files.map { file ->
            val progress = store.snapshot(file.sessionKey)
            val status = when {
                progress.waiting -> ImuxBundle.message("progress.waiting")
                progress.active -> ImuxBundle.message("progress.running")
                else -> ImuxBundle.message("bridge.action.robot.idle")
            }
            val action = progress.progress?.takeIf { progress.active }?.let { " ${it.percent}% ${it.message.menuLine(90)}" }.orEmpty()
            MobileTab(target(path, file), SessionTitles.of(project, file).menuLine(), status + action,
                file.terminalView.sessionState.value is TerminalViewSessionState.Running,
                store.activeGeneration(file.sessionKey), bindings.bindingForTab(file.tabId))
        }
        val runningIds = tabs.filter { it.running }.mapNotNull { it.target.sessionId }.toSet()
        val enabled = agents
        // Restored but never displayed tabs are resumable. openResume selects the existing tab.
        val bound = bindings.snapshot().filter { it.target.projectPath == path }.toSet()
        // 当前绑定的离线会话有独立的恢复入口，不再作为切换目标展示。
        val occupied = bound.mapNotNull { it.target.sessionId }.toSet()
        val history = monitor.model.recentSessions(historyLimit) {
            it.agentType in enabled && it.id !in runningIds && it.id !in occupied && !monitor.runtime[it.id].blocksResume()
        }.map {
            MobileHistory(it.id, it.agentType, "${it.agentType.displayName} · ${it.title.menuLine()}\n   ${date.format(it.lastActiveAt)}")
        }
        val impact = CloseImpact(tabs.associate { it.target to it.turn }, bound,
            bound.all { it.target.sessionId?.let(monitor.model::hasSession) == true })
        val mine = bound.find { it.robotId == robot }?.target
        val canRestore = mine?.sessionId?.let { id ->
            mine.agentType in enabled && monitor.model.hasSession(id) && !monitor.runtime[id].blocksResume()
        } == true
        return MobileProject(path, project.name.menuLine(), tabs, history, enabled, impact, canRestore)
    }

    override suspend fun snapshot(binding: Binding?, action: Choice): MobileContext {
        val context = withContext(readEdt) {
            val all = projects()
            val open = if (action is Choice.Page) all.map { project ->
                // 列表多读一行判断是否有下一页。已连接首页只需知道是否有可切换的历史。
                val limit = when (action.screen) {
                    Screen.HOME -> if (binding != null) 1 else if (all.size == 1) action.offset + 5 else 0
                    Screen.PROJECT -> if (project.basePath == action.path) 1 else 0
                    Screen.SESSIONS -> when {
                        project.basePath == action.path -> action.offset + 6
                        binding != null -> 1
                        else -> 0
                    }
                    Screen.HISTORY -> if (project.basePath == action.path) action.offset + 6 else 0
                    else -> 0
                }
                projectData(project, binding?.robotId, limit)
            } else emptyList()
            val labels = distinctProjectLabels(open.associate { it.path to it.label })
            MobileContext(open.map { it.copy(label = labels.getValue(it.path)) }, emptyMap(), binding,
                binding?.let { "${SessionTitles.projectName(it)} · ${it.target.agentType.displayName} · ${SessionTitles.of(it)}".menuLine(100) }.orEmpty())
        }
        if (action !is Choice.Page) return context
        if (action.screen != Screen.DETAILS) {
            if (action.screen == Screen.HISTORY || action.screen == Screen.HOME && context.project != null) return context
            val recent = withContext(readEdt) { recent() }
            return withContext(Dispatchers.IO) {
                context.copy(recent = distinctProjectLabels(recent.filterKeys { Files.isDirectory(Path.of(it)) }))
            }
        }
        val tab = context.tab ?: return context
        val target = tab.target
        val (record, peer, warmedAt) = withContext(readEdt) {
            val project = projects().first { it.basePath == target.projectPath }
            val monitor = SessionMonitor.getInstance(project)
            val file = TerminalHost.getInstance(project).openTerminalFiles().first { it.tabId == target.tabId }
            Triple(
                monitor.model.sessionOf(file.sessionKey),
                monitor.peerCoordinator.status(file.sessionKey)?.targetAgentType,
                keepaliveWarmedAt(project, file),
            )
        }
        val extra = withContext(Dispatchers.IO) {
            val usage = try {
                record?.let { readSessionUsage(it.agentType, it.filePath) {} }
            } catch (_: IOException) {
                null
            }
            listOfNotNull(
                projectGitBranch(Path.of(target.projectPath))?.let { "Git · ${it.menuLine()}" },
                usage?.model?.let { "${ImuxBundle.message("session.info.model")} · ${it.menuLine()}" },
                usage?.reading(target.agentType)?.fraction?.let { "${ImuxBundle.message("session.info.context")} · ${(it * 100).toInt()}%" },
                mobileCacheStatus(record?.let { readPromptCacheEstimate(it.agentType, it.filePath) }, warmedAt),
                peer?.let { "${ImuxBundle.message("action.peer.group.text")} · ${it.displayName}" },
            ).joinToString("\n")
        }
        return context.copy(projects = context.projects.map { p ->
            if (p !== context.project) p else p.copy(tabs = p.tabs.map { if (it === tab) it.copy(details = extra) else it })
        })
    }

    override suspend fun execute(
        id: RobotId, expected: Binding?, command: MobileCommand, current: () -> Boolean,
    ): Result = withTimeoutOrNull(45_000) {
        when (command) {
            is MobileCommand.Open -> {
                val path = Path.of(command.path)
                if (!withContext(Dispatchers.IO) { Files.isDirectory(path) } ||
                    !withContext(Dispatchers.EDT) { current() && command.path in recent() }) return@withTimeoutOrNull Result.FAILED
                val project = ProjectManagerEx.getInstanceEx().openProjectAsync(path, OpenProjectTask.build().withForceOpenInNewFrame(true))
                if (project != null && withContext(readEdt) { project in projects() }) Result.PROJECTS else Result.FAILED
            }
            is MobileCommand.Close -> closeLock.withLock {
                withContext(Dispatchers.EDT) {
                    val open = projects()
                    val project = open.find { it.basePath == command.path } ?: return@withContext Result.FAILED
                    when {
                        open.size < 2 -> Result.LAST_PROJECT
                        !current() || !command.impact.recoverable || projectData(project).impact != command.impact -> Result.FAILED
                        ProjectManager.getInstance().closeAndDispose(project) -> Result.PROJECTS
                        else -> Result.FAILED
                    }
                }
            }
            MobileCommand.Disconnect -> withContext(readEdt) {
                if (expected != null && current() && BindingService.release(expected, SessionTitles.of(expected))) Result.CONNECTED
                else Result.FAILED
            }
            is MobileCommand.Connect -> connect(id, expected, command, current)
            is MobileCommand.Launch -> launch(id, expected, command, current)
            is MobileCommand.Stop -> error("Stop uses the router's terminal submission lock")
        }
    } ?: Result.TIMEOUT

    private suspend fun connect(id: RobotId, expected: Binding?, command: MobileCommand.Connect, current: () -> Boolean) =
        withContext(readEdt) {
            val target = command.target
            val project = projects().find { it.basePath == target.projectPath } ?: return@withContext Result.FAILED
            val file = TerminalHost.getInstance(project).openTerminalFiles().find { it.tabId == target.tabId }
                ?: return@withContext Result.FAILED
            if (target(target.projectPath, file) != target || file.terminalView.sessionState.value !is TerminalViewSessionState.Running ||
                !current()) return@withContext Result.FAILED
            val bound = BindingService.bind(project, id, target, SessionTitles.of(project, file), expected, command.occupant)
            if (bound != null) Result.CONNECTED else Result.FAILED
        }

    private suspend fun launch(id: RobotId, expected: Binding?, command: MobileCommand.Launch, current: () -> Boolean): Result {
        val project = withContext(readEdt) { projects().first { it.basePath == command.path } }
        val host = TerminalHost.getInstance(project)
        val monitor = SessionMonitor.getInstance(project)
        val record = command.resume?.let { key -> withContext(readEdt) { monitor.model.sessionOf(key) } }
        if (command.resume != null && (record == null || record.agentType != command.agent ||
                !withContext(Dispatchers.IO) { Files.isRegularFile(record.filePath) })) return Result.FAILED
        val opened = CompletableDeferred<AgentTerminalVirtualFile?>()
        val listener = Disposer.newDisposable()
        val file = try {
            withContext(Dispatchers.EDT) {
                if (!current() || project !in projects() || command.agent !in agents) opened.complete(null)
                else if (record == null) {
                    startNewSession(project, command.agent) { opened.complete(it) }
                } else if (monitor.runtime[record.id].blocksResume() || monitor.model.sessionOf(record.id)?.filePath != record.filePath ||
                    bindings.snapshot().any { it.robotId != id && it.target.projectPath == command.path && it.target.sessionId == record.id }) {
                    opened.complete(null)
                } else {
                    fun capture() {
                        host.openTerminalFiles().find { it.sessionId == record.id && it.agentType == record.agentType }
                            ?.let { opened.complete(it) }
                    }
                    host.addSessionsChangedListener(listener) { capture() }
                    host.openResume(record.agentType, record.id, record.title)
                    host.startWatchingTurn(record.id, record.agentType, record.filePath)
                    capture()
                }
            }
            opened.await()
        } finally {
            withContext(NonCancellable + readEdt) { Disposer.dispose(listener) }
        } ?: return Result.FAILED
        val state = file.terminalView.sessionState.first { it !is TerminalViewSessionState.NotStarted }
        if (state !is TerminalViewSessionState.Running) return Result.FAILED
        val target = withContext(readEdt) { target(command.path, file) }
        if (record != null && target.sessionId != record.id) return Result.FAILED
        if (expected != null && bindings.bindingOf(id) == expected.copy(target = target) &&
            expected.target.sessionId == target.sessionId && expected.target.projectPath == target.projectPath) {
            return Result.CONNECTED
        }
        return connect(id, expected, MobileCommand.Connect(target, null), current)
    }
}

internal fun mobileCacheStatus(estimate: PromptCacheEstimate?, warmedAt: Instant?, now: Instant = Instant.now()): String? =
    estimate?.let { promptCacheBar(it.withKeepalive(warmedAt), now).tooltip }

internal fun distinctProjectLabels(names: Map<String, String>): Map<String, String> {
    val duplicates = names.values.groupingBy { it }.eachCount()
    return names.mapValues { (path, name) ->
        if (duplicates[name] == 1) name else {
            val parts = path.split('/')
            val other = names.filter { it.key != path && it.value == name }.keys
            val suffix = (1..parts.size).map { parts.takeLast(it).joinToString("/") }
                .firstOrNull { candidate -> other.none { it.endsWith("/$candidate") } }
            "$name · ${suffix ?: path}"
        }
    }
}
