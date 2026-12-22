package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.launchCommand
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.shellCommandLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@RunWith(Parameterized::class)
class CodexEmbeddedLaunchTest(private val shell: String, private val resumeId: String?) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}-resume={1}")
        fun cases(): List<Array<Any?>> {
            val shells = if (System.getProperty("os.name").startsWith("Windows")) {
                listOf("powershell.exe", System.getenv("IMUX_TEST_PWSH") ?: "pwsh.exe")
            } else {
                // fish 不是 POSIX shell：启动命令经它转交 /bin/sh（[shellCommandLine]），在这里真跑一遍。
                val fish = listOf("/opt/homebrew/bin/fish", "/usr/local/bin/fish", "/usr/bin/fish")
                    .firstOrNull { java.io.File(it).canExecute() } ?: "/usr/bin/fish"
                listOf("/bin/sh", "/bin/bash", "/bin/zsh", fish, System.getenv("IMUX_TEST_PWSH") ?: "pwsh")
            }
            return shells.distinct().flatMap { shell ->
                listOf(null, "saved-session").map { arrayOf(shell, it) }
            }
        }
    }

    @Test
    fun `支持内嵌参数时明确选择内嵌且保留会话配置和输入`() {
        assertEquals(
            listOf("--no-alt-screen", "--no-daemon") + configAndInput(),
            received("  --no-alt-screen\n  --no-daemon"),
        )
    }

    @Test
    fun `旧版没有内嵌参数时仍传入原有配置和输入`() {
        assertEquals(listOf("--no-alt-screen") + configAndInput(), received("  --no-alt-screen"))
    }

    @Test
    fun `帮助为空时仍能启动且不猜测参数`() {
        assertEquals(configAndInput(), received(""))
    }

    @Test
    fun `帮助命令失败时仍能启动且不猜测参数`() {
        assertEquals(configAndInput(), received(null))
    }

    @Test
    fun `帮助正文提及内嵌参数不视为支持`() {
        assertEquals(configAndInput(), received("Use --no-daemon with newer versions.\n  --no-daemon-other"))
    }

    @Test
    fun `未注入配置时不改变后台模式选择`() {
        assertEquals(input(), received("  --no-daemon", guidance = null))
    }

    @Test
    fun `仅注入手机工具时也明确选择内嵌模式`() {
        val server = TerminalMcpServer("imux_mobile", "http://127.0.0.1:63342/imux/mobile-mcp", "IMUX_MOBILE_TOKEN")
        assertEquals(
            listOf(
                "--no-daemon",
                "-c", "mcp_servers.imux_mobile.url=\"${server.url}\"",
                "-c", "mcp_servers.imux_mobile.bearer_token_env_var=\"IMUX_MOBILE_TOKEN\"",
                "-c", "mcp_servers.imux_mobile.tool_timeout_sec=180",
                "-c", "mcp_servers.imux_mobile.omit_tools_from=[\"deferred\"]",
            ) + input(),
            received("  --no-daemon", guidance = null, servers = listOf(server)),
        )
    }

    /** 新旧 Codex 都分两份、启动时不查版本（理由见 CodexLaunchFormat.mcpArgument）；这里在各个 shell 里真跑一遍，看 codex 实际收到什么。 */
    @Test
    fun `挂上 IDEA 工具时分两份：常用工具一份、其余一份，输入照常带上`() {
        val lines = received("", guidance = null, idea = true)
        assertTrue("常用那份：$lines", lines.any { it.startsWith("mcp_servers.idea.enabled_tools=") })
        assertTrue("其余那份：$lines", lines.any { it.startsWith("mcp_servers.idea_more.disabled_tools=") })
        assertEquals(input(), lines.takeLast(input().size))
    }

    private fun input(): List<String> =
        (resumeId?.let { listOf("resume", it) } ?: emptyList()) + listOf("--", "say hi")

    private fun configAndInput(): List<String> = listOf("-c", "developer_instructions=\"Explain plainly\"") + input()

    private fun received(
        help: String?,
        guidance: String? = "Explain plainly",
        servers: List<TerminalMcpServer> = emptyList(),
        idea: Boolean = false,
    ): List<String> {
        val dialect = dialectOf(shell)
        val powershell = dialect == ShellDialect.POWERSHELL
        // 与生产一致经 [shellCommandLine] 拼（fish 会多出转交 sh 那一段），只去掉 `-l -i`：测试机的个人配置不该掺进输出，
        // 无终端时 zsh 的交互模式还可能卡住；fish 另加 `--no-config` 不读个人配置。
        val args = shellCommandLine(shell, "").dropLast(1).filter { it != "-l" && it != "-i" }.let { line ->
            if (shell.endsWith("fish")) listOf(line.first(), "--no-config") + line.drop(1) else line
        }
        val available = runCatching {
            ProcessBuilder(args + "exit 0").start().let { process ->
                try {
                    process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
        }.getOrDefault(false)
        if (System.getProperty("os.name").startsWith("Windows") || shell == System.getenv("IMUX_TEST_PWSH")) {
            assertTrue("Required shell not available: $shell", available)
        } else {
            assumeTrue("Shell not installed: $shell", available)
        }
        // The receiver exposes actual argv after the production script has run through the shell.
        val helpOutput = if (help == null) {
            if (powershell) "Write-Error 'help unavailable'; return" else "return 1"
        } else {
            if (powershell) "${quote(dialect, help)} -split '\\r?\\n'" else "printf '%s\\n' ${quote(dialect, help)}"
        }
        // PowerShell 下生产脚本按「交给原生程序」的规则预先转义参数（Windows PowerShell 5.1 走 Legacy，
        // 原生程序会再按命令行规则解一次引号）。若直接用 PowerShell 函数回显 $args，看到的是转义中间态，
        // 并不是真实 codex 收到的参数，所以这里把参数转交给一个真正的原生进程（node）再回显。
        val receiver = if (powershell) Files.createTempFile("imux-codex-receiver", ".cjs").also {
            Files.writeString(it, "process.argv.slice(2).forEach(a => console.log(a));")
        } else {
            null
        }
        try {
            val fake = if (receiver != null) {
                "function codex { if (\$args[0] -eq '--help') { $helpOutput } else { " +
                    "& node ${quote(dialect, receiver.toString())} @args } }"
            } else {
                "codex() { if [ \"\$1\" = --help ]; then $helpOutput; else printf '%s\\n' \"\$@\"; fi; }"
            }
            val command = launchCommand(
                shell, AgentType.CODEX,
                if (idea) com.github.izerui.imux.model.McpToolListing.COMMON_THEN_SEARCH
                else com.github.izerui.imux.model.McpToolListing.EVERY_TOOL,
                resumeId, ideaMcp = if (idea) IdeaMcpEndpoint(64342, "/workspace") else null,
                sessionGuidance = guidance, additionalMcpServers = servers, initialPrompt = "say hi",
            ).last()
            val process = ProcessBuilder(args + "$fake\n$command").redirectErrorStream(true).start()
            try {
                assertEquals("Shell launch timed out", true, process.waitFor(15, TimeUnit.SECONDS))
                val lines = process.inputStream.bufferedReader().use { it.readLines() }
                assertEquals(lines.toString(), 0, process.exitValue())
                return lines
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            receiver?.let(Files::deleteIfExists)
        }
    }
}
