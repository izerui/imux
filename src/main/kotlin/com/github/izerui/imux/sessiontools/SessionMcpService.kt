package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.mcp.McpTokenRegistry
import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.peer.PeerSessionTools
import com.github.izerui.imux.settings.isChinese
import com.github.izerui.imux.speech.SpeechToolAction
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.github.izerui.imux.code.CodeNavigator
import com.github.izerui.imux.code.PathView
import com.github.izerui.imux.code.mapQueryPath
import com.github.izerui.imux.code.design.DesignNudgeTracker
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.code.ProjectDiskSync
import com.intellij.openapi.application.ReadConstraint
import com.intellij.openapi.application.constrainedReadAction
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 按终端发放 `imux_session` 凭证；凭证只认启动它的那个标签页，终端关闭时撤销。 */
@Service(Service.Level.APP)
class SessionMcpService(val scope: CoroutineScope) : Disposable {
    private val protocols = McpTokenRegistry<SessionMcpProtocol>()
    /** 每个凭证一份设计提醒后台识别的父任务；撤销凭证时取消。 */
    private val designJobs = ConcurrentHashMap<String, Job>()

    /** [codeTools]：这个会话启动时是否挂上了 imux_code（与 CodeLaunchContributor 读的是同一时刻的设置）。 */
    fun register(project: Project, tabId: String, agentType: AgentType, codeTools: Boolean): String {
        val tools = PeerSessionTools(
            agentType,
            sessionKey = {
                if (project.isDisposed) null else TerminalHost.getInstance(project).openTabsByTabId()[tabId]
            },
            coordinator = { if (project.isDisposed) null else SessionMonitor.getInstance(project).peerCoordinator },
            onSwitched = { partner -> notifySwitched(project, tabId, partner) },
            onScheduled = { reviewer ->
                notify(
                    project,
                    ImuxBundle.message("action.peer.mcp.scheduled", titleOf(project, tabId), reviewer.displayName)
                )
            },
        )
        val speechTools = com.github.izerui.imux.speech.SpeechSessionTools(
            target = {
                if (project.isDisposed || !TerminalHost.getInstance(project).openTabsByTabId().containsKey(tabId)) null
                else com.github.izerui.imux.speech.SpeechTarget(project, tabId, agentType)
            },
            control = com.github.izerui.imux.speech.SpeechService.getInstance(),
        )
        val designJob = SupervisorJob(scope.coroutineContext.job)
        val settings = ImuxSettings.getInstance()
        // 一个终端一份：全局刷新按终端节流，与 imux_code 后端各自独立。
        val diskSync = ProjectDiskSync(project)
        val design = DesignNudgeTracker(
            CoroutineScope(scope.coroutineContext + designJob),
            // Codex 的钩子要用户先信任工程才生效，imux 不注册，不会走到这里；这里不另按 CLI 过滤。
            enabled = { codeTools && settings.state.designBriefNudgeEnabled },
            chinese = { settings.language.isChinese() },
            resolveFile = { path -> designQuery(project, diskSync, path) { file, navigator -> navigator.designHitsOfFile(file) } },
            resolveBrief = { query -> designQuery(project, diskSync, query.file) { file, navigator -> navigator.designKeysAt(query.copy(file = file)) } },
        )
        val token = protocols.register(SessionMcpProtocol(object : SessionToolsBackend {
            // 服务协程里没有模态上下文：裸的 Dispatchers.EDT 只在没有模态窗口时执行，设置页、提交对话框开着时
            // 进度上报、朗读与结对开关都会卡到对话框关闭（超过工具超时还会报错）。下面每一处都带 any()。
            override suspend fun lifecycle(event: String, sessionId: String) {
                if (agentType != AgentType.CLAUDE) return
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (project.isDisposed) return@withContext
                    val key = TerminalHost.getInstance(project).openTabsByTabId()[tabId] ?: return@withContext
                    if (key != sessionId && !key.startsWith("pending-")) return@withContext
                    val store = com.github.izerui.imux.progress.TurnProgressStore.getInstance(project)
                    if (event == "UserPromptSubmit") store.start(key) else store.requestFinish(key)
                }
            }

            // 每次工具完成都会走这里，且 Claude 只等 1 秒：开着模态对话框（如设置页）也要立即执行，
            // 否则回复超时作废、计数却在对话框关闭后照样累加，白白用掉本轮的提醒额度。
            override suspend fun toolCompleted(tool: String, failed: Boolean): String? =
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (project.isDisposed) return@withContext null
                    val key = TerminalHost.getInstance(project).openTabsByTabId()[tabId] ?: return@withContext null
                    val store = com.github.izerui.imux.progress.TurnProgressStore.getInstance(project)
                    val settings = com.github.izerui.imux.settings.ImuxSettings.getInstance()
                    // 关闭开关时照常计数，但不提醒、不占额度；正在运行的会话打开开关后立即生效。
                    store.toolCompleted(key, tool, failed, allowNudge = settings.state.progressNudgeEnabled)
                        ?: return@withContext null
                    com.github.izerui.imux.progress.progressNudgeText(settings.language.isChinese())
                }

            override suspend fun reportStarting() = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (project.isDisposed) return@withContext
                val key = TerminalHost.getInstance(project).openTabsByTabId()[tabId] ?: return@withContext
                com.github.izerui.imux.progress.TurnProgressStore.getInstance(project).reportStarting(key)
            }

            override suspend fun backgroundReturned() = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                if (project.isDisposed) return@withContext
                val key = TerminalHost.getInstance(project).openTabsByTabId()[tabId] ?: return@withContext
                com.github.izerui.imux.progress.TurnProgressStore.getInstance(project).backgroundReturned(key)
            }

            override suspend fun progress(args: com.google.gson.JsonObject): McpToolResult {
                return withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    val key =
                        if (project.isDisposed) null else TerminalHost.getInstance(project).openTabsByTabId()[tabId]
                    if (key == null) return@withContext McpToolResult(
                        com.google.gson.JsonObject().apply { addProperty("reason", "session_closed") }, failed = true
                    )
                    val store = com.github.izerui.imux.progress.TurnProgressStore.getInstance(project)
                    val accepted = runCatching {
                        require(args.keySet() == setOf("percent", "message"))
                        fun string(obj: com.google.gson.JsonObject, key: String): String {
                            val value = obj[key]
                            require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
                            return value.asString
                        }

                        val rawPercent = args["percent"]
                        require(rawPercent != null && rawPercent.isJsonPrimitive && rawPercent.asJsonPrimitive.isNumber)
                        val percent = rawPercent.asBigDecimal.intValueExact()
                        store.report(key, percent, string(args, "message"))
                    }.getOrDefault(false)
                    McpToolResult(com.google.gson.JsonObject().apply {
                        addProperty("available", accepted)
                        addProperty("accepted", accepted)
                        if (!accepted) addProperty("reason", "invalid_progress")
                    }, failed = !accepted)
                }
            }

            override suspend fun speech(action: SpeechToolAction) = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { speechTools.run(action) }
            // 只改应用偏好；设置窗口开着时，手机的关闭请求也必须能及时生效。
            override suspend fun continuousDictation(enabled: Boolean?) = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                com.github.izerui.imux.voice.continuousDictationSettings(
                    com.github.izerui.imux.voice.VoiceSettings.getInstance(), enabled,
                )
            }

            override suspend fun status() = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { tools.status() }
            override suspend fun enable(agent: String?) = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { tools.enable(agent) }
            override suspend fun disable() = withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { tools.disable() }
            override suspend fun reviewOnce(agent: String?, instruction: String?) =
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) { tools.reviewOnce(agent, instruction) }
            // 立即返回，识别在后台；不切 EDT，模态窗口开着也不受影响。
            override suspend fun designToolCompleted(agent: String, tool: String, input: com.google.gson.JsonObject?, failed: Boolean) =
                design.toolCompleted(agent, tool, input, failed)

            override suspend fun agentEnded(agent: String) = design.agentEnded(agent)

            // 所有 CLI 的轮次结束都到这里（Claude 走钩子，Pi 由扩展发 Stop）。
            override suspend fun turnEnded() = design.turnEnded()
        }, scope))
        designJobs[token] = designJob
        return token
    }

    fun protocol(token: String): SessionMcpProtocol? = protocols[token]
    fun revoke(token: String) {
        protocols.revoke(token)
        designJobs.remove(token)?.cancel()
    }

    /**
     * 设计识别：智能体刚用自己的工具写完 [file]，IDE 的文件监听可能还没跟上（新文件找不到、内容是旧的），
     * 所以与 imux_code 查询一样先在读锁外 [ProjectDiskSync.sync]（后台跑，不占钩子的回复时间，自带上限），
     * 再在要求索引就绪、文档已提交的读锁里识别。读这一步外层最多等 [DESIGN_QUERY_TIMEOUT_MS]；
     * 交给识别器的扫描时限早于外层，识别器到点按 timeLeft 自己截断并交回已认出的部分——
     * 外层超时会整个取消、结果为空，编辑侧就不提醒，领单侧也记不上「已领」，所以外层只作兜底。
     * 时限在等读锁之前就定下，读锁被写操作打断重跑时也不往后顺延。出错、超时、工程已关都只当「没认出」。
     */
    private suspend fun <T> designQuery(project: Project, diskSync: ProjectDiskSync, file: String, block: (String, CodeNavigator) -> List<T>): List<T> {
        if (project.isDisposed) return emptyList()
        return try {
            // 编辑与领交底共用路径视角，含文件路径的设计键才能匹配。
            val mapped = mapQueryPath(project, file)
            val target = mapped?.mainPath ?: file
            val view = mapped?.view ?: PathView.DIRECT
            diskSync.sync(target)
            val deadline = System.nanoTime() + DESIGN_SCAN_BUDGET_MS * 1_000_000
            withTimeoutOrNull(DESIGN_QUERY_TIMEOUT_MS) {
                constrainedReadAction(ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project)) {
                    block(target, CodeNavigator(project, deadline, view))
                }
            } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.debug("design recognition query failed for $file", e)
            emptyList()
        }
    }

    /** 智能体自己开关了结对，留一条用户看得见的记录。 */
    private fun notifySwitched(project: Project, tabId: String, partner: AgentType?) {
        val title = titleOf(project, tabId)
        notify(
            project,
            if (partner == null) ImuxBundle.message("action.peer.mcp.disabled", title)
            else ImuxBundle.message("action.peer.mcp.enabled", title, partner.displayName),
        )
    }

    private fun titleOf(project: Project, tabId: String) = TerminalHost.getInstance(project).tabTitleOf(tabId) ?: tabId

    private fun notify(project: Project, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(ImuxBundle.message("action.peer.group.text"), content, NotificationType.INFORMATION)
            .notify(project)
    }

    override fun dispose() {
        protocols.clear()
        designJobs.values.forEach { it.cancel() }
        designJobs.clear()
    }

    companion object {
        private const val NOTIFICATION_GROUP = "imux.turnCompleted"
        private const val DESIGN_QUERY_TIMEOUT_MS = 5_000L
        /** 识别器自己的扫描预算，须短于 [DESIGN_QUERY_TIMEOUT_MS]，留出收尾和交回部分结果的余量。 */
        private const val DESIGN_SCAN_BUDGET_MS = 4_000L
        private val LOG = logger<SessionMcpService>()
        fun getInstance(): SessionMcpService = ApplicationManager.getApplication().getService(SessionMcpService::class.java)
    }
}
