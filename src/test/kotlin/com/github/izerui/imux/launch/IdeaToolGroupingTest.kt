package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.shell.ShellDialect
import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * IDEA 工具分不分组（常用的直接给、其余搜索）：启动准备时按各家固定的方式定一次（[prepareIdeaTools]），启动前不查 CLI 版本。
 * Codex 新旧都分组、启动时也不查版本（理由见 [CodexLaunchFormat.mcpArgument]）；Pi 由扩展在 pi 里读自己的版本（见 PiIdeaMcpBehaviorTest）。
 */
class IdeaToolGroupingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val idea = IdeaMcpEndpoint(64342, "/workspace")

    /** 跑 [runWithFakeCodex] 时假 codex 被问过 `--version` 就留下这个文件。 */
    private var versionAsked: File? = null

    /**
     * 在 POSIX shell 里跑 [script]，PATH 里放一个假的 `codex`：`--version` 报 [version] 并留下记号（[versionAsked]），`--help` 报空，
     * 其余调用把收到的参数逐行打出来。返回假 codex 收到的参数。
     */
    private fun runWithFakeCodex(script: String, version: String): List<String> {
        val bin = tmp.newFolder()
        val asked = File(bin, "version-asked").also { versionAsked = it }
        File(bin, "codex").apply {
            writeText(
                "#!/bin/sh\n" +
                    "case \"\$1\" in --version) : > '${asked.absolutePath}'; echo 'codex-cli $version'; exit 0;; --help) exit 0;; esac\n" +
                    "for a in \"\$@\"; do printf 'ARG:%s\\n' \"\$a\"; done\n",
            )
            setExecutable(true)
        }
        val process = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).apply {
            environment()["PATH"] = "${bin.absolutePath}:/usr/bin:/bin"
        }.start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("/bin/sh 没有在 10 秒内结束：$output", process.waitFor(10, TimeUnit.SECONDS))
        return output.lines().filter { it.startsWith("ARG:") }.map { it.removePrefix("ARG:") }
    }

    private fun List<String>.grouped(): Boolean = any { it.startsWith("mcp_servers.idea_more.") }

    /** 先前启动时跑 `codex --version` 挑分组还是整组，卡住就起不来；现在新旧都分组，启动路径上不再有这个外部命令。 */
    @Test
    fun `交互标签、后台一次性任务、结对审查三处的 Codex 命令新旧版本都分两份，启动时不查版本`() {
        Assume.assumeFalse(SystemInfo.isWindows)
        val plan = prepareIdeaTools(AgentType.CODEX, idea)
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, plan.listing)
        val config = com.github.izerui.imux.agent.AgentMcpConfig(plan.endpoint, "引导", null, toolListing = plan.listing)
        val scripts = mapOf(
            "交互标签" to launchCommand("/bin/sh", AgentType.CODEX, plan.listing, null, ideaMcp = plan.endpoint).last(),
            "后台一次性任务" to com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/sh", AgentType.CODEX, "/workspace", config).command.last(),
            "结对审查" to com.github.izerui.imux.peer.peerCliCommand("/bin/sh", AgentType.CODEX, plan.listing, "/workspace", ideaMcp = plan.endpoint).last(),
        )
        for ((entry, script) in scripts) {
            for (version in listOf("0.179.0", "0.150.0")) {
                val received = runWithFakeCodex(script, version)
                assertTrue("$entry $version：分两份", received.grouped())
                assertTrue("$entry $version：idea 只开放常用的", received.any { it.startsWith("mcp_servers.idea.enabled_tools=") })
                assertFalse("$entry $version：没跑 codex --version", versionAsked!!.exists())
            }
        }
    }

    @Test
    fun `Claude、Codex、Pi、Freehand 的启动命令里都不查版本`() {
        // 各家按自己正常的方式准备；Claude 给一份能分组的清单，让它也走分组那条路
        fun command(plan: IdeaToolPlan, agent: AgentType) = launchCommand("/bin/zsh", agent, plan.listing, null, ideaMcp = plan.endpoint).last()
        fun command(agent: AgentType) = command(prepareIdeaTools(agent, idea), agent)
        val claude = prepareIdeaTools(AgentType.CLAUDE, idea) { it.splitFor(setOf("search_symbol", "analyze_calls")) }
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, claude.listing)
        assertFalse("Claude", command(claude, AgentType.CLAUDE).contains("--version"))
        assertFalse("Codex", command(AgentType.CODEX).contains("--version"))
        assertFalse("Codex PowerShell", launchCommand("powershell.exe", AgentType.CODEX, McpToolListing.COMMON_THEN_SEARCH, null, ideaMcp = idea).last().contains("--version"))
        assertFalse("Pi", command(AgentType.PI).contains("--version"))
        assertFalse("Freehand", command(AgentType.FREEHAND).contains("--version"))
    }

    /** Pi 的版本由扩展在 pi 里读：imux 不查，总把名单和最低版本交给扩展（扩展怎么用见 PiIdeaMcpBehaviorTest）。 */
    @Test
    fun `Pi 启动时总给常用名单和认分组的最低版本`() {
        val plan = prepareIdeaTools(AgentType.PI, idea)
        val env = launchEnvironment(AgentType.PI, "tab-1", plan.listing, ideaMcp = plan.endpoint)
        assertEquals(IDEA_DIRECT_TOOLS, JsonParser.parseString(env.getValue("IMUX_IDEA_MCP_DIRECT_TOOLS")).asJsonArray.map { it.asString })
        assertEquals(PiLaunchFormat.commonToolsSince, env["IMUX_IDEA_MCP_DIRECT_SINCE"])
    }

    @Test
    fun `Claude 按实际清单排除重复工具，新建和续聊沿用同一个工程`() {
        val plan = prepareIdeaTools(AgentType.CLAUDE, idea) {
            assertEquals(idea, it)
            it.splitFor(setOf("search_symbol", "lint_files", "future_tool", "analyze_calls"))
        }
        assertEquals(listOf("analyze_calls", "future_tool"), plan.endpoint?.deferredTools)
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, plan.listing)
        val command = launchCommand("/bin/zsh", AgentType.CLAUDE, plan.listing, null,
            ideaMcp = plan.endpoint, initialPrompt = "查代码").last()
        val servers = JsonParser.parseString(command.substringAfter("--mcp-config '").substringBefore("' --disallowedTools"))
            .asJsonObject.getAsJsonObject("mcpServers")
        val direct = servers.getAsJsonObject("idea")
        val more = servers.getAsJsonObject("idea_more")
        assertTrue(direct["alwaysLoad"].asBoolean)
        assertFalse(more["alwaysLoad"].asBoolean)
        assertEquals(idea.url, direct["url"].asString)
        assertEquals(idea.url, more["url"].asString)
        assertEquals("/workspace", more.getAsJsonObject("headers")[IDEA_MCP_PROJECT_HEADER].asString)
        assertEquals(direct["headers"], more["headers"])
        assertTrue(command.contains(" --disallowedTools mcp__idea__analyze_calls mcp__idea__future_tool "))
        assertFalse(command.contains("mcp__idea__search_symbol"))
        assertTrue(command.contains("mcp__idea_more__search_symbol"))
        assertTrue(command.contains("mcp__idea_more__lint_files"))
        assertFalse(command.contains("mcp__idea_more__future_tool"))
        assertTrue(command.contains(" -- '查代码'"))
        val resume = launchCommand("powershell.exe", AgentType.CLAUDE, plan.listing, "abc", ideaMcp = plan.endpoint).last()
        assertTrue(resume.contains("--resume"))
        assertTrue(resume.contains("mcp__idea__future_tool"))
        assertTrue(resume.contains("mcp__idea_more__search_symbol"))
        val resumeJson = resume.substringAfter("\$imuxNativeArgument = ('").substringBefore("'); if (")
            .replace("' + [char]34 + '", "\"")
        val resumed = JsonParser.parseString(resumeJson).asJsonObject.getAsJsonObject("mcpServers")
        assertEquals("/workspace", resumed.getAsJsonObject("idea").getAsJsonObject("headers")[IDEA_MCP_PROJECT_HEADER].asString)
        assertEquals("/workspace", resumed.getAsJsonObject("idea_more").getAsJsonObject("headers")[IDEA_MCP_PROJECT_HEADER].asString)
        val config = com.github.izerui.imux.agent.AgentMcpConfig(plan.endpoint, "引导", null, toolListing = plan.listing)
        val background = com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.CLAUDE, "/workspace", config)
        assertTrue(background.command.last().contains("mcp__idea__future_tool"))
        assertTrue(background.command.last().contains("mcp__idea_more__search_symbol"))
    }

    @Test
    fun `Claude 清单不可用时保留单服务，关掉注入后不读清单`() {
        for (names in listOf(null, emptySet(), setOf("search_symbol", "bad;name"), setOf("search_symbol"))) {
            val plan = prepareIdeaTools(AgentType.CLAUDE, idea) { it.splitFor(names.orEmpty()) }
            assertEquals(McpToolListing.EVERY_TOOL, plan.listing)
            val guidance = com.github.izerui.imux.settings.agentGuidance(true, true, true, listing = plan.listing)!!
            assertTrue(guidance.contains("工具已在你的列表里，直接调用"))
            assertFalse(guidance.contains("先用工具搜索"))
            val command = launchCommand("/bin/zsh", AgentType.CLAUDE, plan.listing, null, ideaMcp = plan.endpoint).last()
            assertTrue(command.contains(idea.url))
            assertFalse(command.contains("idea_more"))
            assertFalse(command.contains("--disallowedTools"))
        }
        val off = prepareIdeaTools(AgentType.CLAUDE, null) { error("不应读取清单") }
        assertNull(ideaMcpCliArgument(ShellDialect.POSIX, AgentType.CLAUDE, off.listing, off.endpoint, null))
    }

    @Test
    fun `Codex、Pi 和 Freehand 在启动准备阶段不读取完整清单`() {
        fun plan(agent: AgentType) = prepareIdeaTools(agent, idea)
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_SEARCH), plan(AgentType.CODEX))
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_SEARCH), plan(AgentType.PI))
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_COMMAND), plan(AgentType.FREEHAND))
    }

    @Test
    fun `后台调用拿配置里定好的那一个结果，与引导词一致`() {
        val config = com.github.izerui.imux.agent.AgentMcpConfig(idea, "引导", null, toolListing = McpToolListing.EVERY_TOOL)
        val codex = com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.CODEX, "/workspace", config)
        assertFalse("按配置整组给：不写分组那份", codex.command.last().contains("idea_more"))
        val pi = com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.PI, "/workspace", config)
        assertNull("按配置整组给：不给名单", pi.environment["IMUX_IDEA_MCP_DIRECT_TOOLS"])
    }

    /**
     * 每次启动只定一次：交互标签在 TerminalHost 的后台准备阶段定、记在标签上，后台调用在建配置时定、记在配置里，
     * 拼命令、环境变量、引导词都读这一个值。
     */
    @Test
    fun `交互标签、一次性任务、结对审查都经统一入口定分组方式`() {
        fun calls(path: String) = Regex("""\bconfiguredIdeaTools\(""")
            .findAll(com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()
        assertEquals("terminal/TerminalHost.kt", 1, calls("terminal/TerminalHost.kt"))
        assertEquals("agent/OneShotAgentCommand.kt", 1, calls("agent/OneShotAgentCommand.kt"))
        assertEquals("peer/PeerCoordinator.kt", 1, calls("peer/PeerCoordinator.kt"))
    }
}
