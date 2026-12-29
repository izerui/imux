package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.SessionMetadata
import com.github.izerui.imux.session.SessionUpdate
import com.github.izerui.imux.launch.preassignedSessionId
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 标签页标题原先只在「新建会话绑定到真实 id」那一刻写一次，此后再也不更新。
 * 于是 CLI 事后生成的标题（claude 的 ai-title、codex 写进 sqlite 的标题）只进列表，
 * 标签页一直挂着最初那个——常常是 `# AGENTS.md instructions for …` 这类注入内容。
 */
class TabTitleSyncTest {
    private val tags = SessionMetadata()

    @Test fun `悬停时创建者另起一行并按纯文本展示`() {
        val tooltip = withCreator(HtmlChunk.text("[测试] 登录"), "创建者：<调度> (Codex)").toString()
        assertTrue(tooltip.startsWith("[测试] 登录<br"))
        assertTrue(tooltip.endsWith("创建者：&lt;调度&gt; (Codex)"))
    }

    @Test fun `Claude 和 Pi 预分配编号后在首次扫描前关闭，恢复时标签仍在`() {
        val provider = AgentTerminalTabTitleProvider()
        for (agent in listOf(AgentType.CLAUDE, AgentType.PI)) {
            val id = checkNotNull(preassignedSessionId(agent))
            val file = AgentTerminalVirtualFile("新会话", proxy(), "pending-1", agent, "tab-1", id)
            tags.update(file.tagKey, SessionUpdate(tags = listOf("后端")))
            assertEquals(agent.cli, "[后端] 新会话", provider.getEditorTabTitle(proxy(), file))
            tags.closed(file.sessionKey)
            val xml = XmlSerializer.serialize(tags.state)
            val restored = SessionMetadata().apply { loadState(XmlSerializer.deserialize(xml, SessionMetadata.State::class.java)) }
            assertEquals(agent.cli, listOf("后端"), restored[id])
            assertTrue(agent.cli, restored["pending-1"].isEmpty())
        }
    }

    @Test
    fun `标签页展开多个标签，过长时保留标题，悬停读全文，清空后复原`() {
        val file = AgentTerminalVirtualFile(name = "项目调度", terminalView = proxy(), sessionKey = "s1",
            agentType = AgentType.CLAUDE, tabId = "tab-1")
        val provider = AgentTerminalTabTitleProvider()
        tags.update("s1", SessionUpdate(tags = listOf("指挥官", "项目负责人")))
        assertEquals("[指挥官,项目负责人] 项目调度", provider.getEditorTabTitle(proxy(), file))
        tags.update("s1", SessionUpdate(tags = listOf("指挥官", "项目负责人", "测试组负责人")))
        assertEquals("[指挥官,项目负责人,测试…] 项目调度", provider.getEditorTabTitle(proxy(), file))
        assertEquals("[指挥官,项目负责人,测试组负责人] 项目调度", provider.getEditorTabTooltipHtml(proxy(), file).toString())
        tags.update("s1", SessionUpdate(tags = emptyList()))
        assertEquals("项目调度", provider.getEditorTabTitle(proxy(), file))
    }

    @Test
    fun `状态栏使用原始文件名而标签标题与 hover 保持简洁`() {
        val file =
            AgentTerminalVirtualFile(
                name = "创建时标题",
                terminalView = proxy(),
                sessionKey = "s1",
                agentType = AgentType.CODEX,
                tabId = "tab-1",
            )
        file.tabTitle = "更新后的标题"
        val provider = AgentTerminalTabTitleProvider()

        assertEquals("创建时标题", file.name)
        assertEquals("更新后的标题", provider.getEditorTabTitle(proxy(), file))
        assertEquals("更新后的标题", provider.getEditorTabTooltipHtml(proxy(), file)?.toString())
    }

    @Test
    fun `状态栏不使用 Agent 前缀`() {
        AgentType.entries.forEach { agentType ->
            val file =
                AgentTerminalVirtualFile(
                    name = "会话标题",
                    terminalView = proxy(),
                    sessionKey = agentType.cli,
                    agentType = agentType,
                    tabId = "tab-${agentType.cli}",
                )

            assertEquals("会话标题", file.name)
        }
    }

    @Test
    fun `标题变了的标签页要更新`() {
        val stale = staleTabTitles(
            current = mapOf("s1" to "# AGENTS.md instructions for /path <I…"),
            latestTitleOf = { "分析工程结构" },
        )

        assertEquals(mapOf("s1" to "分析工程结构"), stale)
    }

    /** 每次扫描都会调到这里，标题没变还去刷新就是白费 EDT。 */
    @Test
    fun `标题没变的不参与更新`() {
        val stale = staleTabTitles(
            current = mapOf("s1" to "分析工程结构"),
            latestTitleOf = { "分析工程结构" },
        )

        assertTrue(stale.isEmpty())
    }

    /** 新建会话尚未绑定时标签页记在合成 key 下，查不到会话，保持原样。 */
    @Test
    fun `查不到会话的标签页保持原样`() {
        val stale = staleTabTitles(
            current = mapOf("pending-0" to "新会话"),
            latestTitleOf = { null },
        )

        assertTrue(stale.isEmpty())
    }

    @Test
    fun `多个标签页里只挑出变化的那个`() {
        val latest = mapOf("s1" to "旧标题", "s2" to "新标题")
        val stale = staleTabTitles(
            current = mapOf("s1" to "旧标题", "s2" to "占位"),
            latestTitleOf = latest::get,
        )

        assertEquals(mapOf("s2" to "新标题"), stale)
    }

    /** 标题为空不该把标签页刷成空白，那还不如留着旧的。 */
    @Test
    fun `空标题不覆盖已有标题`() {
        val stale = staleTabTitles(
            current = mapOf("s1" to "分析工程结构"),
            latestTitleOf = { "" },
        )

        assertTrue(stale.isEmpty())
    }

    private inline fun <reified T> proxy(): T =
        Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getService" -> tags
                "toString" -> "test ${T::class.java.simpleName}"
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                else -> error("Unexpected ${T::class.java.simpleName}.${method.name}")
            }
        } as T
}
