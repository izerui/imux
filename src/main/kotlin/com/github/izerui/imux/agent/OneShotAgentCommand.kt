package com.github.izerui.imux.agent

import com.github.izerui.imux.code.CodeToolsLease
import com.github.izerui.imux.launch.CliVersions
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.configuredAgentGuidance
import com.github.izerui.imux.launch.ideaMcpAttached
import com.github.izerui.imux.launch.configuredIdeaMcpEndpoint
import com.github.izerui.imux.launch.effectiveToolListing
import com.github.izerui.imux.launch.ideaMcpCliArgument
import com.github.izerui.imux.launch.ideaMcpEnvironment
import com.github.izerui.imux.launch.piIdeaMcpScript
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.GuidanceRole
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.shellArgs
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * 单次调用或持续对话要挂的 IDE 工具：IDEA MCP（[endpoint] 为 null 表示不挂）和 `imux_code`（[codeTools]）。
 * 挂了 `imux_code` 就发了凭证，用完必须 [release]。
 */
internal data class AgentMcpConfig(
    val endpoint: IdeaMcpEndpoint?,
    val guidance: String?,
    val piExtensionScript: Path?,
    val codeTools: CodeToolsLease? = null,
    /**
     * 这次怎样把 IDEA 工具交给模型：建配置时按本机 CLI 版本定一次（[effectiveToolListing]），[guidance] 与启动命令都用它。
     * 不挂工具（[NONE]、测试）时按原来整组直接给。
     */
    val toolListing: com.github.izerui.imux.model.McpToolListing = com.github.izerui.imux.model.McpToolListing.EVERY_TOOL,
) {
    fun release() { codeTools?.release() }

    companion object {
        /** 什么都不挂：会话报告只读会话记录，用不上 IDE，也就不带工具和引导词。 */
        val NONE = AgentMcpConfig(null, null, null)

        /**
         * 只查不改的调用（需求澄清）按设置挂工具：IDEA MCP 与会话终端、副驾驶的注入规则一致，
         * `imux_code` 随它自己的开关；引导词用只查不改的版本。等内置服务器端口会阻塞，须在后台线程调用。
         */
        fun investigator(project: Project, projectPath: String, agentType: AgentType): AgentMcpConfig {
            // 本机 CLI 版本决定 IDEA 工具怎么给（引导词与启动参数都按它），过期了在这里（后台线程）重查
            CliVersions.refreshForLaunch(agentType)
            val endpoint = configuredIdeaMcpEndpoint(project, projectPath)
            val codeTools = CodeToolsLease.acquire(project, agentType)
            // 凭证已发出：后面任何一步出错都要撤销。
            return try {
                val listing = effectiveToolListing(agentType)
                AgentMcpConfig(
                    endpoint = endpoint,
                    guidance = configuredAgentGuidance(ideaMcpAttached(agentType, endpoint), codeTools?.guidance.orEmpty(), GuidanceRole.INVESTIGATOR, listing),
                    piExtensionScript = if (agentType.mcpViaExtension && endpoint != null) piIdeaMcpScript() else null,
                    codeTools = codeTools,
                    toolListing = listing,
                )
            } catch (e: Throwable) {
                codeTools?.release()
                throw e
            }
        }
    }
}

internal data class OneShotAgentInvocation(
    val command: List<String>,
    val environment: Map<String, String>,
)

/**
 * 单次智能体调用的命令：一次性运行、不保存会话、输出 JSON 事件流，prompt 由调用方经 stdin 写入。
 *
 * 权限与副驾驶审查相同：全部工具、跳过权限确认（Claude `bypassPermissions`、
 * Codex 绕过审批与沙箱）；挂哪些 IDE 工具由 [mcp] 决定。
 * 开头先输出 [AGENT_OUTPUT_MARKER]，读取时跳过它之前 shell 启动打印的内容。
 */
internal fun oneShotAgentInvocation(
    shell: String,
    agentType: AgentType,
    projectPath: String,
    mcp: AgentMcpConfig = AgentMcpConfig.NONE,
): OneShotAgentInvocation {
    val dialect = dialectOf(shell)
    val ideaMcpArgument = ideaMcpCliArgument(dialect, agentType, mcp.toolListing, mcp.endpoint, mcp.guidance, listOfNotNull(mcp.codeTools?.server))
    val cli = BackgroundCommandFormat.forAgent(agentType)
        .oneShot(dialect, projectPath, ideaMcpArgument, listOfNotNull(mcp.piExtensionScript, mcp.codeTools?.piExtension))
    return shellInvocation(shell, cli, ideaMcpEnvironment(agentType, mcp.toolListing, mcp.endpoint, mcp.guidance) + mcp.codeTools?.environment.orEmpty())
}

/**
 * 持续对话（需求澄清）的命令：权限、IDEA MCP 注入与 [oneShotAgentInvocation] 相同，区别只在对话方式：
 * - Claude：常驻进程，stdin 逐行写入 stream-json 的 user 消息，每轮读到 `result` 为止；不保存会话。
 * - Pi：常驻进程，RPC 模式（stdin 写 `prompt` 命令，每轮读到 `agent_settled` 为止）；不保存会话。
 * - Codex：每轮一次 `codex exec`，首轮不加 `--ephemeral`（需要会话文件才能续接），
 *   之后以 [resumeId] 续接（`resume <id> -`，消息仍经 stdin 写入）。
 */
internal fun conversationInvocation(
    shell: String,
    agentType: AgentType,
    projectPath: String,
    mcp: AgentMcpConfig = AgentMcpConfig.NONE,
    resumeId: String? = null,
): OneShotAgentInvocation {
    val dialect = dialectOf(shell)
    val ideaMcpArgument = ideaMcpCliArgument(dialect, agentType, mcp.toolListing, mcp.endpoint, mcp.guidance, listOfNotNull(mcp.codeTools?.server))
    val cli = BackgroundCommandFormat.forAgent(agentType).conversation(
        dialect, projectPath, ideaMcpArgument, listOfNotNull(mcp.piExtensionScript, mcp.codeTools?.piExtension), resumeId,
    )
    return shellInvocation(shell, cli, ideaMcpEnvironment(agentType, mcp.toolListing, mcp.endpoint, mcp.guidance) + mcp.codeTools?.environment.orEmpty())
}

/** 经登录 shell 运行 [cli]（PATH 与用户终端一致），开头先输出 [AGENT_OUTPUT_MARKER]。 */
private fun shellInvocation(shell: String, cli: String, environment: Map<String, String>): OneShotAgentInvocation {
    val dialect = dialectOf(shell)
    val marker =
        when (dialect) {
            ShellDialect.POSIX -> "printf '%s\\n' ${quote(dialect, AGENT_OUTPUT_MARKER)}"
            ShellDialect.POWERSHELL -> "Write-Output ${quote(dialect, AGENT_OUTPUT_MARKER)}"
        }
    return OneShotAgentInvocation(command = listOf(shell) + shellArgs(dialect) + "$marker; $cli", environment = environment)
}

internal const val AGENT_OUTPUT_MARKER = "__IMUX_AGENT_OUTPUT_BEGIN__"
