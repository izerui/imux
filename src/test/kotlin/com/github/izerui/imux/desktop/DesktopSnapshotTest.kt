package com.github.izerui.imux.desktop

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.progress.ProgressEndReason
import com.github.izerui.imux.progress.ProgressSnapshot
import com.github.izerui.imux.progress.TurnProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopSnapshotTest {

    private fun facts(
        title: String? = "修 bug",
        running: Boolean = false,
        progress: ProgressSnapshot = ProgressSnapshot(),
        agent: AgentType = AgentType.CLAUDE,
    ) = TabFacts(tabId = "tab-1", key = "0123456789abcdef", agent = agent, title = title, running = running, unread = true, progress = progress)

    @Test
    fun `等待中的标签映射为 waiting 并带进度`() {
        val view = sessionViewOf(
            facts(
                running = true,
                progress = ProgressSnapshot(
                    reportedAt = 5L, progress = TurnProgress(40, "跑测试"), waiting = true,
                    endReason = ProgressEndReason.INTERRUPTED,
                ),
            ),
        )
        assertEquals(DesktopState.WAITING, view.state)
        assertEquals(40, view.percent)
        assertEquals("跑测试", view.message)
        assertEquals(5L, view.reportedAt)
        assertEquals("interrupted", view.lastTurn)
        assertEquals("tab-1", view.tabId)
        assertEquals("claude", view.agent)
        assertTrue(view.unread)
    }

    /** 新开、还没起标题的会话不能在菜单栏里显示成空白行。 */
    @Test
    fun `无标题标签用默认标题`() {
        val defaultTitle = { shortKey: String -> "Session $shortKey" }
        assertEquals("Session 01234567", sessionViewOf(facts(title = null), defaultTitle).title)
        assertEquals("Session 01234567", sessionViewOf(facts(title = " "), defaultTitle).title)
        assertEquals("修 bug", sessionViewOf(facts(), defaultTitle).title)
    }

    @Test
    fun `运行中但不等待映射为 working，空闲映射为 idle`() {
        assertEquals(DesktopState.WORKING, sessionViewOf(facts(running = true)).state)
        val idle = sessionViewOf(facts(running = false))
        assertEquals(DesktopState.IDLE, idle.state)
        assertNull(idle.percent)
    }

    @Test
    fun `codex 与 pi 的标签用各自的 CLI 名`() {
        assertEquals("codex", sessionViewOf(facts(agent = AgentType.CODEX)).agent)
        assertEquals("pi", sessionViewOf(facts(agent = AgentType.PI)).agent)
    }
}
