package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.time.Instant

/**
 * 只在一轮进行中才认得出的会话：第一次没认上，之后每有新动静再探一次。
 * 现有三家都随时认得出，这里把 Codex 当成「只在干活时认得出」来走补探那条路。
 */
class WorkingOnlyClaimsTest {
    private val t0 = Instant.parse("2026-12-17T10:00:00Z")
    private val sessions = HashMap<String, AgentSession>()

    private fun session(id: String, at: Instant, agent: AgentType = AgentType.CODEX) {
        sessions[id] = AgentSession(id, id, agent, at, t0, Path.of("$id.jsonl"))
    }

    private fun claims(maxRetries: Int = 5) = WorkingOnlyClaims(maxRetries) { it == AgentType.CODEX }

    @Test
    fun `随时认得出的家一条也不记，也不去取已绑定的会话`() {
        val claims = WorkingOnlyClaims()
        session("c", t0, AgentType.CLAUDE)
        var asked = false
        assertTrue(claims.update(listOf("c"), sessions::get) { asked = true; emptySet() }.isEmpty())
        session("c", t0.plusSeconds(10), AgentType.CLAUDE)
        assertTrue(claims.update(emptyList(), sessions::get) { asked = true; emptySet() }.isEmpty())
        assertFalse("现有三家走不到补探，连已绑定的会话都不取", asked)
    }

    @Test
    fun `第一次没认上，之后又有新动静时要求再探一次`() {
        val claims = claims()
        session("f", t0)
        assertTrue("刚出现的那一轮由正常的探测负责", claims.update(listOf("f"), sessions::get) { emptySet() }.isEmpty())
        assertTrue("没有新动静不再探", claims.update(emptyList(), sessions::get) { emptySet() }.isEmpty())
        session("f", t0.plusSeconds(30))
        assertEquals(listOf("f"), claims.update(emptyList(), sessions::get) { emptySet() })
    }

    @Test
    fun `认上之后不再补探`() {
        val claims = claims()
        session("f", t0)
        claims.update(listOf("f"), sessions::get) { emptySet() }
        session("f", t0.plusSeconds(30))
        assertTrue(claims.update(emptyList(), sessions::get) { setOf("f") }.isEmpty())
        session("f", t0.plusSeconds(60))
        assertTrue("已经不记了", claims.update(emptyList(), sessions::get) { emptySet() }.isEmpty())
    }

    @Test
    fun `会话消失后不再补探`() {
        val claims = claims()
        session("f", t0)
        claims.update(listOf("f"), sessions::get) { emptySet() }
        sessions.remove("f")
        assertTrue(claims.update(emptyList(), sessions::get) { emptySet() }.isEmpty())
        session("f", t0.plusSeconds(30))
        assertTrue("已经不记了", claims.update(emptyList(), sessions::get) { emptySet() }.isEmpty())
    }

    @Test
    fun `补探有上限：永远认不上的会话不会一直去翻进程表`() {
        val claims = claims(maxRetries = 2)
        session("f", t0)
        claims.update(listOf("f"), sessions::get) { emptySet() }
        session("f", t0.plusSeconds(10))
        assertEquals(listOf("f"), claims.update(emptyList(), sessions::get) { emptySet() })
        session("f", t0.plusSeconds(20))
        assertEquals(listOf("f"), claims.update(emptyList(), sessions::get) { emptySet() })
        session("f", t0.plusSeconds(30))
        assertTrue("两次用完", claims.update(emptyList(), sessions::get) { emptySet() }.isEmpty())
    }
}
