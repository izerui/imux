package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.overview.report.transcriptFacts
import com.github.izerui.imux.progress.TurnProgressStore
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.terminal.submitPromptText
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/** 同一对会话之间的发送频率在整个工程里共用一份：每个标签各建一份工具，各记各的就拦不住来回空转。 */
private val projectRateLimits = java.util.WeakHashMap<Project, LinkRateLimit>()

private fun rateLimitOf(project: Project): LinkRateLimit = synchronized(projectRateLimits) {
    projectRateLimits.getOrPut(project) { LinkRateLimit() }
}

/**
 * IDE 里的接法：标签、状态、进度在 EDT 上从 [TerminalHost]、[TurnProgressStore] 取快照；
 * 记录文件来自会话列表（[SessionMonitor]）；读文件放到 IO 线程；送文字与手机桥接同一种写法（[submitPromptText]）。
 * 服务协程里没有模态上下文，EDT 一律带 `ModalityState.any()`，设置页开着也能及时回话（同 SessionMcpService）。
 */
internal fun ideSessionLinkTools(project: Project, tabId: String): SessionLinkTools {
    val edt = Dispatchers.EDT + ModalityState.any().asContextElement()
    return SessionLinkTools(
        selfTabId = tabId,
        tabs = {
            withContext(edt) {
                if (project.isDisposed) return@withContext emptyList()
                val store = TurnProgressStore.getInstance(project)
                val model = SessionMonitor.getInstance(project).model
                TerminalHost.getInstance(project).openTerminalFiles().map { file ->
                    val snapshot = store.snapshot(file.sessionKey)
                    LinkedTab(
                        tabId = file.tabId,
                        sessionId = file.sessionId ?: file.sessionKey.takeUnless { it.startsWith(PENDING_PREFIX) },
                        agent = file.agentType,
                        title = file.tabTitle,
                        running = file.terminalView.sessionState.value is TerminalViewSessionState.Running,
                        active = snapshot.active,
                        waiting = snapshot.waiting,
                        progress = snapshot.progress?.message,
                        progressPercent = snapshot.progress?.percent,
                        reportedAt = snapshot.reportedAt,
                        transcript = model.sessionOf(file.sessionKey)?.filePath,
                    )
                }
            }
        },
        transcriptOf = { id ->
            withContext(edt) {
                if (project.isDisposed) null
                else SessionMonitor.getInstance(project).model.sessionOf(id)?.let { it.agentType to it.filePath }
            }
        },
        editedFiles = { agent, file ->
            withContext(Dispatchers.IO) {
                if (!Files.isRegularFile(file)) emptyList()
                else transcriptFacts(agent, file, Files.size(file), project.basePath?.let(Path::of)).files.orEmpty()
            }
        },
        history = { agent, file, limit, ongoing -> withContext(Dispatchers.IO) { readLinkedHistory(agent, file, limit, ongoing) } },
        submit = { target, text ->
            withContext(edt) {
                if (project.isDisposed) return@withContext LinkSubmit.OFFLINE
                val file = TerminalHost.getInstance(project).openTerminalFiles().firstOrNull { it.tabId == target }
                    ?: return@withContext LinkSubmit.OFFLINE
                val view = file.terminalView
                if (view.sessionState.value !is TerminalViewSessionState.Running) return@withContext LinkSubmit.OFFLINE
                // 与写入在同一次 EDT 调度里看：重试的间隙里对方可能刚弹出确认框
                if (TurnProgressStore.getInstance(project).snapshot(file.sessionKey).waiting) return@withContext LinkSubmit.WAITING
                if (file.agentType.hasReviewMenu && reviewMenuOpen(screenTail(view))) return@withContext LinkSubmit.MENU_OPEN
                if (submitPromptText(view.createSendTextBuilder(), text)) LinkSubmit.SUBMITTED else LinkSubmit.NOT_READY
            }
        },
        message = { key, args -> ImuxBundle.message(key, *args.toTypedArray()) },
        rateLimit = rateLimitOf(project),
    )
}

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
