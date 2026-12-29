package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.overview.report.transcriptFacts
import com.github.izerui.imux.progress.TurnProgressStore
import com.github.izerui.imux.session.SessionMetadata
import com.github.izerui.imux.session.SessionUpdate
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.terminal.SessionDecorations
import com.github.izerui.imux.terminal.submitSessionMessage
import com.github.izerui.imux.terminal.startNewSession
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path

/**
 * IDE 里的接法：标签、状态、进度在 EDT 上从 [TerminalHost]、[TurnProgressStore] 取快照；
 * 记录文件来自会话列表（[SessionMonitor]）；读文件放到 IO 线程；传话和手机桥接共用 [submitSessionMessage]。
 * 服务协程里没有模态上下文，EDT 一律带 `ModalityState.any()`，设置页开着也能及时回话（同 SessionMcpService）。
 */
internal fun ideSessionLinkTools(project: Project, tabId: String): SessionLinkTools {
    val edt = Dispatchers.EDT + ModalityState.any().asContextElement()
    fun openTabs(): List<LinkedTab> {
        if (project.isDisposed) return emptyList()
        val store = TurnProgressStore.getInstance(project)
        val model = SessionMonitor.getInstance(project).model
        val metadata = SessionMetadata.getInstance(project)
        return TerminalHost.getInstance(project).openTerminalFiles().map { file ->
            val snapshot = store.snapshot(file.sessionKey)
            val state = file.terminalView.sessionState.value
            LinkedTab(
                tabId = file.tabId,
                sessionId = file.sessionId ?: file.sessionKey.takeUnless { it.startsWith(PENDING_PREFIX) },
                agent = file.agentType,
                title = file.tabTitle,
                running = state is TerminalViewSessionState.Running,
                starting = state is TerminalViewSessionState.NotStarted,
                active = snapshot.active,
                waiting = snapshot.waiting,
                progress = snapshot.progress?.message,
                progressPercent = snapshot.progress?.percent,
                reportedAt = snapshot.reportedAt,
                transcript = model.sessionOf(file.sessionKey)?.filePath,
                tags = metadata[file.tagKey],
                taskTitle = metadata.taskTitle(file.tagKey),
                createdBy = metadata.createdBy(file.tagKey),
            )
        }
    }
    return SessionLinkTools(
        selfTabId = tabId,
        tabs = { withContext(edt) { openTabs() } },
        closeTab = { sessionId, handoffTo ->
            withContext(edt) {
                closeLinkedSession(openTabs(), tabId, sessionId, handoffTo) { target ->
                    val host = TerminalHost.getInstance(project)
                    val key = host.openTabsByTabId()[target] ?: return@closeLinkedSession false
                    host.closeTabBySessionKey(key)
                }
            }
        },
        transcriptOf = { id ->
            withContext(edt) {
                if (project.isDisposed) null
                else SessionMonitor.getInstance(project).model.sessionOf(id)?.let {
                    LinkRecord(LinkIdentity(it.id, it.agentType, it.title, SessionMetadata.getInstance(project)[id]), it.filePath)
                }
            }
        },
        editedFiles = { agent, file ->
            withContext(Dispatchers.IO) {
                if (!Files.isRegularFile(file)) emptyList()
                else transcriptFacts(agent, file, Files.size(file), project.basePath?.let(Path::of)).files.orEmpty()
            }
        },
        history = { agent, file, limit, ongoing -> withContext(Dispatchers.IO) { readLinkedHistory(agent, file, limit, ongoing) } },
        submit = { target, text, assignment ->
            withContext(edt) {
                if (project.isDisposed) return@withContext LinkSubmit.OFFLINE
                val file = TerminalHost.getInstance(project).openTerminalFiles().firstOrNull { it.tabId == target }
                    ?: return@withContext LinkSubmit.OFFLINE
                val view = file.terminalView
                if (view.sessionState.value !is TerminalViewSessionState.Running) return@withContext LinkSubmit.OFFLINE
                // 与写入在同一次 EDT 调度里看：重试的间隙里对方可能刚弹出确认框
                if (TurnProgressStore.getInstance(project).snapshot(file.sessionKey).waiting) return@withContext LinkSubmit.WAITING
                if (file.agentType.hasReviewMenu && reviewMenuOpen(screenTail(view))) return@withContext LinkSubmit.MENU_OPEN
                val key = submitSessionMessage(file, text) ?: return@withContext LinkSubmit.NOT_READY
                LinkSubmit.Submitted(updateSession(project, key, file, assignment.change, assignment.initial))
            }
        },
        saveText = { text -> withContext(Dispatchers.IO) { saveLinkedText(Path.of(checkNotNull(project.basePath)), text) } },
        openable = { ImuxSettings.getInstance().enabledAgentTypes },
        openTab = { agent, prompt, change, creator -> openLinkedTab(project, agent, prompt, change, creator) },
        edit = { id, change ->
            withContext(edt) {
                if (project.isDisposed) return@withContext null
                val file = TerminalHost.getInstance(project).openTerminalFiles()
                    .firstOrNull { it.tabId == id || it.sessionId == id || (it.sessionKey == id && !id.startsWith(PENDING_PREFIX)) }
                if (file != null) return@withContext updateSession(project, file.tagKey, file, change)
                val session = SessionMonitor.getInstance(project).model.sessionOf(id) ?: return@withContext null
                val metadata = SessionMetadata.getInstance(project)
                metadata.update(id, change)
                SessionDecorations.changed()
                LinkIdentity(id, session.agentType, change.title ?: session.title, metadata[id])
            }
        },
        message = { key, args -> ImuxBundle.message(key, *args.toTypedArray()) },
    )
}

private fun updateSession(
    project: Project, key: String, file: AgentTerminalVirtualFile, change: SessionUpdate, firstLine: String? = null,
): LinkIdentity {
    val metadata = SessionMetadata.getInstance(project)
    val title = if (firstLine != null) {
        val previous = SessionMonitor.getInstance(project).model.sessionOf(key)?.title
        metadata.receiveTask(key, change, previous, firstLine)
    } else {
        metadata.update(key, change)
        change.title ?: file.tabTitle
    }
    val current = file.tagKey == key
    val renamed = current && file.tabTitle != title
    if (renamed) TerminalHost.getInstance(project).updateTabTitle(file, title)
    if (renamed || change.tags != null || change.title != null) SessionDecorations.changed()
    val address = if (key.startsWith(PENDING_PREFIX)) file.tabId else key
    return LinkIdentity(address, file.agentType, title, metadata[key])
}

/**
 * 开新标签并切过去（终端要显示出来才启动，只在后台打开它不会跑，见 [TerminalHost.restoreTabs]），走与「新建会话」「交接到…」同一条路。
 * 这里用不带 any() 的 EDT：开着对话框时不在它背后换标签，等不到就如实回「没去开」。
 */
private suspend fun openLinkedTab(
    project: Project, agent: com.github.izerui.imux.model.AgentType, prompt: String?, change: SessionUpdate,
    creator: String,
): LinkOpen {
    val settled = CompletableDeferred<String?>()
    // 在 EDT 上置位：超时取消与刚好轮到它执行撞在一起时，以有没有真的去开为准。
    val started = java.util.concurrent.atomic.AtomicBoolean()
    withTimeoutOrNull(OPEN_WAIT_MILLIS) {
        withContext(Dispatchers.EDT) {
            if (project.isDisposed) {
                settled.complete(null)
            } else {
                started.set(true)
                startNewSession(project, agent, prompt, change.title ?: ImuxBundle.message("action.new.session.text")) { file ->
                    if (file != null) {
                        val creatorId = TerminalHost.getInstance(project).openTerminalFiles()
                            .firstOrNull { it.tabId == creator }?.sessionId ?: creator
                        SessionMetadata.getInstance(project).recordCreator(file.tagKey, creatorId)
                        updateSession(project, file.tagKey, file, change)
                    }
                    settled.complete(file?.tabId)
                }
            }
        }
    }
    if (!started.get() && !settled.isCompleted) return LinkOpen.Busy
    val tabId = withTimeoutOrNull(OPEN_WAIT_MILLIS) { settled.await() }
    return when {
        tabId != null -> LinkOpen.Opened(tabId)
        settled.isCompleted -> LinkOpen.Failed
        else -> LinkOpen.Preparing
    }
}

/** 等 IDE 空出来、等标签开出来各最多这么久（准备工具时要查 CLI 版本，偶尔要几秒）；加起来仍在各家工具调用的超时之内。 */
private const val OPEN_WAIT_MILLIS = 15_000L

/** 新建会话落盘前 imux 记账用的临时编号前缀，不是 CLI 的会话编号，不能交给模型（见 AgentTerminalVirtualFile.sessionKey）。 */
private const val PENDING_PREFIX = "pending-"

/** 终端当前屏幕最后几十行的文字（备用屏幕整屏），只用来认菜单底栏，不需要精确到可见区域。 */
private fun screenTail(view: com.intellij.terminal.frontend.view.TerminalView): String {
    val models = view.outputModels
    val model = models.active.value
    if (model === models.alternative) return model.getText(model.startOffset, model.endOffset).toString()
    val start = model.getStartOfLine(model.firstLineIndex + (model.lineCount - SCREEN_TAIL_LINES).coerceAtLeast(0).toLong())
    return model.getText(start, model.endOffset).toString()
}

private const val SCREEN_TAIL_LINES = 40
