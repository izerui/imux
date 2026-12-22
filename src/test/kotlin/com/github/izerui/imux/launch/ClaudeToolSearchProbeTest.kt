package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class ClaudeToolSearchProbeTest {
    private val endpoint = IdeaMcpEndpoint(64342, "/project")
    private val split = endpoint.copy(deferredTools = listOf("analyze_calls"))
    private val names = setOf("search_symbol", "analyze_calls")
    private val direct = """{"name":"mcp__idea__search_symbol","isLoaded":true}"""
    private val deferred = """{"name":"mcp__idea_more__analyze_calls","isLoaded":false}"""

    private fun reply(tools: String = "$direct,$deferred", search: String = "") =
        """{"type":"control_response","response":{"subtype":"success","request_id":"imux-tool-search","response":{"mcpTools":[$tools]$search}}}"""

    private suspend fun CoroutineScope.awaitProbe() = coroutineContext.job.children.toList().joinAll()

    @Test
    fun `探测中途升级不能把旧程序结果记给新程序`() = runBlocking {
        val dir = Files.createTempDirectory("claude-upgrade")
        try {
            val binary = Files.writeString(dir.resolve("claude"), "v1")
            val file = dir.resolve("verified")
            var checks = 0
            fun newProbe() = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { file }, catalog = { names },
                query = { _, target ->
                    if (target != null && ++checks == 1) Files.writeString(binary, "version 2")
                    ClaudeProbeReply(binary.toString(), target?.let { reply() })
                })
            newProbe().prepared(endpoint)
            awaitProbe()
            assertFalse(Files.exists(file))
            val restarted = newProbe()
            restarted.prepared(endpoint)
            awaitProbe()
            assertEquals(2, checks)
            assertEquals(binary, restarted.prepared(endpoint)?.verifiedExecutable?.path)
            awaitProbe()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `同一安装跨工程共享失败冷却，成功后不再额外启动登录 shell`() = runBlocking {
        val binary = ProcessHandle.current().info().command().get()
        val other = endpoint.copy(projectPath = "/other")
        var now = 0L
        val launches = AtomicInteger()
        val checks = AtomicInteger()
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = { names },
            clock = { now }, query = { _, target ->
                launches.incrementAndGet()
                if (target != null && checks.incrementAndGet() == 1) throw TimeoutException()
                ClaudeProbeReply(binary, target?.let { reply() })
            })
        probe.prepared(endpoint)
        probe.prepared(other)
        awaitProbe()
        assertEquals(1, checks.get())
        now = TimeUnit.SECONDS.toNanos(59)
        probe.prepared(endpoint.copy(projectPath = "/third"))
        awaitProbe()
        assertEquals(1, checks.get())
        now = TimeUnit.MINUTES.toNanos(1)
        probe.prepared(endpoint)
        probe.prepared(other)
        awaitProbe()
        assertEquals(2, checks.get())
        val before = launches.get()
        assertEquals(binary, probe.prepared(endpoint)?.verifiedExecutable?.command)
        assertEquals(binary, probe.prepared(other)?.verifiedExecutable?.command)
        awaitProbe()
        assertEquals(before, launches.get())
    }

    @Test
    fun `复杂别名不把包装器当作 Claude 验证`() = runBlocking {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/env")))
        var checks = 0
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = { names },
            query = { _, target ->
                if (target != null) checks++
                ClaudeProbeReply("alias claude='/usr/bin/env /opt/claude'", target?.let { reply() })
            })
        probe.prepared(endpoint)
        awaitProbe()
        assertNull(probe.prepared(endpoint))
        awaitProbe()
        assertEquals(0, checks)
    }

    @Test
    fun `定位后验证时切到另一程序，重新定位后可立即验证新程序`() = runBlocking {
        val dir = Files.createTempDirectory("imux-lookup")
        try {
            val old = Files.createFile(dir.resolve("old")).toString()
            val current = Files.createFile(dir.resolve("new")).toString()
            val commands = mutableListOf<String>()
            val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = { names },
                clock = { 0L }, query = { _, target ->
                    val command = if (commands.isEmpty()) old else current
                    commands.add(command)
                    ClaudeProbeReply(command, target?.let { reply() })
                })
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            assertEquals(current, probe.prepared(endpoint)?.verifiedExecutable?.command)
            awaitProbe()
            assertEquals(listOf(old, current, current, current), commands)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `缓存文件无法写入时继续复用内存结果`() = runBlocking {
        val dir = Files.createTempDirectory("imux-memory")
        try {
            val binary = Files.createFile(dir.resolve("claude"))
            var launches = 0
            val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { dir }, catalog = { names },
                query = { _, target ->
                    launches++
                    ClaudeProbeReply(binary.toString(), target?.let { reply() })
                })
            probe.prepared(endpoint)
            awaitProbe()
            assertEquals(binary, probe.prepared(endpoint)?.verifiedExecutable?.path)
            awaitProbe()
            assertEquals(2, launches)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `早期响应没有搜索开关时检查实际分组，新版明确关闭搜索时退回单服务`() {
        fun accepts(line: String) = runBlocking {
            val probe = ClaudeToolSearchProbe(
                this, shell = { "test" }, cache = { null }, catalog = { names },
                query = { _, _ -> ClaudeProbeReply(ProcessHandle.current().info().command().get(), line) })
            probe.prepared(endpoint)
            awaitProbe()
            probe.prepared(endpoint)?.deferredTools == split.deferredTools
        }
        assertTrue(accepts(reply()))
        assertTrue(accepts(reply(search = ""","toolSearch":{"enabled":true}""")))
        assertFalse(accepts(reply(search = ""","toolSearch":{"enabled":false}""")))
        assertFalse(accepts(reply("$direct,$direct")))
        assertFalse(accepts(reply(direct)))
        assertFalse(accepts(reply("$direct,$deferred,$direct")))
        assertFalse(accepts(reply().replace("idea_more__", "idea__")))
        assertFalse(accepts(reply().replace("false", "true")))
        assertFalse(accepts(reply().replace("true", "false")))
        assertFalse(accepts(reply().replace("false", "\"false\"")))
        assertFalse(accepts(reply().replace("control_response", "result")))
        assertFalse(accepts(reply().replace("isLoaded", "unknown")))
        assertFalse(accepts(reply().replace("imux-tool-search", "other")))
        assertFalse(accepts("invalid"))
    }

    @Test
    fun `超时后冷却一分钟再试，跨工程与重启复用，升级后重新验证`() = runBlocking {
        val dir = Files.createTempDirectory("claude-test")
        try {
            val binary = Files.writeString(dir.resolve("claude"), "v1")
            val calls = mutableListOf<IdeaMcpEndpoint>()
            var now = 0L
            fun newProbe() = ClaudeToolSearchProbe(
                this, shell = { "zsh" }, cache = { dir.resolve("cache") },
                clock = { now }, catalog = { names },
                query = { _, target ->
                    if (target != null) {
                        assertEquals(binary, target.verifiedExecutable?.path)
                        calls.add(target.copy(verifiedExecutable = null))
                        if (calls.size == 1) throw TimeoutException()
                    }
                    ClaudeProbeReply(binary.toString(), target?.let { reply() })
                })

            val probe = newProbe()
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            now = TimeUnit.SECONDS.toNanos(59)
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            assertEquals(listOf(split), calls)
            now = TimeUnit.MINUTES.toNanos(1)
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            assertEquals(binary, probe.prepared(endpoint)?.verifiedExecutable?.path)
            val other = endpoint.copy(projectPath = "/other")
            assertNull(probe.prepared(other))
            awaitProbe()
            assertEquals("/other", probe.prepared(other)?.projectPath)
            awaitProbe()
            assertEquals(listOf(split, split), calls)
            val restarted = newProbe()
            assertNull(restarted.prepared(endpoint))
            awaitProbe()
            assertEquals(binary, restarted.prepared(endpoint)?.verifiedExecutable?.path)
            awaitProbe()
            assertEquals(listOf(split, split), calls)
            Files.writeString(binary, "version 2")
            assertNull(restarted.prepared(endpoint))
            awaitProbe()
            assertEquals(binary, restarted.prepared(endpoint)?.verifiedExecutable?.path)
            awaitProbe()
            assertEquals(listOf(split, split, split), calls)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `无法确认安装路径时不沿用上次成功结果`() = runBlocking {
        var calls = 0
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = { names }, query = { _, _ ->
            ClaudeProbeReply("claude", if (++calls == 1) reply() else null)
        })
        assertNull(probe.prepared(endpoint))
        awaitProbe()
        assertNull(probe.prepared(endpoint))
        awaitProbe()
        assertEquals(1, calls)
    }

    @Test(timeout = 10_000)
    fun `检测未返回时连续启动使用完整工具，成功后新窗口才分组`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val binary = Files.createTempFile("claude-test", ".exe")
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = { names }, query = { _, target ->
            if (target == null) return@ClaudeToolSearchProbe ClaudeProbeReply(binary.toString(), null)
            calls.incrementAndGet()
            started.countDown()
            release.await()
            ClaudeProbeReply(binary.toString(), reply())
        })
        fun plan() = prepareIdeaTools(AgentType.CLAUDE, endpoint, probe::prepared)
        try {
            val first = plan()
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertEquals(McpToolListing.EVERY_TOOL, first.listing)
            assertEquals(emptyList<String>(), first.endpoint!!.deferredTools)
            assertEquals(McpToolListing.EVERY_TOOL, plan().listing)
            release.countDown()
            awaitProbe()
            val next = plan()
            assertEquals(McpToolListing.COMMON_THEN_SEARCH, next.listing)
            assertEquals(binary, next.endpoint?.verifiedExecutable?.path)
            assertEquals(split.deferredTools, next.endpoint?.deferredTools)
            awaitProbe()
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            Files.deleteIfExists(binary)
        }
    }

    @Test(timeout = 10_000)
    fun `清单响应卡住时新建与续聊直接使用单服务`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, catalog = {
            started.countDown()
            release.await()
            null
        }, query = { _, _ -> throw AssertionError("清单不可用时不应探测") })
        fun command(id: String?): String {
            val plan = prepareIdeaTools(AgentType.CLAUDE, endpoint, probe::prepared)
            return launchCommand("/bin/zsh", AgentType.CLAUDE, plan.listing, id, ideaMcp = plan.endpoint).last()
        }
        try {
            val first = command(null)
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(first.contains(endpoint.url))
            assertFalse(first.contains("idea_more"))
            val resume = command("abc")
            assertTrue(resume.contains("--resume"))
            assertTrue(resume.contains(endpoint.url))
            assertFalse(resume.contains("--disallowedTools"))
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `同一 shell 轮流打开使用不同 Claude 的工程，分别定位和验证一次`() = runBlocking {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")))
        val dir = Files.createTempDirectory("imux projects ")
        try {
            fun script(path: Path, body: String): Path {
                Files.writeString(path, "#!/bin/sh\nset -eu\n$body\n")
                check(path.toFile().setExecutable(true))
                return path
            }
            // 模拟按工作目录设置 PATH 的登录脚本，切到临时目录后仍应调用工程选中的程序。
            val shell = script(dir.resolve("shell"), """
                printf '%s\n' login >> "${'$'}PWD/logins"
                export PATH="${'$'}PWD/bin:${'$'}PATH"
                exec /bin/sh -c "${'$'}4"
            """.trimIndent())
            val projects = listOf("one", "two").map {
                val root = Files.createDirectory(dir.resolve(it))
                script(Files.createDirectory(root.resolve("bin")).resolve("claude"), """
                    test "${'$'}PWD" = "${'$'}CLAUDE_CONFIG_DIR"
                    read -r request
                    printf '%s\n' "${'$'}PWD" >> "${'$'}0.runs"
                    printf '%s\n' '${reply()}'
                """.trimIndent())
                endpoint.copy(projectPath = root.toString())
            }
            val probe = ClaudeToolSearchProbe(this, shell = { shell.toString() }, cache = { dir.resolve("cache") },
                catalog = { names })
            for (project in projects) {
                assertNull(probe.prepared(project))
            }
            awaitProbe()
            repeat(3) {
                for (project in projects) {
                    val plan = probe.prepared(project)
                    awaitProbe()
                    assertEquals(Path.of(project.projectPath, "bin", "claude").toRealPath(), plan?.verifiedExecutable?.path?.toRealPath())
                    assertEquals(project.projectPath, plan?.projectPath)
                }
            }
            for (project in projects) {
                val root = Path.of(project.projectPath)
                assertEquals(listOf("login", "login"), Files.readAllLines(root.resolve("logins")))
                val isolated = Path.of(Files.readAllLines(root.resolve("bin/claude.runs")).single())
                assertFalse(Files.exists(isolated))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `不同工程清单各自持久化，切回原工程继续分组`() = runBlocking {
        val dir = Files.createTempDirectory("claude-test")
        try {
            val binary = Files.createFile(dir.resolve("claude"))
            val other = endpoint.copy(projectPath = "/other")
            val newTool = """{"name":"mcp__idea_more__new_tool","isLoaded":false}"""
            val calls = mutableListOf<String>()
            fun newProbe() = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { dir.resolve("cache") },
                catalog = { if (it == other) names + "new_tool" else names },
                query = { _, target ->
                    ClaudeProbeReply(binary.toString(), target?.let {
                        calls.add(it.projectPath)
                        if (it.projectPath == other.projectPath) reply("$direct,$deferred,$newTool") else reply()
                    })
                })
            repeat(2) {
                val probe = newProbe()
                assertNull(probe.prepared(endpoint))
                assertNull(probe.prepared(other))
                awaitProbe()
                assertEquals(listOf("analyze_calls"), probe.prepared(endpoint)?.deferredTools)
                assertEquals(listOf("analyze_calls", "new_tool"), probe.prepared(other)?.deferredTools)
                awaitProbe()
                assertEquals(listOf("analyze_calls"), probe.prepared(endpoint)?.deferredTools)
                awaitProbe()
                assertEquals(listOf("/other", "/project"), calls.sorted())
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `zsh 别名匹配时后台调用按需加载，换程序后恢复完整工具`() {
        assumeTrue(Files.isExecutable(Path.of("/bin/zsh")))
        val dir = Files.createTempDirectory("imux-alias")
        val binary = Files.createSymbolicLink(dir.resolve("claude"), Path.of("/bin/echo"))
        val executable = checkNotNull(ClaudeExecutable.resolve("alias claude='$binary --flag'"))
        fun run(alias: String): String {
            val config = com.github.izerui.imux.agent.AgentMcpConfig(
                split.copy(verifiedExecutable = executable), "引导", null, toolListing = McpToolListing.COMMON_THEN_SEARCH,
            )
            val script = com.github.izerui.imux.agent.oneShotAgentInvocation("/bin/zsh", AgentType.CLAUDE, "/project", config)
                .command.last()
            val process = ProcessBuilder("/bin/zsh", "-f", "-c", "alias claude='$alias'; eval \"\$1\"", "test", script)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 0, process.waitFor())
            assertTrue(output, output.contains("--append-system-prompt 引导"))
            assertTrue(output, output.contains("--output-format stream-json"))
            return output
        }
        try {
            assertTrue(run("$binary --flag").contains("--disallowedTools"))
            assertFalse(run("$binary --different").contains("idea_more"))
            assertFalse(run("/usr/bin/env /bin/echo").contains("idea_more"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `PowerShell 续聊按实际程序路径选择配置并保留会话参数`() {
        val executable = Path.of("user's apps", "claude.exe").toAbsolutePath().toString()
        val command = launchCommand("powershell.exe", AgentType.CLAUDE, McpToolListing.COMMON_THEN_SEARCH, "abc",
            ideaMcp = split.copy(verifiedExecutable = ClaudeExecutable.resolve(executable))).last()
        assertTrue(command.contains("Get-Command claude"))
        assertTrue(command.contains("-eq '${executable.replace("'", "''")}'"))
        assertTrue(command.substringBefore("} else { & { \$args }").contains("--disallowedTools"))
        val fallback = command.substringAfter("} else { & { \$args }")
        assertTrue(fallback.contains("--mcp-config"))
        assertFalse(fallback.contains("idea_more"))
        assertTrue(command.contains("claude @imuxClaudeMcp --resume 'abc'"))
    }

    @Test
    fun `旧程序仍在时切换路径，当次转移即撤掉过滤参数，后台验证新程序`() = runBlocking {
        assumeTrue(Files.isExecutable(Path.of("/bin/echo")) && Files.isExecutable(Path.of("/bin/sh")))
        val dir = Files.createTempDirectory("imux path ")
        val old = dir.resolve("old")
        val current = dir.resolve("new")
        try {
            for (folder in listOf(old, current)) {
                Files.createSymbolicLink(Files.createDirectory(folder).resolve("claude"), Path.of("/bin/echo"))
            }
            var path = old
            val tested = mutableListOf<Path>()
            val probe = ClaudeToolSearchProbe(this, shell = { "/bin/sh" }, cache = { dir.resolve("verified") }, catalog = { names },
                query = { _, target ->
                    if (target != null) tested.add(path)
                    ClaudeProbeReply(path.resolve("claude").toString(), target?.let { reply() })
                })
            fun transfer(): String {
                val plan = prepareIdeaTools(AgentType.CLAUDE, endpoint, probe::prepared)
                val script = launchCommand("/bin/sh", AgentType.CLAUDE, plan.listing, null,
                    ideaMcp = plan.endpoint, initialPrompt = "接上次的任务").last()
                val process = ProcessBuilder("/bin/sh", "-c", script).apply {
                    environment()["PATH"] = path.toString()
                }.redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertEquals(output, 0, process.waitFor())
                assertTrue(output, output.contains(endpoint.url))
                assertTrue(output, output.trim().endsWith("-- 接上次的任务"))
                return output
            }
            assertNull(probe.prepared(endpoint))
            awaitProbe()
            assertTrue(transfer().contains("--disallowedTools"))
            awaitProbe()
            path = current
            val switched = transfer()
            assertFalse(switched.contains("--disallowedTools"))
            assertFalse(switched.contains("idea_more"))
            awaitProbe()
            probe.prepared(endpoint)
            awaitProbe()
            assertTrue(transfer().contains("idea_more"))
            awaitProbe()
            assertEquals(listOf(old, current), tested)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
