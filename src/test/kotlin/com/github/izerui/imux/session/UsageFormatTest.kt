package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Test

/** 会话信息的「工具」页：Claude 的 Skill 调用另有「技能」页，工具页再列一遍就重复了；别家没有这个工具，不该被隐去任何东西。 */
class UsageFormatTest {
    @Test
    fun `三家的会话信息工具页只对 Claude 隐去 Skill`() {
        assertEquals(setOf("Skill"), UsageFormat.forAgent(AgentType.CLAUDE).hiddenToolNames)
        assertEquals(emptySet<String>(), UsageFormat.forAgent(AgentType.CODEX).hiddenToolNames)
        assertEquals(emptySet<String>(), UsageFormat.forAgent(AgentType.PI).hiddenToolNames)
    }
}
