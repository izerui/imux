package com.github.izerui.imux.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ClaudeToolSearchProbeTest {
    private val endpoint = IdeaMcpEndpoint(64342, "/project", listOf("analyze_calls"))
    private val names = setOf("search_symbol", "analyze_calls")
    private val direct = """{"name":"mcp__idea__search_symbol","isLoaded":true}"""
    private val deferred = """{"name":"mcp__idea_more__analyze_calls","isLoaded":false}"""

    private fun reply(tools: String = "$direct,$deferred", search: String = "") =
        """{"type":"control_response","response":{"subtype":"success","request_id":"imux-tool-search","response":{"mcpTools":[$tools]$search}}}"""

    @Test
    fun `早期响应没有搜索开关时检查实际分组，新版明确关闭搜索时退回单服务`() {
        fun accepts(line: String) = ClaudeToolSearchProbe(query = { line }).supports(endpoint, names)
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
    fun `探测超时下次可重试，成功后复用十分钟，切换工程重新确认`() {
        var calls = 0
        var now = 0L
        val probe = ClaudeToolSearchProbe(query = {
            if (++calls == 1) throw TimeoutException()
            reply()
        }, clock = { now })
        assertFalse(probe.supports(endpoint, names))
        assertTrue(probe.supports(endpoint, names))
        assertTrue(probe.supports(endpoint, names))
        assertEquals(2, calls)
        now = TimeUnit.MINUTES.toNanos(10)
        assertTrue(probe.supports(endpoint, names))
        assertEquals(3, calls)
        assertTrue(probe.supports(endpoint.copy(projectPath = "/other"), names))
        assertEquals(4, calls)
    }
}
