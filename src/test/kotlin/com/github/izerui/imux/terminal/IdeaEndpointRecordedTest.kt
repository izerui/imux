package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标签记下的 IDE 工具端点决定会话信息里显示不显示 IDE 工具。Pi 要靠扩展脚本才接得上 IDE 工具，
 * 脚本缺失时不能记，否则界面说接上了、实际没接上；其余智能体用启动参数直接带，有端点就记。
 */
class IdeaEndpointRecordedTest {
    @Test
    fun `Claude 与 Codex 不看扩展脚本，有端点就记`() {
        assertTrue(ideaEndpointRecorded(AgentType.CLAUDE, ideaScriptPresent = false))
        assertTrue(ideaEndpointRecorded(AgentType.CLAUDE, ideaScriptPresent = true))
        assertTrue(ideaEndpointRecorded(AgentType.CODEX, ideaScriptPresent = false))
        assertTrue(ideaEndpointRecorded(AgentType.CODEX, ideaScriptPresent = true))
    }

    @Test
    fun `Pi 只有扩展脚本在时才记端点`() {
        assertTrue(ideaEndpointRecorded(AgentType.PI, ideaScriptPresent = true))
        assertFalse(ideaEndpointRecorded(AgentType.PI, ideaScriptPresent = false))
    }
}
