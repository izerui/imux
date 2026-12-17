package com.github.izerui.imux.agent

import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.peer.peerCliCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * 结对审查与一次性任务跑的是同一条命令：两边各自维护时，改了一边忘了另一边，结对的 CLI 就会和报告用的不一样。
 */
class BackgroundCommandFormatTest {
    private val shell = "/bin/zsh"
    private val endpoint = IdeaMcpEndpoint(64342, "/workspace")
    private val script = Path.of("/plugin/scripts/pi-idea-mcp.js")

    private fun peer(agent: AgentType) =
        peerCliCommand(shell, agent, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "/workspace", endpoint, "用 IDE 工具", script).last().substringAfter("; ")

    private fun oneShot(agent: AgentType) =
        oneShotAgentInvocation(shell, agent, "/workspace", AgentMcpConfig(endpoint, "用 IDE 工具", script)).command.last().substringAfter("; ")

    @Test
    fun `三家的结对命令与一次性任务命令在输出标记之后逐字相同`() {
        assertEquals(oneShot(AgentType.CLAUDE), peer(AgentType.CLAUDE))
        assertEquals(oneShot(AgentType.CODEX), peer(AgentType.CODEX))
        assertEquals(oneShot(AgentType.PI), peer(AgentType.PI))
    }

    @Test
    fun `三家里只有 Claude 跑完要清理临时目录`() {
        assertTrue(BackgroundCommandFormat.forAgent(AgentType.CLAUDE).leavesScratchDirs)
        assertFalse(BackgroundCommandFormat.forAgent(AgentType.CODEX).leavesScratchDirs)
        assertFalse(BackgroundCommandFormat.forAgent(AgentType.PI).leavesScratchDirs)
    }
}
