package com.github.izerui.imux.agent

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quote
import java.nio.file.Path

/**
 * 一家 CLI 在后台跑一次（会话报告、结对审查）、多轮对话（需求澄清）时用的命令。
 * 起标题的命令在 `session` 层的 `SessionTitleFormat`（`session` 在分层里低于 `agent`，不能反过来引用这里）。
 *
 * 入口函数（[oneShotAgentInvocation]、[conversationInvocation]、`peerCliCommand`）签名不变，
 * 只把按家的那段转到这里；新增智能体时在 [forAgent] 的穷举 `when` 里补一家。各家命令从原来的入口函数原样搬来。
 */
internal interface BackgroundCommandFormat {
    /**
     * 一次性任务与结对审查共用的命令（不含输出标记）：全部工具、跳过权限确认、不保存会话、输出 JSON 事件流。
     * [mcpArgument] 由调用方经 `ideaMcpCliArgument` 拼好；[extensions] 是要加载的扩展（只有 Pi 用）。
     */
    fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String

    /** 需求澄清的多轮对话命令；[resumeId] 是每轮起进程续聊的家要续接的会话（现在只有 Codex 用），首轮为 null。 */
    fun conversation(
        dialect: ShellDialect,
        projectPath: String,
        mcpArgument: String?,
        extensions: List<Path>,
        resumeId: String?,
    ): String

    /** 跑完会在 CLI 主目录留下临时目录、要清理。 */
    val leavesScratchDirs: Boolean

    companion object {
        fun forAgent(agent: AgentType): BackgroundCommandFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeBackgroundCommands
                AgentType.CODEX -> CodexBackgroundCommands
                AgentType.PI -> PiBackgroundCommands
                AgentType.FREEHAND -> FreehandBackgroundCommands
            }
    }
}

internal object ClaudeBackgroundCommands : BackgroundCommandFormat {
    override fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String =
        listOfNotNull(
            "claude -p --permission-mode bypassPermissions --tools default --no-session-persistence",
            mcpArgument,
            "--output-format stream-json --verbose",
        ).joinToString(" ")

    override fun conversation(
        dialect: ShellDialect,
        projectPath: String,
        mcpArgument: String?,
        extensions: List<Path>,
        resumeId: String?,
    ): String =
        listOfNotNull(
            "claude -p --permission-mode bypassPermissions --tools default --no-session-persistence",
            mcpArgument,
            "--input-format stream-json --output-format stream-json --verbose",
        ).joinToString(" ")


    override val leavesScratchDirs = true
}

internal object CodexBackgroundCommands : BackgroundCommandFormat {
    override fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String =
        listOfNotNull(
            "codex exec --ephemeral --skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --color never",
            mcpArgument,
            "--json -C ${quote(dialect, projectPath)}",
        ).joinToString(" ")

    /** 首轮不加 `--ephemeral`（需要会话文件才能续接），之后以 `resume <id> -` 续接，消息仍经 stdin 写入。 */
    override fun conversation(
        dialect: ShellDialect,
        projectPath: String,
        mcpArgument: String?,
        extensions: List<Path>,
        resumeId: String?,
    ): String =
        listOfNotNull(
            "codex exec --skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --color never",
            mcpArgument,
            "--json -C ${quote(dialect, projectPath)}",
            resumeId?.let { "resume ${quote(dialect, it)} -" },
        ).joinToString(" ")


    override val leavesScratchDirs = false
}

internal object PiBackgroundCommands : BackgroundCommandFormat {
    override fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String =
        buildString {
            append("pi -p --no-session")
            extensions.forEach { append(" -e ${quote(dialect, it.toString())}") }
            append(" --mode json")
        }

    /** 常驻进程，RPC 模式（stdin 写 `prompt` 命令，每轮读到 `agent_settled` 为止）；不保存会话。 */
    override fun conversation(
        dialect: ShellDialect,
        projectPath: String,
        mcpArgument: String?,
        extensions: List<Path>,
        resumeId: String?,
    ): String =
        buildString {
            append("pi --mode rpc --no-session")
            extensions.forEach { append(" -e ${quote(dialect, it.toString())}") }
        }


    override val leavesScratchDirs = false
}

/**
 * freehand：`--json -p -`，任务从标准输入读（与三家同一种喂法），输出每行一个 JSON 事件。工具服务与提示语跟交互启动一样经注入脚本
 * 带入，[mcpArgument] 已是 `IMUX_FREEHAND_MCP=…` 这一段，和注入前缀一起放在命令前面；找不到注入目录时都不带。
 * 它没有「不留会话」的选项：一次性调用会在它的会话库里留下一个后台会话（列表不显示）；多轮对话用完由对话自己删掉。
 */
internal object FreehandBackgroundCommands : BackgroundCommandFormat {
    override fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String =
        command(dialect, mcpArgument, null)

    override fun conversation(
        dialect: ShellDialect,
        projectPath: String,
        mcpArgument: String?,
        extensions: List<Path>,
        resumeId: String?,
    ): String = command(dialect, mcpArgument, resumeId)

    private fun command(dialect: ShellDialect, mcpArgument: String?, resumeId: String?): String {
        val injection = com.github.izerui.imux.launch.freehandInjectionPrefix(dialect)
        val head = if (injection == null) emptyList() else listOfNotNull(injection, mcpArgument)
        return (head + listOfNotNull("freehand --json", resumeId?.let { "--resume ${quote(dialect, it)}" }, "-p -")).joinToString(" ")
    }

    override val leavesScratchDirs = false
}
