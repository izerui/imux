package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class ClaudeToolSearchProbeTest {
    private val endpoint = IdeaMcpEndpoint(64342, "/project", listOf("analyze_calls"))
    private val names = setOf("search_symbol", "analyze_calls")
    private val direct = """{"name":"mcp__idea__search_symbol","isLoaded":true}"""
    private val deferred = """{"name":"mcp__idea_more__analyze_calls","isLoaded":false}"""

    private fun reply(tools: String = "$direct,$deferred", search: String = "") =
        """{"type":"control_response","response":{"subtype":"success","request_id":"imux-tool-search","response":{"mcpTools":[$tools]$search}}}"""

    private suspend fun CoroutineScope.awaitProbe() = coroutineContext.job.children.toList().joinAll()

    @Test
    fun `早期响应没有搜索开关时检查实际分组，新版明确关闭搜索时退回单服务`() {
        fun accepts(line: String) = runBlocking {
            val probe = ClaudeToolSearchProbe(
                this, shell = { "test" }, cache = { null },
                query = { _, _ -> ClaudeProbeReply(ProcessHandle.current().info().command().get(), line) })
            probe.supports(endpoint, names)
            awaitProbe()
            probe.supports(endpoint, names)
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
    fun `超时后重试，跨工程和重启复用，升级后重新验证`() = runBlocking {
        val dir = Files.createTempDirectory("claude-test")
        try {
            val binary = Files.writeString(dir.resolve("claude"), "v1")
            val calls = mutableListOf<IdeaMcpEndpoint?>()
            fun newProbe() = ClaudeToolSearchProbe(
                this, shell = { "zsh" }, cache = { dir.resolve("cache") },
                query = { _, target ->
                    calls.add(target)
                    if (calls.size == 1) throw TimeoutException()
                    ClaudeProbeReply(binary.toString(), target?.let { reply() })
                })

            val probe = newProbe()
            assertFalse(probe.supports(endpoint, names))
            awaitProbe()
            assertFalse(probe.supports(endpoint, names))
            awaitProbe()
            assertTrue(probe.supports(endpoint, names))
            assertTrue(probe.supports(endpoint.copy(projectPath = "/other"), names))
            assertEquals(listOf(endpoint, endpoint), calls)
            val restarted = newProbe()
            assertFalse(restarted.supports(endpoint, names))
            awaitProbe()
            assertTrue(restarted.supports(endpoint, names))
            assertEquals(listOf(endpoint, endpoint, null), calls)
            Files.writeString(binary, "version 2")
            assertFalse(restarted.supports(endpoint, names))
            awaitProbe()
            assertTrue(restarted.supports(endpoint, names))
            assertEquals(listOf(endpoint, endpoint, null, endpoint), calls)
            assertFalse(restarted.supports(endpoint, names + "new_tool"))
            awaitProbe()
            assertEquals(5, calls.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `无法确认安装路径时不沿用上次成功结果`() = runBlocking {
        var calls = 0
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, query = { _, _ ->
            ClaudeProbeReply("claude", if (++calls == 1) reply() else null)
        })
        assertFalse(probe.supports(endpoint, names))
        awaitProbe()
        assertFalse(probe.supports(endpoint, names))
        awaitProbe()
        assertEquals(2, calls)
    }

    @Test(timeout = 10_000)
    fun `检测未返回时连续启动使用完整工具，成功后新窗口才分组`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val binary = Files.createTempFile("claude-test", ".exe")
        val probe = ClaudeToolSearchProbe(this, shell = { "test" }, cache = { null }, query = { _, _ ->
            calls.incrementAndGet()
            started.countDown()
            release.await()
            ClaudeProbeReply(binary.toString(), reply())
        })
        fun plan() = prepareIdeaTools(AgentType.CLAUDE, endpoint.copy(deferredTools = emptyList()), probe::supports) { names }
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
            assertEquals(endpoint, next.endpoint)
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            Files.deleteIfExists(binary)
        }
    }
}
