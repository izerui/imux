package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.probeScript
import com.google.gson.JsonParser
import com.intellij.openapi.util.SystemInfo
import org.junit.After
import org.junit.Assume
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
 * 启动参数与引导词按同一份能力检测结果生成。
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
        assertEquals(
            "printf '%s\\n' '$CLI_VERSION_MARKER'; ${probeScript(ShellDialect.POSIX, listOf("codex"))}; codex --version 2>/dev/null",
            versionScript(ShellDialect.POSIX, "codex"),
        )
        assertEquals(
            "Write-Output '$CLI_VERSION_MARKER'; ${probeScript(ShellDialect.POWERSHELL, listOf("pi"))}; pi --version 2>\$null",
            versionScript(ShellDialect.POWERSHELL, "pi"),
        )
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
    fun `Claude 按实际清单排除重复工具，新建和续聊沿用同一个工程`() {
        CliVersions.setForTest(AgentType.CLAUDE, "2.1.323")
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
    fun `Claude 不查版本，未知版本探测成功可分组，高版本探测失败仍走单服务`() {
        var versionChecks = 0
        CliVersions.refresh(AgentType.CLAUDE) { versionChecks++; "2.1.323" }
        assertEquals(0, versionChecks)
        fun plan(supported: Boolean) = prepareIdeaTools(AgentType.CLAUDE, idea) {
            it.splitFor(setOf("search_symbol", "analyze_calls")).takeIf { supported }
        }
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, plan(true).listing)
        CliVersions.setForTest(AgentType.CLAUDE, "99.0.0")
        val fallback = plan(false)
        assertEquals(IdeaToolPlan(idea, McpToolListing.EVERY_TOOL), fallback)
        val command = launchCommand("/bin/zsh", AgentType.CLAUDE, fallback.listing, null, ideaMcp = fallback.endpoint).last()
        assertFalse(command.contains("idea_more"))
        assertFalse(command.contains("--disallowedTools"))
    }

    @Test
    fun `Codex、Pi 和 Freehand 在启动准备阶段不读取完整清单`() {
        fun plan(agent: AgentType) = prepareIdeaTools(agent, idea)
        CliVersions.setForTest(AgentType.CODEX, "0.172.0")
        CliVersions.setForTest(AgentType.PI, "1.0.1")
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_SEARCH), plan(AgentType.CODEX))
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_SEARCH), plan(AgentType.PI))
        assertEquals(IdeaToolPlan(idea, McpToolListing.COMMON_THEN_COMMAND), plan(AgentType.FREEHAND))
    }

    /** 先读完输出再计时的话，shell 卡住时读就一直不返回，超时轮不到，等它的终端标签也打不开。 */
    @Test
    fun `查版本的命令卡住时到点就放弃，不等它把输出写完`() {
        Assume.assumeFalse("用 /bin/sh 模拟卡住的 shell", SystemInfo.isWindows)
        val started = System.nanoTime()
        val version = runVersionCommand(listOf("/bin/sh", "-c", "printf '%s\\n' '$CLI_VERSION_MARKER'; sleep 30; echo 9.9.9"), 1)
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
        assertNull(version)
        assertTrue("1 秒超时，实际等了 $seconds 秒", seconds < 8)
    }

    @Test
    fun `查版本的命令失败时，输出里有版本号也不算查到`() {
        Assume.assumeFalse("用 /bin/sh 跑", SystemInfo.isWindows)
        assertNull(runVersionCommand(listOf("/bin/sh", "-c", "printf '%s\\n' '$CLI_VERSION_MARKER'; echo '2.1.333 (Claude Code)'; exit 1"), 5))
    }

    @Test
    fun `查版本的命令正常结束时取标记后面的版本号`() {
        Assume.assumeFalse("用 /bin/sh 跑", SystemInfo.isWindows)
        val output = runVersionCommand(listOf("/bin/sh", "-c", "echo rc 1.0.0; printf '%s\\n' '$CLI_VERSION_MARKER'; echo '2.1.333 (Claude Code)'"), 5)
        assertEquals("2.1.333 (Claude Code)", output?.trim())
    }

    /** 启动不能慢：要查版本时只在后台查，这次启动照记着的走，下次用新的。 */
    @Test
    fun `启动时不等查版本：没记过时这次按没有版本，后台查完记下，下次启动用`() {
        val queued = mutableListOf<Runnable>()
        val background = CliVersions.background
        val probe = CliVersions.probe
        CliVersions.background = { queued += it }
        CliVersions.probe = { cli -> "$cli-cli 0.178.0" }
        try {
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertNull("这次启动不等", CliVersions.known(AgentType.CODEX))
            assertEquals("交给后台查一次", 1, queued.size)
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("同一家正在查时不再起第二个", 1, queued.size)
            queued.single().run()
            assertEquals("后台查完记下，下次启动用", "0.178.0", CliVersions.known(AgentType.CODEX)?.toString())
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("刚查过的不再查", 1, queued.size)
        } finally {
            CliVersions.background = background
            CliVersions.probe = probe
        }
    }

    /** Claude 的工具分组不看版本，折叠 mod 也由 mod 自己在会话里问版本：启动前一律不为 Claude 起进程查。 */
    @Test
    fun `Claude 启动前不查版本`() {
        val queued = mutableListOf<Runnable>()
        val background = CliVersions.background
        CliVersions.background = { queued += it }
        try {
            CliVersions.refreshForLaunch(AgentType.CLAUDE)
            assertEquals(0, queued.size)
        } finally {
            CliVersions.background = background
        }
    }

    /** 假的查版本：报出 Codex 程序在 [binary]、版本是 [version]，和真实脚本标记后面的输出一样。 */
    private fun probeOutput(binary: java.nio.file.Path?, version: String) =
        (binary?.let { "codex\t$it\n" } ?: "") + "codex-cli $version\n"

    @Test
    fun `程序文件没变就一直用记下的版本，重启也不再查；程序变了后台查一次，下一次启动用新的`() {
        val dir = java.nio.file.Files.createTempDirectory("imux-cli-versions")
        val binary = dir.resolve("codex").also { java.nio.file.Files.writeString(it, "v1") }
        val saved = CliVersions.file
        val background = CliVersions.background
        val probe = CliVersions.probe
        val queued = mutableListOf<Runnable>()
        var answer = "2.1.333"
        try {
            CliVersions.file = dir.resolve("cli-versions")
            CliVersions.background = { queued += it }
            CliVersions.probe = { probeOutput(binary, answer) }
            CliVersions.refreshForLaunch(AgentType.CODEX)
            queued.removeAt(0).run()
            assertEquals("2.1.333", CliVersions.known(AgentType.CODEX)?.toString())
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("程序没变：不查", 0, queued.size)
            CliVersions.clearForTest()
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("重启后照存下的用", "2.1.333", CliVersions.known(AgentType.CODEX)?.toString())
            assertEquals("重启后程序没变：也不查", 0, queued.size)
            java.nio.file.Files.writeString(binary, "v2 upgraded")
            answer = "2.1.340"
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("程序变了：这一次先照记下的", "2.1.333", CliVersions.known(AgentType.CODEX)?.toString())
            assertEquals("程序变了：后台查一次", 1, queued.size)
            queued.removeAt(0).run()
            assertEquals("下一次用新的", "2.1.340", CliVersions.known(AgentType.CODEX)?.toString())
        } finally {
            CliVersions.file = saved
            CliVersions.background = background
            CliVersions.probe = probe
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `查失败不覆盖记下的版本；认不出程序位置时，这次 IDE 运行里只查一次`() {
        val background = CliVersions.background
        val probe = CliVersions.probe
        val queued = mutableListOf<Runnable>()
        try {
            CliVersions.refresh(AgentType.CODEX) { probeOutput(null, "2.1.333") }
            CliVersions.background = { queued += it }
            CliVersions.probe = { throw IllegalStateException("超时") }
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("认不出程序：查一次", 1, queued.size)
            queued.removeAt(0).run()
            assertEquals("查失败：照记下的", "2.1.333", CliVersions.known(AgentType.CODEX)?.toString())
            CliVersions.refreshForLaunch(AgentType.CODEX)
            assertEquals("这次运行里不再查", 0, queued.size)
        } finally {
            CliVersions.background = background
            CliVersions.probe = probe
        }
    }

    @Test
    fun `程序位置认得出绝对路径和只加了参数的别名，认不出包装函数和相对路径；版本号不从路径那一行取`() {
        val dir = java.nio.file.Files.createTempDirectory("imux-cli-binary")
        try {
            val binary = dir.resolve("claude").also { java.nio.file.Files.writeString(it, "x") }
            assertEquals("绝对路径", binary.toString(), cliBinaryOf(binary.toString())?.path)
            assertEquals("别名", binary.toString(), cliBinaryOf("alias claude='$binary --dangerously-skip-permissions'")?.path)
            assertNull("包装函数", cliBinaryOf("claude () { command claude \"\$@\"; }"))
            assertNull("相对路径", cliBinaryOf("bin/claude"))
            assertNull("文件不存在", cliBinaryOf(dir.resolve("missing").toString()))
            assertEquals("2.1.352", versionIn("claude\t/x/versions/2.1.300/claude\n2.1.352 (Claude Code)\n")?.toString())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Freehand 不看版本`() {
        assertEquals(McpToolListing.COMMON_THEN_COMMAND, effectiveToolListing(AgentType.FREEHAND))
        var probed = 0
        CliVersions.refresh(AgentType.FREEHAND) { probed++; "1.0.0" }
        assertEquals("不看版本的家不起进程", 0, probed)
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
     * 每次启动只按版本定一次：交互标签在 TerminalHost 的后台准备阶段定、记在标签上，后台调用在建配置时定、记在配置里，
     * 拼命令、环境变量、引导词都读这一个值。哪个文件多出一处直接问版本缓存，就可能两头各读一次、说法对不上。
     */
    @Test
    fun `每次启动只按版本定一次：只有记结果的那一处去问版本`() {
        fun calls(path: String, name: String = "effectiveToolListing") = Regex("""\b$name\(""")
            .findAll(com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()
        assertEquals(1, calls("launch/IdeaMcpSupport.kt"))
        for (path in listOf("terminal/TerminalHost.kt", "agent/OneShotAgentCommand.kt", "peer/PeerCoordinator.kt")) {
            assertEquals("$path 使用统一入口", 1, calls(path, "configuredIdeaTools"))
            assertEquals("$path 不单独查版本", 0, calls(path))
        }
        assertEquals("拼命令与环境变量只用传进来的值", 0, calls("launch/AgentCommand.kt"))
        assertEquals(0, calls("launch/AgentLaunchFormat.kt"))
        assertEquals(0, calls("peer/PeerCli.kt"))
    }
}
