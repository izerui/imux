package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.mcp.McpTokenRegistry
import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.peer.PeerSessionTools
import com.github.izerui.imux.session.SessionUpdate
import com.github.izerui.imux.sessionlink.SessionQuery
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
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 按终端发放 `imux_session` 凭证；凭证只认启动它的那个标签页，终端关闭时撤销。 */
@Service(Service.Level.APP)
class SessionMcpService(val scope: CoroutineScope) : Disposable {
    private val protocols = McpTokenRegistry<SessionMcpProtocol>()

    fun register(project: Project, tabId: String, agentType: AgentType): String {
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
        val linkTools = com.github.izerui.imux.sessionlink.ideSessionLinkTools(project, tabId)
        return protocols.register(SessionMcpProtocol(object : SessionToolsBackend {
            override suspend fun listSessions(query: SessionQuery) = linkTools.list(query)
            override suspend fun updateSession(id: String?, change: SessionUpdate) = linkTools.update(id, change)
            override suspend fun readSession(sessionId: String, limit: Int?) = linkTools.read(sessionId, limit)
            override suspend fun sendToSession(sessionId: String, text: String, change: SessionUpdate) = linkTools.send(sessionId, text, change)
            override suspend fun cancelPendingMessage(messageId: String) =
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    val cancelled = !project.isDisposed && TerminalHost.getInstance(project).openTerminalFiles()
                        .any { it.prompts.withdraw(tabId, messageId) }
                    McpToolResult(com.google.gson.JsonObject().apply {
                        addProperty("cancelled", cancelled)
                        if (!cancelled) addProperty("reason", "not_pending")
                    }, failed = !cancelled)
                }
            override suspend fun openSession(agent: String, text: String?, change: SessionUpdate) = linkTools.open(agent, text, change)
            override suspend fun closeSession(sessionId: String, handoffTo: String?) =
                linkTools.close(sessionId, handoffTo)

            // 服务协程里没有模态上下文：裸的 Dispatchers.EDT 只在没有模态窗口时执行，设置页、提交对话框开着时
            // 进度上报、朗读与结对开关都会卡到对话框关闭（超过工具超时还会报错）。下面每一处都带 any()。
            override suspend fun lifecycle(event: String, sessionId: String, modelEnv: Map<String, String>?) {
                if (!agentType.hooksViaSettings) return
                withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                    if (project.isDisposed) return@withContext
                    val host = TerminalHost.getInstance(project)
                    val key = host.openTabsByTabId()[tabId] ?: return@withContext
                    if (key != sessionId && !key.startsWith("pending-")) return@withContext
                    host.recordModelEnvironment(tabId, sessionId, modelEnv)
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

            // 保温续问器（Claude Code 里是 mod）的报到、问询与结果；各家的读法见 KeepaliveFormat、keepaliveModReply。
            override suspend fun keepaliveMod(event: com.google.gson.JsonObject): com.google.gson.JsonObject =
                if (!agentType.supportsCacheKeepalive || project.isDisposed) closedKeepalive(event)
                else com.github.izerui.imux.keepalive.keepaliveModReply(project, tabId, agentType, event)
        }, scope))
    }

    fun protocol(token: String): SessionMcpProtocol? = protocols[token]
    fun revoke(token: String) = protocols.revoke(token)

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
    }

    companion object {
        private const val NOTIFICATION_GROUP = "imux.turnCompleted"
        fun getInstance(): SessionMcpService = ApplicationManager.getApplication().getService(SessionMcpService::class.java)
    }
}
