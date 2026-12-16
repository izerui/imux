package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话正文里三家各自的特例。标题、消息导航、结对都靠它挑「用户说的话」：
 * 特例判错一条，那条注入内容或元消息就会被当成用户的话拿去起标题、当任务。
 */
class TranscriptMessageAgentRulesTest {
    private fun read(line: String, agent: AgentType) = transcriptMessage(line, agent, 1000)

    @Test
    fun `Claude 的 api-request-blob 行不算对话消息`() {
        assertNull(read("""{"type":"api-request-blob","message":{"role":"user","content":"hi"}}""", AgentType.CLAUDE))
        assertNotNull(read("""{"type":"user","message":{"role":"user","content":"hi"}}""", AgentType.CLAUDE))
    }

    @Test
    fun `Claude 的 isMeta 用户消息标为终端不显示`() {
        assertTrue(read("""{"type":"user","isMeta":true,"message":{"role":"user","content":"hi"}}""", AgentType.CLAUDE)!!.hiddenFromTerminal)
        assertFalse(read("""{"type":"user","message":{"role":"user","content":"hi"}}""", AgentType.CLAUDE)!!.hiddenFromTerminal)
    }

    @Test
    fun `Claude 的 isCompactSummary 用户消息标为压缩摘要`() {
        assertTrue(read("""{"type":"user","isCompactSummary":true,"message":{"role":"user","content":"摘要"}}""", AgentType.CLAUDE)!!.compactSummary)
    }

    @Test
    fun `Codex 只读 response_item 并丢掉开头注入的 AGENTS 说明`() {
        val injected = """{"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"# AGENTS.md instructions for /p"}]}}"""
        val normal = """{"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"修一下"}]}}"""
        val event = """{"type":"event_msg","payload":{"role":"user","content":[{"type":"input_text","text":"修一下"}]}}"""
        assertNull(read(injected, AgentType.CODEX))
        assertEquals("修一下", read(normal, AgentType.CODEX)!!.text)
        assertNull(read(event, AgentType.CODEX))
    }

    @Test
    fun `Pi 取顶层 message，不看行类型`() {
        assertEquals("ok", read("""{"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"ok"}]}}""", AgentType.PI)!!.text)
        assertEquals("ok", read("""{"type":"whatever","message":{"role":"assistant","content":[{"type":"text","text":"ok"}]}}""", AgentType.PI)!!.text)
    }

    @Test
    fun `isMeta 与 isCompactSummary 只对 Claude 生效`() {
        val pi = read("""{"type":"message","isMeta":true,"isCompactSummary":true,"message":{"role":"user","content":"hi"}}""", AgentType.PI)!!
        assertFalse(pi.hiddenFromTerminal)
        assertFalse(pi.compactSummary)
        val codex = read("""{"type":"response_item","isMeta":true,"isCompactSummary":true,"payload":{"role":"user","content":"hi"}}""", AgentType.CODEX)!!
        assertFalse(codex.hiddenFromTerminal)
        assertFalse(codex.compactSummary)
    }

    @Test
    fun `AGENTS 说明的注入规则只对 Codex 生效`() {
        val claude = """{"type":"user","message":{"role":"user","content":"# AGENTS.md instructions for /p"}}"""
        val pi = """{"type":"message","message":{"role":"user","content":"# AGENTS.md instructions for /p"}}"""
        assertNotNull(read(claude, AgentType.CLAUDE))
        assertNotNull(read(pi, AgentType.PI))
    }
}
