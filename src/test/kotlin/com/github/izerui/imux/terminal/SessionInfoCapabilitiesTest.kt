package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiReportType
import com.github.izerui.imux.session.PiSessionReport
import com.github.izerui.imux.session.SessionUsage
import org.junit.Assert.*
import org.junit.Test

class SessionInfoCapabilitiesTest {
    @Test
    fun `服务下按工具显示主对话与子代理次数且未调用项不是未知`() {
        val name = "mcp__idea__read_file"
        val pages = sessionInfoPages(AgentType.CODEX, SessionUsage(
            toolCalls = mapOf(name to 9, "exec_command" to 4), subagentToolCalls = mapOf(name to 2)
        ), null, listOf(InfoRow("idea")), mapOf("idea" to listOf("read_file", "build_project")))
        val rows = pages[0].rows.single().children!!.rows.associateBy { it.title }
        assertEquals(InfoCalls(9, 2), rows.getValue(name).calls)
        assertTrue(rows.getValue(name).detail.isNotBlank())
        assertEquals(InfoCalls(0), rows.getValue("mcp__idea__build_project").calls)
        assertEquals("exec_command", pages[2].rows.single().title)
        assertEquals(InfoCalls(4), pages[2].rows.single().calls)
    }

    @Test
    fun `技能调用未知和确切次数区分显示`() {
        val usage = SessionUsage(skills = listOf("design"), skillsReported = true)
        fun row(data: SessionUsage) = sessionInfoPages(AgentType.CLAUDE, data, null, emptyList())[1].rows.single()
        assertNull(row(usage).calls)
        assertEquals(InfoCalls(2, 1), row(usage.copy(skillCalls = mapOf("design" to 2),
            subagentSkillCalls = mapOf("design" to 1))).calls)
    }
    @Test
    fun `三个 CLI 没有上报时仍能展开本标签挂载的三个服务目录`() = kotlinx.coroutines.runBlocking {
        val providers = linkedMapOf(
            com.github.izerui.imux.bridge.mcp.MobileLaunchContributor() to "imux_mobile",
            com.github.izerui.imux.sessiontools.SessionLaunchContributor() to "imux_session",
            com.github.izerui.imux.code.CodeLaunchContributor() to "imux_code",
        )
        val tab = TerminalLaunchContributions.prepareEach(providers.keys.toList(), 1000) { provider ->
            val name = providers.entries.single { it.key === provider }.value
            TerminalLaunchContribution(listOf(com.github.izerui.imux.launch.TerminalMcpServer(name, "http://127.0.0.1", "TOKEN")))
        }
        for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)) {
            val pages = sessionInfoPages(agent, SessionUsage(), null, tab.servers.map { InfoRow(it.name) }, tab.toolCatalogs)
            val rows = pages.first().rows.associate { row -> row.title to row.children!!.rows.map { it.title } }
            assertTrue(agent.name, "mcp__imux_mobile__send_file" in rows.getValue("imux_mobile"))
            assertTrue(agent.name, "mcp__imux_session__report_progress" in rows.getValue("imux_session"))
            assertTrue(agent.name, "mcp__imux_code__find_references" in rows.getValue("imux_code"))
            assertFalse(agent.name, pages.last().reported)
        }
    }

    @Test
    fun `Pi 只上报部分工具时仍显示服务目录且不重计`() {
        val pages = sessionInfoPages(AgentType.PI, SessionUsage(), report(listOf("bash", "mcp__idea__read_file", "mcp__idea__extra")),
            listOf(InfoRow("idea")), mapOf("idea" to listOf("read_file", "build_project")))
        assertEquals(listOf("mcp__idea__build_project", "mcp__idea__extra", "mcp__idea__read_file"),
            pages.first().rows.single().children!!.rows.map { it.title })
        assertEquals(listOf("bash"), pages.last().rows.map { it.title })
    }

    private fun report(tools: List<String>?) = PiSessionReport(
        PiReportType.USER_MESSAGE, "tab", "session", "/project", activeTools = tools,
    )

    @Test
    fun `三个 CLI 使用相同分组且未知工具清单不显示零`() {
        for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)) {
            val pages = sessionInfoPages(agent, SessionUsage(), null, listOf(InfoRow("idea")))
            assertEquals(agent.name, listOf("MCP", msg("skills"), msg("otherTools")), pages.map { it.name })
            assertFalse(agent.name, pages[2].reported)
            assertEquals(agent.name, "session.info.toolsUnknown", pages[2].emptyKey)
            val tools = pages[0].rows.single().children!!
            assertFalse(agent.name, tools.reported)
            assertEquals(agent.name, "session.info.toolsUnknown", tools.emptyKey)
        }
    }

    @Test
    fun `Pi 工具按服务归类并从其他工具中去重排除`() {
        val pages = sessionInfoPages(AgentType.PI, SessionUsage(), report(listOf(
            "bash", "mcp__idea__read_file", "edit", "mcp__idea__read_file",
            "mcp__imux_code__find_references", "bash",
        )), listOf(InfoRow("idea"), InfoRow("imux_code")))
        assertEquals(listOf("bash", "edit"), pages[2].rows.map { it.title })
        assertEquals(listOf("mcp__idea__read_file"), pages[0].rows[0].children!!.rows.map { it.title })
        assertEquals(listOf("mcp__imux_code__find_references"), pages[0].rows[1].children!!.rows.map { it.title })
        assertTrue(pages[2].reported)
    }

    @Test
    fun `未由插件配置的 MCP 工具仍归到对应服务且不伪称已配置`() {
        val pages = sessionInfoPages(AgentType.PI, SessionUsage(), report(listOf("mcp__external__query")), emptyList())
        val service = pages[0].rows.single()
        assertEquals("external", service.title)
        assertEquals("", service.status)
        assertEquals("mcp__external__query", service.children!!.rows.single().title)
        assertTrue(pages[2].rows.isEmpty())
        assertTrue(pages[2].reported)
    }

    @Test
    fun `外部服务保留会话记录中的调用次数`() {
        val pages = sessionInfoPages(AgentType.PI, SessionUsage(mcpCalls = mapOf("external" to 3)),
            report(listOf("mcp__external__query")), emptyList())
        assertEquals(InfoCalls(3), pages[0].rows.single().calls)
        assertEquals(ImuxBundle.message("session.info.mcpCalls", 3), pages[0].rows.single().status)
    }

    @Test
    fun `Pi 明确报告空清单后服务工具和其他工具显示为空`() {
        val pages = sessionInfoPages(AgentType.PI, SessionUsage(), report(emptyList()), listOf(InfoRow("idea")))
        assertTrue(pages[0].rows.single().children!!.reported)
        assertEquals("session.info.toolsEmpty", pages[0].rows.single().children!!.emptyKey)
        assertTrue(pages[2].reported)
        assertTrue(pages[2].rows.isEmpty())
        assertEquals("session.info.toolsEmpty", pages[2].emptyKey)
    }

    @Test
    fun `Claude 与 Codex 不把调用记录或残留 Pi 报告当成当前工具清单`() {
        for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX)) {
            val pages = sessionInfoPages(agent, SessionUsage(mcpCalls = mapOf("idea" to 9)),
                report(listOf("bash", "mcp__idea__read_file")), listOf(InfoRow("idea")))
            assertFalse(agent.name, pages[0].rows.single().children!!.reported)
            assertFalse(agent.name, pages[2].reported)
            assertTrue(agent.name, pages[2].rows.isEmpty())
        }
    }

    @Test
    fun `技能描述路径和服务失败提示在统一分类后保留`() {
        for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)) {
            val usage = SessionUsage(skills = listOf("review", "review"), skillsReported = true,
                skillDescriptions = mapOf("review" to "Check changes"), skillLocations = mapOf("review" to "/skills/review"))
            val service = InfoRow("idea", status = "Configured", calls = InfoCalls(2, 1))
            val failure = InfoRow("Unavailable service", detail = "Retry", failed = true)
            val pages = sessionInfoPages(agent, usage, null, listOf(service, failure))
            assertEquals(agent.name, service.calls, pages[0].rows[0].calls)
            assertEquals(agent.name, service.status, pages[0].rows[0].status)
            assertEquals(agent.name, failure, pages[0].rows[1])
            assertEquals(agent.name, listOf(InfoRow("review", "Check changes", location = "/skills/review")), pages[1].rows)
            assertTrue(agent.name, pages[1].reported)
        }
    }

    private fun msg(key: String) = ImuxBundle.message("session.info.$key")
}
