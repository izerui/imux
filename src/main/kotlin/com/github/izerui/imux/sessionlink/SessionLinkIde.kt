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
import com.github.izerui.imux.terminal.PromptSubmission
import com.github.izerui.imux.terminal.enqueuePrompt
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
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
 * 记录文件来自会话列表（[SessionMonitor]）；读文件放到 IO 线程；传话、结对和需求澄清共用 [enqueuePrompt]。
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
                val tabs = TerminalHost.getInstance(project).openTerminalFiles()
                val file = tabs.firstOrNull { it.tabId == target.tabId && (target.sessionId == null || it.tagKey == target.sessionId) }
                    ?: return@withContext LinkSubmit.OFFLINE
                if (file.terminalView.sessionState.value !is TerminalViewSessionState.Running) return@withContext LinkSubmit.OFFLINE
                val origin = tabs.firstOrNull { it.tabId == tabId } ?: return@withContext LinkSubmit.OFFLINE
                val sender = origin.tabTitle
                val senderId = origin.sessionId
                var delivered: LinkIdentity? = null
                val ticket = file.enqueuePrompt(project, sender, text, senderTabId = tabId) { outcome ->
                    if (outcome == PromptSubmission.SENT) {
                        delivered = updateSession(project, file.tagKey, file, assignment.change, assignment.initial)
                    }
                }
                when (ticket.result) {
                    null -> {
                        ticket.onDeliveryFailure { id, outcome ->
                            if (project.isDisposed) return@onDeliveryFailure
                            val unknown = outcome == PromptSubmission.UNKNOWN
                            // 回执只含插件生成的编号和结果，不把标题或原文当成新指令，也不再给回执发回执。
                            val original = TerminalHost.getInstance(project).openTerminalFiles()
                                .firstOrNull { it.tabId == tabId && it.sessionId == senderId }
                            if (original?.terminalView?.sessionState?.value is TerminalViewSessionState.Running) {
                                val report = ImuxBundle.message(if (unknown) "delivery.report.unknown" else "delivery.report.failed", id)
                                original.enqueuePrompt(project, "imux", "[imux] $report")
                            }
                            val warning = ImuxBundle.message(if (unknown) "delivery.unknown" else "delivery.failed", sender, target.title)
                            NotificationGroupManager.getInstance().getNotificationGroup("imux.terminal")
                                .createNotification(warning, NotificationType.WARNING)
                                .addAction(NotificationAction.createSimpleExpiring(ImuxBundle.message("clarify.result.copy")) {
                                    CopyPasteManager.getInstance().setContents(StringSelection(text))
                                }).notify(project)
                        }
                        LinkSubmit.Queued(ticket.messageId)
                    }
                    PromptSubmission.SENT -> LinkSubmit.Submitted(delivered ?: target.identity)
                    PromptSubmission.UNKNOWN -> LinkSubmit.Failed
                    else -> LinkSubmit.OFFLINE
                }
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
