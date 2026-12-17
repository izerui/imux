package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quoteNativeArgument

/**
 * 一家 CLI 的会话标题：起标题用的命令（不带工具、不留会话，prompt 直接放在命令行里），以及读写它自己存着的标题。
 *
 * 入口 [titleGenerationCommand] 签名不变，只把按家的那段转到这里；新增智能体时在 [forAgent] 的穷举 `when` 里补一家。
 * 放在 `session` 层而不是 `agent` 层的 `BackgroundCommandFormat`：`session` 在分层里更低，不能引用 `agent`。
 */
internal interface SessionTitleFormat {
    fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String

    /**
     * CLI 自己存着的完整标题，供重命名框做初值；没有存过标题时返回 null。
     * 不能直接用 [AgentSession.title]：Codex 与 Pi 的 reader 为了列表排得下会截到 60 字加省略号。
     */
    fun storedTitle(session: AgentSession, homes: AgentHomes): String?

    /** 把用户改的标题写回 CLI 自己的存储。 */
    fun writeTitle(session: AgentSession, title: String, homes: AgentHomes)

    companion object {
        fun forAgent(agent: AgentType): SessionTitleFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeSessionTitleFormat
                AgentType.CODEX -> CodexSessionTitleFormat
                AgentType.PI -> PiSessionTitleFormat
                AgentType.FREEHAND -> FreehandSessionTitleFormat
            }
    }
}

internal object ClaudeSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "claude -p --safe-mode --tools ${quoteNativeArgument(dialect, "", "claude")} --no-session-persistence " +
            quoteNativeArgument(dialect, prompt, "claude")

    /** Claude 的 custom-title / ai-title 读出时不截断，[AgentSession.title] 即原文，这里不再重读。 */
    override fun storedTitle(session: AgentSession, homes: AgentHomes): String? = null

    override fun writeTitle(session: AgentSession, title: String, homes: AgentHomes) = appendClaudeCustomTitle(session, title)
}

internal object CodexSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "codex exec --ephemeral --skip-git-repo-check --sandbox read-only --color never " +
            "-C ${quoteNativeArgument(dialect, projectPath, "codex")} ${quoteNativeArgument(dialect, prompt, "codex")}"

    override fun storedTitle(session: AgentSession, homes: AgentHomes): String? = codexStoredTitle(session, homes)

    override fun writeTitle(session: AgentSession, title: String, homes: AgentHomes) = writeCodexTitle(session, title, homes)
}

internal object PiSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "pi -p --no-session --no-tools ${quoteNativeArgument(dialect, prompt, "pi")}"

    override fun storedTitle(session: AgentSession, homes: AgentHomes): String? = piSessionName(session.filePath)

    override fun writeTitle(session: AgentSession, title: String, homes: AgentHomes) = appendPiSessionName(session, title)
}
