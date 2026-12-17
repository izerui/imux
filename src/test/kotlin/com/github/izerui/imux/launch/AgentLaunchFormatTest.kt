package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * 启动命令里只属于某一家的参数不能漏给别家：外部插件可能对任何智能体都交 Claude 的设置与插件目录，
 * Codex、Pi 收到不认识的 `--settings` / `--plugin-dir` 会直接起不来。
 */
class AgentLaunchFormatTest {
    private val shell = "/bin/zsh"

    private fun script(agent: AgentType, resumeId: String? = "id", piExtensions: List<Path> = emptyList()) =
        launchCommand(
            shell, agent, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, resumeId,
            piExtensions = piExtensions,
            claudeSettings = "{}",
            claudePluginDirs = listOf(Path.of("/mods/x")),
        ).last()

    @Test
    fun `Codex 与 Pi 带上 Claude 设置和插件目录时命令里没有这两个参数`() {
        assertFalse(script(AgentType.CODEX).contains("--settings"))
        assertFalse(script(AgentType.CODEX).contains("--plugin-dir"))
        assertFalse(script(AgentType.PI).contains("--settings"))
        assertFalse(script(AgentType.PI).contains("--plugin-dir"))
    }

    @Test
    fun `Claude 带上设置和插件目录时命令里两个参数都有`() {
        assertTrue(script(AgentType.CLAUDE).contains("--settings"))
        assertTrue(script(AgentType.CLAUDE).contains("--plugin-dir"))
    }

    @Test
    fun `Pi 没有会话编号时不加载扩展`() {
        assertFalse(script(AgentType.PI, resumeId = null, piExtensions = listOf(Path.of("/ext/a.js"))).contains(" -e "))
        assertTrue(script(AgentType.PI, resumeId = "id", piExtensions = listOf(Path.of("/ext/a.js"))).contains(" -e "))
    }
}
