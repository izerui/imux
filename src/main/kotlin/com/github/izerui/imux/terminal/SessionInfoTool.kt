package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.launch.readIdeaToolCatalog
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.SessionUsage
import com.github.izerui.imux.session.reading
import com.github.izerui.imux.session.CacheLedgers
import com.github.izerui.imux.session.readSessionUsage
import com.github.izerui.imux.session.projectGitBranch
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.nio.file.Path
import javax.swing.JComponent

internal class SessionInfoTool(
    private val project: Project,
    private val file: AgentTerminalVirtualFile,
    private val parent: Disposable,
    private val buttonStrip: () -> JComponent?,
) : SessionTool {
    override fun state() = ToolState(AllIcons.General.ShowInfos, msg("session.info.title"), msg("session.info.runtime"))

    override fun perform(anchor: JComponent) {
        val key = file.sessionKey
        val monitor = SessionMonitor.getInstance(project)
        val host = TerminalHost.getInstance(project)
        lateinit var panel: SessionInfoPanel
        lateinit var popup: JBPopup
        var job: Job? = null
        val snapshot = SessionInfoSnapshot()
        var ideaTools: Map<String, String>? = null
        val coordinator = monitor.peerCoordinator
        val projectPath = project.basePath?.let { runCatching { Path.of(it) }.getOrNull() }
        // 终端还活着才能往里发命令：未启动、已退出都按不可用处理，按钮置灰。
        fun terminalRunning() = file.terminalView.sessionState.value is TerminalViewSessionState.Running

        fun transcript(): Path? =
            monitor.model.sessionOf(key)?.takeIf { it.agentType == file.agentType }?.filePath

        fun render(usage: SessionUsage, branch: String? = null) {
            val number = NumberFormat.getIntegerInstance()
            val pi = file.piCapabilitiesFor(key)
            val pairTarget = coordinator.status(key)?.targetAgentType?.displayName
            val reviewer = coordinator.scheduledReview(key)?.displayName
            val phone = SessionDecorations.phoneConnected(project, file.tabId)
            val statuses = listOfNotNull(
                InfoStatus(AgentIcons.pair, msg("action.peer.group.text"), pairTarget ?: msg("session.info.pairOff"), pairTarget != null),
                InfoStatus(AgentIcons.review, msg("action.peer.once.hint"), reviewer ?: msg("session.info.unscheduled"), reviewer != null),
                InfoStatus(AgentIcons.phone, msg("bridge.tool.title"), msg(if (phone) "session.info.bound" else "session.info.unbound"), phone),
                injectionStatusRow(file.agentType, file.tabId),
            )
            val services = host.configuredServerNames(file.tabId).map { name ->
                val description = host.serverLabelKey(file.tabId, name)?.let(::msg)
                    ?: if (name == "idea") "JetBrains IDE" else ""
                // 主对话与子代理分开记，显示只写合计「调用 N 次」。
                val main = usage.mcpCalls?.let { it[name] ?: 0 }
                val sub = usage.subagentMcpCalls[name] ?: 0
                val calls = main?.let { ImuxBundle.message("session.info.mcpCalls", it + sub) }
                InfoRow(name, description, calls ?: msg("session.info.configured"), calls = main?.let { InfoCalls(it, sub) })
            } + host.unavailableTools(file.tabId).map {
                InfoRow(msg(it), msg("terminal.tools.retry"), msg("terminal.tools.unavailable"), failed = true)
            }
            val catalogs = host.toolCatalogs(file.tabId) + (ideaTools?.let { mapOf("idea" to it.keys.toList()) } ?: emptyMap())
            val descriptions = host.toolDescriptions(file.tabId) + ideaTools.orEmpty().filterValues { it.isNotBlank() }
                .mapKeys { "mcp__idea__${it.key}" }
            val sections = sessionInfoPages(file.agentType, usage, pi, services, catalogs, descriptions)
            // 占比优先用 CLI 自己报的（Pi）；没报时拿「最近一次请求 ÷ 上下文窗口」算（Claude Code、Codex），直接显示数字。
            val reading = usage.reading(file.agentType).withReport(pi)
            val context = contextLabel(reading.fraction, reading.used, reading.estimated) ?: msg("session.info.usagePending")
            val header = InfoHeader(
                cwd = project.basePath ?: System.getProperty("user.home"),
                branch = branch,
                model = usage.model,
                tokens = usage.total?.let(number::format) ?: msg("session.info.usagePending"),
                context = context,
                contextFraction = reading.fraction,
                lastRequest = reading.used?.let(number::format),
                window = reading.window?.let { (if (reading.estimated) "≈" else "") + number.format(it) },
                windowSource = reading.source,
                statuses = statuses,
                compactable = file.agentType.hasCompactCommand && terminalRunning(),
                cache = usage.cache,
                sessionHit = usage.sessionCacheHit,
            )
            panel.display(header, sections)
        }

        fun refreshView() {
            if (popup.isDisposed) return
            if (file.sessionKey != key) {
                popup.cancel(); return
            }
            panel.updateTitle(file.tabTitle)
            render(snapshot.usage, snapshot.branch)
            if (snapshot.readFailed) panel.readFailed()
        }

        /**
         * 「压缩上下文」：往会话终端发 `/compact`（有这条命令的家才发，见 [com.github.izerui.imux.model.AgentType.hasCompactCommand]；
         * Claude Code、Codex、Pi 都有）。
         * 与手机、先聊再做发消息走同一条路（括号粘贴后回车）；正在执行一轮时排队还是拒绝由 CLI 自己决定并在终端里提示。
         * 发出后关掉弹窗，让用户直接看到终端里的压缩过程；没发出去（终端已退出、括号粘贴未开启）返回 false，由面板在底栏说明。
         */
        fun compact(): Boolean {
            if (popup.isDisposed || file.sessionKey != key || !sendCompact(file)) return false
            popup.cancel()
            return true
        }

        fun reload() {
            if (popup.isDisposed) return
            job?.cancel()
            if (file.sessionKey != key) {
                popup.cancel(); return
            }
            val transcript = transcript()
            val selection = file.piCapabilitiesFor(key)?.branch
            val modelEnv = file.modelEnvironmentFor(key)
            val endpoint = host.sessionIdeaEndpoint(file.tabId)
            panel.reading()
            job = file.terminalView.coroutineScope.launch(Dispatchers.IO) {
                val catalog = endpoint?.let { kotlinx.coroutines.runInterruptible { readIdeaToolCatalog(it) } }
                val branch = projectPath?.let(::projectGitBranch)
                val usage = try {
                    if (transcript == null) SessionUsage()
                    else {
                        val ledger = CacheLedgers.read(file.agentType, transcript)
                        readSessionUsage(file.agentType, transcript, selection, modelEnv) { ensureActive() }.copy(
                            cache = ledger?.estimate?.withKeepalive(keepaliveWarmedAt(project, file)),
                            sessionCacheHit = ledger?.sessionHit,
                        )
                    }
                } catch (_: java.io.IOException) {
                    null
                }
                withContext(Dispatchers.EDT) {
                    if (!popup.isDisposed) {
                        when {
                            file.sessionKey != key -> popup.cancel()
                            else -> {
                                ideaTools = catalog.takeIf { host.sessionIdeaEndpoint(file.tabId) == endpoint }
                                snapshot.update(usage, branch)
                                refreshView()
                            }
                        }
                    }
                }
            }
        }

        val contentLifetime = Disposer.newDisposable()
        panel = SessionInfoPanel(
            file.tabTitle,
            "${file.agentType.displayName} · ${project.name}",
            file.agentType,
            ::reload,
            { popup.cancel() },
            ::compact)
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(panel, panel.preferredFocus)
            .setRequestFocus(true).setResizable(true).createPopup()
        Disposer.register(parent, popup)
        Disposer.register(popup, contentLifetime)
        Disposer.register(popup, Disposable { job?.cancel() })
        project.messageBus.connect(popup)
            .subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.oldFile === file && event.newFile !== file) popup.cancel()
                }
            })
        host.addSessionKeyMigratedListener(contentLifetime) { oldKey, _ ->
            if (oldKey == key) popup.cancel()
        }
        render(SessionUsage())
        val strip = buttonStrip() ?: anchor
        val offset =
            java.awt.Point(strip.width - panel.preferredSize.width, strip.height + com.intellij.util.ui.JBUI.scale(4))
        popup.show(com.intellij.ui.awt.RelativePoint(strip, offset))
        reload()
    }

    private fun msg(key: String) = ImuxBundle.message(key)
}

/** 三个 CLI 共用的上下文压缩命令。 */
internal const val COMPACT_COMMAND = "/compact"

/**
 * 往会话终端发 `/compact` 并回车；会话信息弹窗和图标组小表后面的按钮都走这里。
 * 没有这条命令的家、终端没在运行、括号粘贴还没开（刚启动）时不发，返回 false，由调用处如实说明没发出去。
 */
internal fun sendCompact(file: AgentTerminalVirtualFile): Boolean {
    if (!file.agentType.hasCompactCommand) return false
    if (file.terminalView.sessionState.value !is TerminalViewSessionState.Running) return false
    return submitPromptText(file.terminalView.createSendTextBuilder(), COMPACT_COMMAND)
}

/**
 * 启动注入的状态（只有靠注入接进来的家有，现在是 freehand）：四项都生效时亮起；有没生效的写出是哪几项；没读到结果时说明可能的原因。
 * 注入失效只少那一项、会话照常运行，所以这里是提示而不是报错。
 */
internal fun injectionStatusRow(agent: com.github.izerui.imux.model.AgentType, tabId: String): InfoStatus? {
    val status = com.github.izerui.imux.launch.AgentLaunchFormat.forAgent(agent).injectionStatus(tabId) ?: return null
    fun msg(key: String, vararg args: Any) = ImuxBundle.message(key, *args)
    val value = when {
        !status.loaded -> msg("session.info.injection.missing")
        status.failed.isEmpty() -> msg("session.info.injection.ok")
        else -> msg("session.info.injection.partial", status.failed.joinToString("、") { step -> msg("session.info.injection.step.$step") })
    }
    return InfoStatus(com.intellij.icons.AllIcons.Nodes.Plugin, msg("session.info.injection"), value, status.ok)
}
