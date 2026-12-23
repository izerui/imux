package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.PI_SESSION_GUIDANCE_ENV
import com.github.izerui.imux.launch.joinGuidance
import com.github.izerui.imux.launch.launchCommand
import com.github.izerui.imux.launch.launchEnvironment
import com.github.izerui.imux.launch.piSessionGuidanceScriptIn
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * 会话引导（「修问题先找根因」「最终回复说人话」，内容由 configuredSessionGuidance 按开关拼装）的启动注入。
 *
 * 用户看到的效果：开着这些选项，imux 打开的会话修问题时先找根因、做完事后用大白话汇报。
 * 断言因此落在「这段话有没有真的进到 CLI 的系统提示里」，并且分别守住三件容易坏的事：
 * 关掉 IDEA MCP 后还在、与 MCP 引导合并后两段都在、只给会话终端不给一次性调用。
 */
class SessionGuidanceLaunchTest {
    private companion object {
        val IDEA_MCP = IdeaMcpEndpoint(port = 64342, projectPath = "/workspace")
        const val GUIDANCE = "Explain plainly"
    }

    @Test
    fun `未注入 IDEA MCP 时 Claude 新建与续聊仍追加会话引导`() {
        val created = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "id-1", sessionGuidance = GUIDANCE, newSession = true).last()
        val resumed = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "id-1", sessionGuidance = GUIDANCE).last()

        assertEquals("claude --append-system-prompt 'Explain plainly' --session-id 'id-1'", created)
        assertEquals("claude --append-system-prompt 'Explain plainly' --resume 'id-1'", resumed)
    }

    @Test
    fun `未注入 IDEA MCP 时 Codex 新建与续聊仍设置会话引导`() {
        val created = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = GUIDANCE).last()
        val resumed = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "id-1", sessionGuidance = GUIDANCE).last()

        assertTrue(created, created.endsWith(""" -c 'developer_instructions="Explain plainly"'"""))
        assertTrue(resumed, resumed.endsWith(""" -c 'developer_instructions="Explain plainly"' resume 'id-1'"""))
    }

    /** claude 与 codex 都只认一个值：分两次传，后一个会把 MCP 引导或会话引导盖掉。 */
    @Test
    fun `Claude 与 Codex 都把 MCP 引导和会话引导合并成同一个参数`() {
        val claude =
            launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, ideaMcp = IDEA_MCP, ideaMcpGuidance = "Prefer IDEA", sessionGuidance = GUIDANCE).last()
        val codex =
            launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, ideaMcp = IDEA_MCP, ideaMcpGuidance = "Prefer IDEA", sessionGuidance = GUIDANCE).last()

        assertEquals(1, Regex("--append-system-prompt").findAll(claude).count())
        assertTrue(claude, claude.contains("--append-system-prompt 'Explain plainly\n\nPrefer IDEA'"))
        assertEquals(1, Regex("developer_instructions").findAll(codex).count())
        assertTrue(codex, codex.contains("""-c 'developer_instructions="Explain plainly\n\nPrefer IDEA"'"""))
    }

    /** MCP 引导以「## 进度」这类小节结尾；会话引导若接在后面，会被模型读成最后一节的内容。 */
    @Test
    fun `Claude 与 Codex 都把会话引导放在 MCP 引导的第一个小节标题之前`() {
        val sectioned = "Intro\n\n## Progress\n\nReport progress"
        for (agent in listOf(AgentType.CLAUDE, AgentType.CODEX)) {
            val command = launchCommand("/bin/zsh", agent, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, ideaMcp = IDEA_MCP, ideaMcpGuidance = sectioned, sessionGuidance = GUIDANCE).last()
            val reply = command.indexOf("Explain plainly")
            val header = command.indexOf("## Progress")
            assertTrue("$agent: $command", reply >= 0 && header > reply)
        }
    }

    @Test
    fun `关闭会话引导时 Claude 与 Codex 的命令与从前一致`() {
        assertEquals("claude", launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = null).last())
        assertEquals("claude", launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = "  ").last())
        assertFalse(launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = null).last().contains("developer_instructions"))
    }

    @Test
    fun `PowerShell 上会话引导里的双引号不裸露`() {
        val claude = launchCommand("powershell.exe", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = """say "done" first""").last()
        val codex = launchCommand("powershell.exe", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, sessionGuidance = """say "done" first""").last()

        assertFalse(claude, claude.substringAfter("--append-system-prompt").contains('"'))
        assertTrue(claude, claude.contains("[char]34"))
        assertFalse(codex, codex.substringAfter("developer_instructions").contains('"'))
    }

    @Test
    fun `pi 的会话引导走环境变量而不进命令行`() {
        val command = launchCommand("/bin/zsh", AgentType.PI, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "id-1", sessionGuidance = GUIDANCE).last()
        assertFalse(command, command.contains(GUIDANCE))

        assertEquals(GUIDANCE, launchEnvironment(AgentType.PI, "tab", com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, sessionGuidance = GUIDANCE)[PI_SESSION_GUIDANCE_ENV])
        assertNull(launchEnvironment(AgentType.PI, "tab", com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, sessionGuidance = null)[PI_SESSION_GUIDANCE_ENV])
        assertNull(launchEnvironment(AgentType.CLAUDE, "tab", com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, sessionGuidance = GUIDANCE)[PI_SESSION_GUIDANCE_ENV])
        assertNull(launchEnvironment(AgentType.CODEX, "tab", com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, sessionGuidance = GUIDANCE)[PI_SESSION_GUIDANCE_ENV])
    }

    @Test
    fun `joinGuidance 跳过空段并在全空时返回 null`() {
        assertEquals("a\n\nb", joinGuidance(" a ", null, "", "b"))
        assertNull(joinGuidance(null, "  "))
    }

    @Test
    fun `随包的 pi 会话引导扩展可按插件目录定位`() {
        val dir = kotlin.io.path.createTempDirectory()
        try {
            val script = dir.resolve("scripts").also { java.nio.file.Files.createDirectories(it) }.resolve("pi-imux-session-guidance.js")
            assertNull(piSessionGuidanceScriptIn(dir))
            java.nio.file.Files.writeString(script, "// x")
            assertEquals(script, piSessionGuidanceScriptIn(dir))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 接线守卫：新建、续聊、建终端三处都要从设置取会话引导并传下去；pi 还要带上扩展。
     * 任何一处漏传，对应情形下会话就静默地丢掉这些引导，而其余测试全绿。
     */
    @Test
    fun `会话终端的新建、续聊与建终端三处都传入会话引导，且带上附加功能声明的部分`() {
        val host = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt")
        listOf("private fun newCommand(", "private fun resumeCommand(").forEach { entry ->
            val body = host.compact(host.bodyAfter(entry, '{'))
            assertTrue(entry, body.contains("valsessionGuidance=sessionGuidanceFor(tabId)"))
            assertTrue(entry, body.contains("sessionGuidance=sessionGuidance)"))
            assertTrue(entry, body.contains("piExtensionsFor(agentType,ideaMcp,sessionGuidance,tabId)"))
        }
        val create = host.compact(host.bodyAfter("private fun createView(", '{'))
        assertTrue(create.contains("valsessionGuidance=sessionGuidanceFor(tabId)"))
        assertTrue(create, create.contains("sessionGuidance=sessionGuidance)+contribution?.environment.orEmpty()"))
        val perTab = host.compact(host.bodyAfter("private fun sessionGuidanceFor(", '('))
        assertTrue(perTab, perTab.endsWith("=configuredSessionGuidance(launchContributions[tabId]?.guidance.orEmpty())"))
        val extensions = host.compact(host.bodyAfter("private fun piExtensionsFor(", '{'))
        assertTrue(extensions, extensions.contains("if(sessionGuidance!=null)piSessionGuidanceScript()?.let(::add)"))
    }

    /** 副驾驶审查、需求澄清等一次性调用的输出由程序解析，改写法会破坏它们的格式。 */
    @Test
    fun `一次性调用与副驾驶都不注入会话引导`() {
        listOf(
            "src/main/kotlin/com/github/izerui/imux/agent/OneShotAgentCommand.kt",
            "src/main/kotlin/com/github/izerui/imux/peer/PeerCoordinator.kt",
            "src/main/kotlin/com/github/izerui/imux/peer/PeerCli.kt",
        ).forEach { path ->
            val source = java.io.File(path)
            assertTrue("被守护的文件不存在，这条断言会恒真：$path", source.isFile)
            val text = source.readText()
            assertFalse(path, text.contains("PlainReply"))
            assertFalse(path, text.contains("SessionGuidance"))
            assertFalse(path, text.contains("sessionGuidanceOf"))
            assertFalse(path, text.contains("RootCauseGuidance"))
        }
    }
}
