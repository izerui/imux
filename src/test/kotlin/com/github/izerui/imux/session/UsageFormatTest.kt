package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 会话信息的「工具」页按 [UsageFormat.hiddenToolNames] 过滤：Claude 的 Skill 调用另有「技能」页，工具页再列一遍就重复了；
 * 别家没有这个工具，不该被隐去任何东西。这里只钉住取值，页面本身的过滤没有单独的测试。
 */
class UsageFormatTest {
    @Test
    fun `三家里只有 Claude 的隐藏工具名含 Skill`() {
        assertEquals(setOf("Skill"), UsageFormat.forAgent(AgentType.CLAUDE).hiddenToolNames)
        assertEquals(emptySet<String>(), UsageFormat.forAgent(AgentType.CODEX).hiddenToolNames)
        assertEquals(emptySet<String>(), UsageFormat.forAgent(AgentType.PI).hiddenToolNames)
    }
}
