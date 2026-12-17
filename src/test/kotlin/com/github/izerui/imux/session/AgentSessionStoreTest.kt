package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.time.LocalDate

/**
 * 会话面板的列表与会话库监听都按「每家一份会话库」取，不点名哪一家。
 * 这里钉住每家会话库盯的目录各按本家规则，以及 [AgentSessionStore.all] 给每家都配了一份。
 */
class AgentSessionStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val project = "/Users/demo/proj"
    private val today = LocalDate.of(2026, 8, 1)

    private fun homes(): AgentHomes {
        val root = tmp.root.toPath()
        return AgentHomes(
            claude = root.resolve("claude"),
            codex = root.resolve("codex"),
            codexSqlite = null,
            piAgent = root.resolve("pi").resolve("agent"),
            piSessions = null,
            freehand = root.resolve("freehand"),
        )
    }

    private fun dirs(agent: AgentType): List<Path> = AgentSessionStore.forAgent(agent, homes()).watchedDirs(project, today)

    @Test
    fun `Claude 盯本项目的会话目录`() {
        assertEquals(listOf(homes().claude.resolve("projects").resolve("-Users-demo-proj")), dirs(AgentType.CLAUDE))
    }

    @Test
    fun `Codex 盯今天和昨天的日期目录，月初借位到上个月最后一天`() {
        val sessions = homes().codex.resolve("sessions")
        assertEquals(
            listOf(sessions.resolve("2026").resolve("08").resolve("01"), sessions.resolve("2026").resolve("07").resolve("31")),
            dirs(AgentType.CODEX),
        )
    }

    @Test
    fun `Pi 盯本项目的会话目录`() {
        assertEquals(
            listOf(homes().piAgent.resolve("sessions").resolve("--Users-demo-proj--")),
            dirs(AgentType.PI),
        )
    }

    @Test
    fun `每个智能体都配了一份会话库，顺序同智能体列表`() {
        val all = AgentSessionStore.all(homes())
        assertEquals(AgentType.entries.size, all.size)
        AgentType.entries.forEachIndexed { index, agent ->
            assertEquals(agent.name, AgentSessionStore.forAgent(agent, homes())::class, all[index]::class)
        }
    }
}
