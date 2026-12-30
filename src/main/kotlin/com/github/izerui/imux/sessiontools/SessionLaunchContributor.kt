package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.SessionInbox
import com.github.izerui.imux.launch.bundledClaudeModDir
import com.github.izerui.imux.model.BackgroundInput
import com.github.izerui.imux.launch.piPluginMcpScript
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.claudeModelVariables
import com.github.izerui.imux.terminal.CatalogLaunchContributor
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.jetbrains.ide.BuiltInServerManager

class SessionLaunchContributor : CatalogLaunchContributor {
    override fun catalog() = SessionMcpProtocol.tools()
    override val toolLabelKey = "terminal.tools.session"
    override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution {
        val port = runInterruptible(Dispatchers.IO) { BuiltInServerManager.getInstance().waitForStart().port }
        check(port > 0)
        val script = if (agentType.mcpViaExtension) checkNotNull(piPluginMcpScript()) { "session MCP extension unavailable" } else null
        val service = SessionMcpService.getInstance()
        val mod = if (agentType.backgroundInput == BackgroundInput.CLAUDE_MOD) bundledClaudeModDir("imux-inbox") else null
        val inbox = when (agentType.backgroundInput) {
            BackgroundInput.CODEX_SERVER -> null
            BackgroundInput.CLAUDE_MOD -> mod?.let { SessionInbox() }
            BackgroundInput.PI_EXTENSION, BackgroundInput.FREEHAND_INJECTION -> SessionInbox()
        }
        val token = service.register(project, tabId, agentType, inbox)
        val url = "http://127.0.0.1:$port$SESSION_MCP_PATH"
        return TerminalLaunchContribution(
            listOf(TerminalMcpServer("imux_session", url, "IMUX_SESSION_TOKEN")),
            buildMap {
                put("IMUX_SESSION_URL", url)
                put("IMUX_SESSION_TOKEN", token)
                if (agentType.backgroundInput == BackgroundInput.FREEHAND_INJECTION) put("IMUX_FREEHAND_INBOX", "1")
            },
            listOfNotNull(script),
            claudeSettings = if (agentType.hooksViaSettings) progressHookSettings(url) else null,
            guidance = setOf(com.github.izerui.imux.settings.GuidanceCapability.TURN_PROGRESS),
            claudePluginDirs = listOfNotNull(mod),
        ) { service.revoke(token) }.also { it.backgroundSender = inbox }
    }
}

/** Claude 里上报工具的全名；`PreToolUse` 只为它注册，免得每次工具调用都多一次往返。 */
internal const val REPORT_PROGRESS_TOOL = "mcp__imux_session__report_progress"

internal val modelHeaders = claudeModelVariables.associateBy { "X-Imux-" + it.replace('_', '-') }

internal fun progressHookSettings(url: String): String {
    val hooks = com.google.gson.JsonObject()
    // 开始／结束管进度条的轮次边界；工具完成与子任务结束用于在该报的时刻提醒 AI 上报（见 ProgressNudgePolicy）。
    for (event in listOf("UserPromptSubmit", "Stop", "StopFailure", "PreToolUse", "PostToolUse", "PostToolUseFailure", "SubagentStop")) {
        val includeModel = event == "UserPromptSubmit" || event == "Stop" || event == "StopFailure"
        val hook = com.google.gson.JsonObject().apply {
            addProperty("type", "http")
            addProperty("url", "$url?progress-hook")
            addProperty("timeout", 1)
            add("headers", com.google.gson.JsonObject().apply {
                addProperty("Authorization", "Bearer \$IMUX_SESSION_TOKEN")
                addProperty("Accept", "application/json, text/event-stream")
                if (includeModel) modelHeaders.forEach { (header, key) -> addProperty(header, "\$$key") }
            })
            add("allowedEnvVars", com.google.gson.JsonArray().apply {
                add("IMUX_SESSION_TOKEN")
                if (includeModel) claudeModelVariables.forEach { add(it) }
            })
        }
        hooks.add(event, com.google.gson.JsonArray().apply {
            add(com.google.gson.JsonObject().apply {
                if (event == "PreToolUse") addProperty("matcher", REPORT_PROGRESS_TOOL)
                add("hooks", com.google.gson.JsonArray().apply { add(hook) })
            })
        })
    }
    return com.google.gson.JsonObject().apply { add("hooks", hooks) }.toString()
}
