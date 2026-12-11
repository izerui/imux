package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.SessionUsage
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
            val statuses = listOf(
                InfoStatus(AgentIcons.pair, msg("action.peer.group.text"), pairTarget ?: msg("session.info.pairOff"), pairTarget != null),
                InfoStatus(AgentIcons.review, msg("action.peer.once.hint"), reviewer ?: msg("session.info.unscheduled"), reviewer != null),
                InfoStatus(AgentIcons.phone, msg("bridge.tool.title"), msg(if (phone) "session.info.bound" else "session.info.unbound"), phone),
            )
            val services = host.configuredServerNames(file.tabId).map { name ->
                val description = host.serverLabelKey(file.tabId, name)?.let(::msg)
                    ?: if (name == "idea") "JetBrains IDE" else ""
                // 子代理调用过才分开写「主对话 N 次 · 子代理 M 次」，没有时仍只写「调用 N 次」。
                val main = usage.mcpCalls?.let { it[name] ?: 0 }
                val sub = usage.subagentMcpCalls[name] ?: 0
                val calls = main?.let {
                    if (sub > 0) ImuxBundle.message("session.info.mcpCallsSplit", it, sub)
                    else ImuxBundle.message("session.info.mcpCalls", it)
                }
                InfoRow(name, description, calls ?: msg("session.info.configured"), calls = main?.let { InfoCalls(it, sub) })
            } + host.unavailableTools(file.tabId).map {
                InfoRow(msg(it), msg("terminal.tools.retry"), msg("terminal.tools.unavailable"), failed = true)
            }
            val sections = buildList {
                add(InfoPage("MCP", services))
                val skillNames = pi?.skillNames ?: usage.skills.takeIf { usage.skillsReported }
                add(
                    InfoPage(
                        msg("session.info.skills"), skillNames.orEmpty().map {
                            InfoRow(
                                it, detail = pi?.skillDescriptions?.get(it) ?: usage.skillDescriptions[it].orEmpty(),
                                location = pi?.skillLocations?.get(it) ?: usage.skillLocations[it]
                            )
                        }, reported = skillNames != null,
                        emptyKey = if (skillNames == null) "session.info.skillsUnknown" else "session.info.skillsEmpty"
                    )
                )
                if (file.agentType == AgentType.PI) {
                    val tools = pi?.activeTools
                    add(
                        InfoPage(
                            msg("session.info.tools"), tools.orEmpty().map(::InfoRow), reported = tools != null,
                            emptyKey = if (tools == null) "session.info.toolsUnknown" else "session.info.toolsEmpty",
                            chips = true,
                        )
                    )
                }
            }
            // 占比优先用 CLI 自己报的；没报时拿「最近一次请求 ÷ 上下文窗口」估一个，前面加「≈」。
            val reported = pi?.contextPercent ?: usage.reportedContextPercent
            val estimated = usage.window?.takeIf { it > 0 }?.let { window -> usage.last?.let { it.toDouble() / window } }
            val context = reported?.let { "$it%" }
                ?: estimated?.let { "≈ " + NumberFormat.getPercentInstance().format(it) }
                ?: msg("session.info.contextUnknown")
            val header = InfoHeader(
                cwd = project.basePath ?: System.getProperty("user.home"),
                branch = branch,
                model = usage.model,
                tokens = usage.total?.let(number::format) ?: msg("session.info.usagePending"),
                context = context,
                contextFraction = reported?.let { it / 100.0 } ?: estimated,
                lastRequest = usage.last?.let(number::format),
                window = usage.window?.let(number::format),
                statuses = statuses,
                compactable = terminalRunning(),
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
         * 「压缩上下文」：往会话终端发 `/compact`，三个 CLI（Claude Code、Codex、Pi）都用这条内置命令压缩上下文。
         * 与手机、先聊再做发消息走同一条路（括号粘贴后回车）；正在执行一轮时排队还是拒绝由 CLI 自己决定并在终端里提示。
         * 发出后关掉弹窗，让用户直接看到终端里的压缩过程；没发出去（终端已退出、括号粘贴未开启）返回 false，由面板在底栏说明。
         */
        fun compact(): Boolean {
            if (popup.isDisposed || file.sessionKey != key || !terminalRunning()) return false
            if (!submitPromptText(file.terminalView.createSendTextBuilder(), COMPACT_COMMAND)) return false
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
            panel.reading()
            job = file.terminalView.coroutineScope.launch(Dispatchers.IO) {
                val branch = projectPath?.let(::projectGitBranch)
                val usage = try {
                    if (transcript == null) SessionUsage()
                    else readSessionUsage(file.agentType, transcript) { ensureActive() }
                } catch (_: java.io.IOException) {
                    null
                }
                withContext(Dispatchers.EDT) {
                    if (!popup.isDisposed) {
                        when {
                            file.sessionKey != key -> popup.cancel()
                            else -> {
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

