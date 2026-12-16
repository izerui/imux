package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 消息导航靠树键名把对话串成当前分支，结对靠工具调用行判断助手是不是还在干活。
 * 认错一家的键名，导航会把分支接错；认错工具调用，结对会把还在跑的一轮当成说完了。
 */
class ConversationFormatFactoryTest {
    private fun format(agent: AgentType) = ConversationRecordFormat.forAgent(agent)

    @Test
    fun `三家的工具调用行识别各按本家字面`() {
        val claudeCall = """{"type":"assistant","message":{"content":[{"type":"tool_use","name":"Bash"}]}}"""
        val piCall = """{"type":"message","message":{"content":[{"type":"toolCall","name":"bash"}]}}"""
        assertTrue(format(AgentType.CLAUDE).isToolCallLine(claudeCall))
        assertFalse(format(AgentType.CLAUDE).isToolCallLine(piCall))
        assertTrue(format(AgentType.PI).isToolCallLine(piCall))
        assertFalse(format(AgentType.PI).isToolCallLine(claudeCall))
        val codexCall = """{"timestamp":"t","type":"response_item","payload":{"type":"function_call","name":"shell"}}"""
        val codexLate = """{"timestamp":"${"x".repeat(220)}","type":"response_item","payload":{"type":"function_call","name":"shell"}}"""
        assertTrue(format(AgentType.CODEX).isToolCallLine(codexCall))
        assertFalse(format(AgentType.CODEX).isToolCallLine(codexLate))
    }

    @Test
    fun `三家的树键名各不相同，Codex 没有树`() {
        assertEquals(TreeKeys("uuid", "parentUuid"), format(AgentType.CLAUDE).treeKeys)
        assertEquals(TreeKeys("id", "parentId"), format(AgentType.PI).treeKeys)
        assertNull(format(AgentType.CODEX).treeKeys)
    }

    @Test
    fun `只有 Pi 的 session 行按线性记录接收`() {
        assertTrue(format(AgentType.PI).isLinearRecordType("session"))
        assertFalse(format(AgentType.PI).isLinearRecordType("message"))
        assertFalse(format(AgentType.CLAUDE).isLinearRecordType("session"))
        assertFalse(format(AgentType.CODEX).isLinearRecordType("session"))
    }
}
