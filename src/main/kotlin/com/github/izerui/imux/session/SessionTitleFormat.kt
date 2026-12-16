package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quoteNativeArgument

/**
 * 一家 CLI 起会话标题用的命令：不带工具、不留会话，prompt 直接放在命令行里。
 *
 * 入口 [titleGenerationCommand] 签名不变，只把按家的那段转到这里；新增智能体时在 [forAgent] 的穷举 `when` 里补一家。
 * 放在 `session` 层而不是 `agent` 层的 `BackgroundCommandFormat`：`session` 在分层里更低，不能引用 `agent`。
 */
internal interface SessionTitleFormat {
    fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String

    companion object {
        fun forAgent(agent: AgentType): SessionTitleFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeSessionTitleFormat
                AgentType.CODEX -> CodexSessionTitleFormat
                AgentType.PI -> PiSessionTitleFormat
            }
    }
}

internal object ClaudeSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "claude -p --safe-mode --tools ${quoteNativeArgument(dialect, "", "claude")} --no-session-persistence " +
            quoteNativeArgument(dialect, prompt, "claude")
}

internal object CodexSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "codex exec --ephemeral --skip-git-repo-check --sandbox read-only --color never " +
            "-C ${quoteNativeArgument(dialect, projectPath, "codex")} ${quoteNativeArgument(dialect, prompt, "codex")}"
}

internal object PiSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "pi -p --no-session --no-tools ${quoteNativeArgument(dialect, prompt, "pi")}"
}
