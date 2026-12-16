package com.github.izerui.imux.keepalive

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.mcp.mcpHeaderRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 保温 mod 发给 imux 的请求要过 imux 会话入口（与 MCP 共用的 LocalMcpHandler）的请求头检查，否则整条通道回 406。 */
class KeepaliveModHeadersTest {
    private val post = SourceCode("src/main/claude-mods/imux-cache-keepalive/hooks/register.ts").bodyAfter("async function post(\$, event)", '{')

    private fun header(name: String): String =
        Regex(Regex.escape(name) + """: "([^"]*)"""").find(post)?.groupValues?.get(1) ?: error("register.ts 的 post 里没有 $name 请求头")

    @Test
    fun `mod 实际发出的请求头能通过 imux 会话入口的检查`() {
        assertNull(mcpHeaderRejection(contentType = header("\"Content-Type\""), accept = header("Accept")))
    }

    @Test
    fun `正文不是 JSON 回 415，少了 text-event-stream 回 406`() {
        assertEquals(415, mcpHeaderRejection(contentType = "text/plain", accept = header("Accept")))
        assertEquals(406, mcpHeaderRejection(contentType = "application/json", accept = "*/*"))
    }

    @Test
    fun `会话入口用这一个函数判请求头`() {
        val handler = SourceCode("src/main/kotlin/com/github/izerui/imux/mcp/LocalMcpHandler.kt")
        assertEquals("请求头只在一处判", 1, Regex("mcpHeaderRejection\\(").findAll(handler.normalized).count() - 1)
    }
}
