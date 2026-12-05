package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.piPluginMcpScript
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.terminal.NamedLaunchContributor
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.jetbrains.ide.BuiltInServerManager

class SessionLaunchContributor : NamedLaunchContributor {
    override val toolLabelKey = "terminal.tools.session"
    override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution {
        val port = runInterruptible(Dispatchers.IO) { BuiltInServerManager.getInstance().waitForStart().port }
        check(port > 0)
        val script = if (agentType == AgentType.PI) checkNotNull(piPluginMcpScript()) { "session MCP extension unavailable" } else null
        val service = SessionMcpService.getInstance()
        // 与 CodeLaunchContributor.prepare 读同一项设置：会话挂上了 imux_code 才提醒领设计交底。
        val codeTools = com.github.izerui.imux.settings.ImuxSettings.getInstance().state.injectCodeTools
        val token = service.register(project, tabId, agentType, codeTools)
        val url = "http://127.0.0.1:$port$SESSION_MCP_PATH"
        return TerminalLaunchContribution(
            listOf(TerminalMcpServer("imux_session", url, "IMUX_SESSION_TOKEN")),
            mapOf("IMUX_SESSION_URL" to url, "IMUX_SESSION_TOKEN" to token),
            listOfNotNull(script),
            claudeSettings = if (agentType == AgentType.CLAUDE) progressHookSettings(url) else null,
            guidance = setOf(com.github.izerui.imux.settings.GuidanceCapability.TURN_PROGRESS),
        ) { service.revoke(token) }
    }
}

/** Claude 里上报工具的全名；`PreToolUse` 只为它注册，免得每次工具调用都多一次往返。 */
internal const val REPORT_PROGRESS_TOOL = "mcp__imux_session__report_progress"

internal fun progressHookSettings(url: String): String {
    val hooks = com.google.gson.JsonObject()
    // 开始／结束管进度条的轮次边界；工具完成与子任务结束用于在该报的时刻提醒 AI 上报（见 ProgressNudgePolicy）。
    for (event in listOf("UserPromptSubmit", "Stop", "StopFailure", "PreToolUse", "PostToolUse", "PostToolUseFailure", "SubagentStop")) {
        val hook = com.google.gson.JsonObject().apply {
            addProperty("type", "http")
            addProperty("url", "$url?progress-hook")
            addProperty("timeout", 1)
            add("headers", com.google.gson.JsonObject().apply {
                addProperty("Authorization", "Bearer \$IMUX_SESSION_TOKEN")
                addProperty("Accept", "application/json, text/event-stream")
            })
            add("allowedEnvVars", com.google.gson.JsonArray().apply { add("IMUX_SESSION_TOKEN") })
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
