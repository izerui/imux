package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.shell.ShellDialect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 测试里定下某家 CLI 的版本（null 为查不出），跑完清掉，不影响别的测试。 */
internal fun <T> withCliVersion(agentType: AgentType, version: String?, body: () -> T): T {
    CliVersions.setForTest(agentType, version)
    try {
        return body()
    } finally {
        CliVersions.clearForTest()
    }
}

/**
 * 「IDEA 常用工具直接给、其余藏到搜索后面」只在本机 CLI 版本够新时用；太旧、查不出照原来整组直接给，
 * 启动参数与引导词按同一个结果。
 */
class CliToolListingTest {
    private val idea = IdeaMcpEndpoint(64342, "/workspace")

    @After
    fun clear() = CliVersions.clearForTest()

    @Test
    fun `版本号从 --version 的输出里取，按三段数字比大小`() {
        assertEquals("0.178.0", CliVersion.parse("codex-cli 0.178.0")?.toString())
        assertEquals("1.10.0", CliVersion.parse("1.10.0\n")?.toString())
        assertNull(CliVersion.parse("command not found"))
        val v = CliVersion.parse("1.10.0")!!
        assertTrue("次版本两位数大于一位数", v.atLeast("1.9.9"))
        assertTrue("相等算够", v.atLeast("1.10.0"))
        assertFalse(v.atLeast("1.10.1"))
        assertFalse(CliVersion.parse("0.171.9")!!.atLeast("0.172.0"))
    }

    @Test
    fun `只认标记后面的输出，rc 打出来的别的版本号不算`() {
        val after = versionAfterMarker("Now using node v20.1.0\n$CLI_VERSION_MARKER\ncodex-cli 0.178.0\n")!!
        assertEquals("0.178.0", CliVersion.parse(after)?.toString())
        assertNull("没装：标记后面什么都没有", versionAfterMarker("$CLI_VERSION_MARKER\n"))
        assertNull("shell 没跑到标记", versionAfterMarker("v20.1.0"))
        assertEquals("printf '%s\\n' '$CLI_VERSION_MARKER'; codex --version 2>/dev/null", versionScript(ShellDialect.POSIX, "codex"))
        assertEquals("Write-Output '$CLI_VERSION_MARKER'; pi --version 2>\$null", versionScript(ShellDialect.POWERSHELL, "pi"))
    }

    @Test
    fun `Codex 与 Pi 版本够新才分常用与其余，太旧或查不出都照原来整组直接给`() {
        for ((agent, newEnough, tooOld) in listOf(
            Triple(AgentType.CODEX, "codex-cli 0.172.0", "codex-cli 0.171.9"),
            Triple(AgentType.PI, "1.0.1", "1.0.0"),
        )) {
            withCliVersion(agent, newEnough) { assertEquals("$agent 够新", McpToolListing.COMMON_THEN_SEARCH, effectiveToolListing(agent)) }
            withCliVersion(agent, tooOld) { assertEquals("$agent 太旧", McpToolListing.EVERY_TOOL, effectiveToolListing(agent)) }
            withCliVersion(agent, null) { assertEquals("$agent 查不出", McpToolListing.EVERY_TOOL, effectiveToolListing(agent)) }
            assertEquals("$agent 还没查", McpToolListing.EVERY_TOOL, effectiveToolListing(agent))
        }
    }

    @Test
    fun `Claude 与 Freehand 不看版本`() {
        assertEquals(McpToolListing.EVERY_TOOL, effectiveToolListing(AgentType.CLAUDE))
        assertEquals(McpToolListing.COMMON_THEN_COMMAND, effectiveToolListing(AgentType.FREEHAND))
        var probed = 0
        CliVersions.refresh(AgentType.CLAUDE, 0) { probed++; "1.0.0" }
        CliVersions.refresh(AgentType.FREEHAND, 0) { probed++; "1.0.0" }
        assertEquals("不看版本的家不起进程", 0, probed)
    }

    @Test
    fun `查过的版本 10 分钟内不重查，查失败当作没有版本`() {
        var probed = 0
        CliVersions.refresh(AgentType.CODEX, 0) { probed++; "codex-cli 0.178.0" }
        CliVersions.refresh(AgentType.CODEX, 9 * 60_000L) { probed++; "codex-cli 0.100.0" }
        assertEquals(1, probed)
        assertEquals("0.178.0", CliVersions.known(AgentType.CODEX)?.toString())
        CliVersions.refresh(AgentType.CODEX, 11 * 60_000L) { probed++; throw IllegalStateException("超时") }
        assertEquals(2, probed)
        assertNull(CliVersions.known(AgentType.CODEX))
        assertEquals(McpToolListing.EVERY_TOOL, effectiveToolListing(AgentType.CODEX))
    }

    /** 从版本到启动：先按版本定一次，再拿这个结果拼命令（与 TerminalHost、后台调用的走法一样）。 */
    private fun codexArgument(version: String?) = withCliVersion(AgentType.CODEX, version) {
        ideaMcpCliArgument(ShellDialect.POSIX, AgentType.CODEX, effectiveToolListing(AgentType.CODEX), idea, null)!!
    }

    private fun piEnvironment(version: String?) = withCliVersion(AgentType.PI, version) {
        launchEnvironment(AgentType.PI, "tab-1", effectiveToolListing(AgentType.PI), ideaMcp = idea)
    }

    @Test
    fun `Codex 太旧或查不出时照原来只登记一份、整组提前，够新才分两份`() {
        for (version in listOf("codex-cli 0.150.0", null)) {
            val argument = codexArgument(version)
            assertTrue("$version", argument.contains("mcp_servers.idea.omit_tools_from=[\"deferred\"]"))
            assertFalse("$version 不限定只开放几个", argument.contains("enabled_tools"))
            assertFalse("$version 没有第二份", argument.contains("idea_more"))
        }
        val newer = codexArgument("codex-cli 0.178.0")
        assertTrue(newer.contains("mcp_servers.idea.enabled_tools="))
        assertTrue(newer.contains("mcp_servers.idea_more.disabled_tools="))
    }

    @Test
    fun `Pi 太旧或查不出时不给直接给名单，扩展照原来整组直接给，够新才给名单`() {
        for (version in listOf("1.0.0", null)) {
            val env = piEnvironment(version)
            assertEquals("$version 仍挂 IDEA", "http://127.0.0.1:64342/stream", env["IMUX_IDEA_MCP_URL"])
            assertNull("$version 没有名单", env["IMUX_IDEA_MCP_DIRECT_TOOLS"])
        }
        assertTrue(piEnvironment("1.10.0").containsKey("IMUX_IDEA_MCP_DIRECT_TOOLS"))
    }

    @Test
    fun `后台调用拿配置里定好的那一个结果，与引导词一致`() {
        // 配置里记的是建配置时定下的结果；之后版本缓存变了，这次调用也不跟着变
        val config = com.github.izerui.imux.agent.AgentMcpConfig(idea, "引导", null, toolListing = McpToolListing.COMMON_THEN_SEARCH)
        val invocation = withCliVersion(AgentType.CODEX, null) {
            com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.CODEX, "/workspace", config)
        }
        assertTrue("按配置分两份", invocation.command.last().contains("idea_more"))
        val pi = com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.PI, "/workspace", config.copy(toolListing = McpToolListing.EVERY_TOOL))
        assertNull("按配置整组给", pi.environment["IMUX_IDEA_MCP_DIRECT_TOOLS"])
    }

    /**
     * 每次启动只按版本定一次：交互标签在 TerminalHost 的 toolListingFor 里定、记在标签上，后台调用在建配置时定、记在配置里，
     * 拼命令、环境变量、引导词都读这一个值。哪个文件多出一处直接问版本缓存，就可能两头各读一次、说法对不上。
     */
    @Test
    fun `每次启动只按版本定一次：只有记结果的那一处去问版本`() {
        fun calls(path: String) = Regex("""\beffectiveToolListing\(""")
            .findAll(com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()
        assertEquals("交互标签只在 toolListingFor 里", 1, calls("terminal/TerminalHost.kt"))
        assertEquals("需求澄清只在建配置时", 1, calls("agent/OneShotAgentCommand.kt"))
        assertEquals("结对审查只在建配置时", 1, calls("peer/PeerCoordinator.kt"))
        assertEquals("拼命令与环境变量只用传进来的值", 0, calls("launch/AgentCommand.kt"))
        assertEquals(0, calls("launch/AgentLaunchFormat.kt"))
        assertEquals(0, calls("peer/PeerCli.kt"))
    }
}
