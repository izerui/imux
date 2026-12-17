package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.claudeHookSettings
import com.github.izerui.imux.launch.claudeIdeaMcpConfig
import com.github.izerui.imux.launch.launchCommand
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class MobileMcpLaunchTest {
    private val mobile = TerminalMcpServer("imux_mobile", "http://127.0.0.1:63342/imux/mobile-mcp", "IMUX_MOBILE_TOKEN")
    private val hookUrl = "http://127.0.0.1:63342/imux/claude-hook"
    private val hookSettings = claudeHookSettings(hookUrl, "IMUX_MOBILE_TOKEN")

    // region --settings

    @Test fun `hook 设置含四种事件且凭证保持环境引用`() {
        val root = JsonParser.parseString(hookSettings).asJsonObject.getAsJsonObject("hooks")
        assertEquals(setOf("PermissionRequest", "PostToolUse", "PostToolUseFailure", "SubagentStop"), root.keySet())
        for (event in listOf("PermissionRequest", "PostToolUse", "PostToolUseFailure", "SubagentStop")) {
            val hook = root.getAsJsonArray(event)[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
            assertEquals(event, hookUrl, hook["url"].asString)
            assertEquals(event, "Bearer \$IMUX_MOBILE_TOKEN", hook.getAsJsonObject("headers")["Authorization"].asString)
            val allowed = hook.getAsJsonArray("allowedEnvVars")
            assertEquals(event, 1, allowed.size())
            assertEquals(event, "IMUX_MOBILE_TOKEN", allowed[0].asString)
        }
        // 超时各异
        val permHook = root.getAsJsonArray("PermissionRequest")[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
        assertEquals(86400, permHook["timeout"].asInt)
        val postHook = root.getAsJsonArray("PostToolUse")[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
        assertEquals(5, postHook["timeout"].asInt)
        val failHook = root.getAsJsonArray("PostToolUseFailure")[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
        assertEquals(5, failHook["timeout"].asInt)
        val stopRule = root.getAsJsonArray("SubagentStop")[0].asJsonObject
        assertEquals("*", stopRule["matcher"].asString)
        assertEquals(5, stopRule.getAsJsonArray("hooks")[0].asJsonObject["timeout"].asInt)
    }

    @Test fun `Claude 新建与恢复都带 --settings 且在 --resume 之前`() {
        val fresh = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, claudeSettings = hookSettings, additionalMcpServers = listOf(mobile)).last()
        val restored = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "session", claudeSettings = hookSettings, additionalMcpServers = listOf(mobile)).last()
        assertTrue("新建含 --settings", fresh.contains("--settings '"))
        assertTrue("恢复含 --settings", restored.contains("--settings "))
        val settingsIdx = restored.indexOf("--settings ")
        val resumeIdx = restored.indexOf("--resume ")
        assertTrue("--settings 在 --resume 之前", settingsIdx < resumeIdx)
    }

    @Test fun `POSIX 与 PowerShell 都保留 hook 的变量占位符`() {
        val posix = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, claudeSettings = hookSettings).last()
        val windows = launchCommand("powershell.exe", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, claudeSettings = hookSettings).last()
        assertTrue("POSIX 保留占位符", posix.contains("\$IMUX_MOBILE_TOKEN"))
        assertTrue("PowerShell 保留占位符", windows.contains("\$IMUX_MOBILE_TOKEN"))
        assertTrue("PowerShell 用 [char]34", windows.contains("[char]34"))
    }

    @Test fun `Codex 与 Pi 各自不带 --settings`() {
        val codex = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, claudeSettings = hookSettings).last()
        val pi = launchCommand("/bin/zsh", AgentType.PI, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "session-id", claudeSettings = hookSettings).last()
        assertFalse("Codex 不带 --settings", codex.contains("--settings"))
        assertFalse("Pi 不带 --settings", pi.contains("--settings"))
    }

    @Test fun `带初始 prompt 时 --settings 在分隔符之前`() {
        val cmd = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, claudeSettings = hookSettings, initialPrompt = "说 hi").last()
        val settingsIdx = cmd.indexOf("--settings ")
        val separatorIdx = cmd.indexOf(" -- ")
        assertTrue("含 --settings", settingsIdx >= 0)
        assertTrue("含分隔符", separatorIdx >= 0)
        assertTrue("--settings 在 -- 之前", settingsIdx < separatorIdx)
    }

    // endregion

    @Test fun `Claude 配置与 IDEA 并存且凭证保持环境引用`() {
        val config = JsonParser.parseString(claudeIdeaMcpConfig(IdeaMcpEndpoint(64342, "/project"), listOf(mobile))).asJsonObject.getAsJsonObject("mcpServers")
        assertTrue(config.has("idea"))
        val added = config.getAsJsonObject("imux_mobile")
        assertEquals(180000, added["timeout"].asInt)
        assertEquals("Bearer \${IMUX_MOBILE_TOKEN}", added.getAsJsonObject("headers")["Authorization"].asString)
    }

    /**
     * Claude Code 默认把外接工具藏在工具搜索后面：进度上报要先搜才用得上，常被跳过，用户就看不到进度条。
     * IDEA MCP 和三组 imux 工具各自断言一次。
     */
    @Test fun `Claude 配置里 IDEA MCP 与 imux 的查代码、会话、手机三组工具各自始终加载`() {
        val servers = listOf(
            TerminalMcpServer("imux_code", "http://127.0.0.1:63342/imux/code-mcp", "IMUX_CODE_TOKEN"),
            TerminalMcpServer("imux_session", "http://127.0.0.1:63342/imux/session-mcp", "IMUX_SESSION_TOKEN"),
            mobile,
        )
        val config = JsonParser.parseString(claudeIdeaMcpConfig(IdeaMcpEndpoint(64342, "/project"), servers)).asJsonObject.getAsJsonObject("mcpServers")
        assertTrue("imux_code", config.getAsJsonObject("imux_code")["alwaysLoad"].asBoolean)
        assertTrue("imux_session", config.getAsJsonObject("imux_session")["alwaysLoad"].asBoolean)
        assertTrue("imux_mobile", config.getAsJsonObject("imux_mobile")["alwaysLoad"].asBoolean)
        assertTrue("idea", config.getAsJsonObject("idea")["alwaysLoad"].asBoolean)
    }

    /** 用户关掉 IDEA MCP 时只剩 imux 自己的工具，始终加载不能跟着 idea 一起没了。 */
    @Test fun `关闭 IDEA 注入后 Claude 配置里的 imux 工具仍始终加载`() {
        val config = JsonParser.parseString(claudeIdeaMcpConfig(null, listOf(mobile))).asJsonObject.getAsJsonObject("mcpServers")
        assertFalse(config.has("idea"))
        assertTrue(config.getAsJsonObject("imux_mobile")["alwaysLoad"].asBoolean)
    }

    @Test fun `关闭 IDEA 注入后 Claude 新建与恢复仍带手机工具`() {
        val fresh = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, additionalMcpServers = listOf(mobile)).last()
        val restored = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "session", additionalMcpServers = listOf(mobile)).last()
        assertTrue(fresh, fresh.contains("--mcp-config") && fresh.contains("imux_mobile"))
        assertTrue(restored, restored.contains("imux_mobile") && restored.endsWith("--resume 'session'"))
        assertFalse(fresh.contains("--append-system-prompt"))
    }

    @Test fun `Codex 新建与恢复独立设置秒级工具超时`() {
        val fresh = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, additionalMcpServers = listOf(mobile)).last()
        val restored = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "session", additionalMcpServers = listOf(mobile)).last()
        assertTrue(fresh, fresh.contains("mcp_servers.imux_mobile.tool_timeout_sec=180"))
        assertTrue(restored, restored.contains("mcp_servers.imux_mobile.tool_timeout_sec=180") && restored.endsWith("resume 'session'"))
        assertTrue(fresh.contains("bearer_token_env_var=\"IMUX_MOBILE_TOKEN\""))
    }

    /**
     * Codex 把外接工具一律放在工具搜索后面；`omit_tools_from = ["deferred"]` 让 imux 的工具一开始就交给模型。
     * IDEA MCP 和三组 imux 工具各自断言、新建与恢复各自断言。
     */
    @Test fun `Codex 新建与恢复时 IDEA MCP 与 imux 的查代码、会话、手机三组工具各自不进工具搜索`() {
        val servers = listOf(
            TerminalMcpServer("imux_code", "http://127.0.0.1:63342/imux/code-mcp", "IMUX_CODE_TOKEN"),
            TerminalMcpServer("imux_session", "http://127.0.0.1:63342/imux/session-mcp", "IMUX_SESSION_TOKEN"),
            mobile,
        )
        val endpoint = IdeaMcpEndpoint(64342, "/project")
        val fresh = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, ideaMcp = endpoint, additionalMcpServers = servers).last()
        val restored = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, "session", ideaMcp = endpoint, additionalMcpServers = servers).last()
        for (name in listOf("idea", "imux_code", "imux_session", "imux_mobile")) {
            assertTrue("新建 $name", fresh.contains("mcp_servers.$name.omit_tools_from=[\"deferred\"]"))
            assertTrue("恢复 $name", restored.contains("mcp_servers.$name.omit_tools_from=[\"deferred\"]"))
        }
        assertTrue(restored, restored.endsWith("resume 'session'"))
    }

    /**
     * IDEA MCP 登记两份：常用的提前给，其余的留在工具搜索后面。11 月曾整组藏在搜索后面，模型常常不去搜、改用文字搜索，
     * 于是改成整组提前（每轮多带约 2 万 token）；现在常用的仍提前，只把调试、数据库这类偶尔才用的放回搜索后面。
     */
    @Test fun `Codex 里 IDEA MCP 常用的提前给，其余的留在工具搜索后面`() {
        val command = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.COMMON_THEN_SEARCH, null, ideaMcp = IdeaMcpEndpoint(64342, "/project")).last()
        assertTrue("常用那份只开放名单里的并提前", command.contains("mcp_servers.idea.enabled_tools=[\"search_symbol\"") && command.contains("mcp_servers.idea.omit_tools_from=[\"deferred\"]"))
        assertTrue("其余那份屏蔽名单里的", command.contains("mcp_servers.idea_more.disabled_tools=[\"search_symbol\""))
        assertFalse("其余那份不提前", command.contains("mcp_servers.idea_more.omit_tools_from"))
    }

    @Test fun `Codex 关闭 IDEA 注入时不写任何 idea 的配置`() {
        val command = launchCommand("/bin/zsh", AgentType.CODEX, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, additionalMcpServers = listOf(mobile)).last()
        assertFalse(command, command.contains("mcp_servers.idea."))
    }

    @Test fun `POSIX 与 PowerShell 都保留 Claude 的变量占位符`() {
        val posix = launchCommand("/bin/zsh", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, additionalMcpServers = listOf(mobile)).last()
        val windows = launchCommand("powershell.exe", AgentType.CLAUDE, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, null, additionalMcpServers = listOf(mobile)).last()
        assertTrue(posix, posix.contains("\${IMUX_MOBILE_TOKEN}"))
        assertTrue(windows, windows.contains("\${IMUX_MOBILE_TOKEN}"))
        assertTrue(posix, posix.contains("--mcp-config '"))
        assertTrue(windows, windows.contains("--mcp-config \$(") && windows.contains("[char]34"))
    }
}
