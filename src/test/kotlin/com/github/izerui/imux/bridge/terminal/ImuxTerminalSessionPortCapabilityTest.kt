package com.github.izerui.imux.bridge.terminal

import com.github.izerui.imux.bridge.core.SessionTarget
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手机上的审查菜单只对 Codex 开放：判错一家，手机端就会对不该有菜单的会话显示审查入口。 */
class ImuxTerminalSessionPortCapabilityTest {
    private val port = ImuxTerminalSessionPort()

    private fun target(agent: AgentType) = SessionTarget("/project", "tab", agent, "session")

    @Test
    fun `三家里只有 Codex 的会话支持手机审查菜单`() {
        assertFalse(port.supportsReviewMenu(target(AgentType.CLAUDE)))
        assertTrue(port.supportsReviewMenu(target(AgentType.CODEX)))
        assertFalse(port.supportsReviewMenu(target(AgentType.PI)))
    }
}
