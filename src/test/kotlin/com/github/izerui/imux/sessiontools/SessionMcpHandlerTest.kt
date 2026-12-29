package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.mcp.LocalMcpHandler
import com.github.izerui.imux.mcp.McpRpcReply
import com.github.izerui.imux.mcp.McpToolResult
import com.google.gson.JsonObject
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.embedded.EmbeddedChannel
import io.netty.handler.codec.http.DefaultFullHttpRequest
import io.netty.handler.codec.http.FullHttpResponse
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpMethod
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.QueryStringDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.SocketAddress

/**
 * 请求真的走一遍本机入口（鉴权、请求头、大小检查、读正文、分派），只换掉要 IDE 才有的会话服务。
 * 失败时用户看到的是：长内容还没轮到 imux 存成文件，就被一个没有说明的 413 挡掉。
 */
class SessionMcpHandlerTest {
    private class LocalChannel : EmbeddedChannel(ChannelInboundHandlerAdapter()) {
        override fun localAddress0(): SocketAddress = InetSocketAddress("127.0.0.1", PORT)
        override fun remoteAddress0(): SocketAddress = InetSocketAddress("127.0.0.1", 50_000)
    }

    private val unconfined = CoroutineScope(Dispatchers.Unconfined)

    private inner class SessionEntry(private val received: (JsonObject) -> McpRpcReply) : SessionMcpHandler() {
        override val scope get() = unconfined
        override fun receiver(token: String) = received.takeIf { token == TOKEN }
    }

    private inner class DefaultEntry(private val received: (JsonObject) -> McpRpcReply) : LocalMcpHandler("/imux/other") {
        override val scope get() = unconfined
        override fun receiver(token: String) = received.takeIf { token == TOKEN }
    }

    private fun post(handler: LocalMcpHandler, uri: String, body: String): Int {
        val channel = LocalChannel()
        val request = DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, uri, Unpooled.copiedBuffer(body, Charsets.UTF_8))
        request.headers()
            .set(HttpHeaderNames.HOST, "127.0.0.1:$PORT")
            .set(HttpHeaderNames.AUTHORIZATION, "Bearer $TOKEN")
            .set(HttpHeaderNames.CONTENT_TYPE, "application/json")
            .set(HttpHeaderNames.ACCEPT, "application/json, text/event-stream")
        try {
            assertTrue(handler.process(QueryStringDecoder(uri), request, channel.pipeline().firstContext()))
            val response = channel.readOutbound<FullHttpResponse>()
            return response.status().code().also { response.release() }
        } finally {
            request.release()
            channel.finishAndReleaseAll()
        }
    }

    @Test
    fun `传话的长正文经过会话工具入口，原样到达后端`() {
        var sent: String? = null
        val backend = object : SessionToolsBackend {
            private fun none() = McpToolResult(JsonObject())
            override suspend fun status() = none()
            override suspend fun enable(agent: String?) = none()
            override suspend fun disable() = none()
            override suspend fun reviewOnce(agent: String?, instruction: String?) = none()
            override suspend fun sendToSession(sessionId: String, text: String, change: com.github.izerui.imux.session.SessionUpdate) = none().also { sent = text }
        }
        val text = "第一行\n\"引号\"" + "字".repeat(300_000)
        val call = JsonObject().apply {
            addProperty("jsonrpc", "2.0"); addProperty("id", 1); addProperty("method", "tools/call")
            add("params", JsonObject().apply {
                addProperty("name", "send_to_session")
                add("arguments", JsonObject().apply { addProperty("session_id", "s2"); addProperty("text", text) })
            })
        }
        assertEquals(200, post(SessionEntry(SessionMcpProtocol(backend, unconfined)::receive), SESSION_MCP_PATH, call.toString()))
        assertEquals(text, sent)
        // 工具说明里也不能写上限，否则 CLI 自己就先拦下了
        val schema = SessionMcpProtocol.tools().map { it.asJsonObject }.single { it["name"].asString == "send_to_session" }.getAsJsonObject("inputSchema")
        assertFalse(schema.getAsJsonObject("properties").getAsJsonObject("text").has("maxLength"))
    }

    @Test
    fun `带长回答的进度钩子照旧进得来，只留下元信息`() {
        var received: JsonObject? = null
        val entry = SessionEntry { received = it; McpRpcReply(200, null) }
        val body = """{"hook_event_name":"Stop","session_id":"s1","last_assistant_message":"${"x".repeat(200_000)}"}"""
        assertEquals(200, post(entry, "$SESSION_MCP_PATH?progress-hook", body))
        assertEquals("""{"hook_event_name":"Stop","session_id":"s1"}""", received.toString())
    }

    @Test
    fun `没放宽的入口正文到 64 KB 照收，多一个字节就拒绝、不交给后端`() {
        var received: JsonObject? = null
        val entry = DefaultEntry { received = it; McpRpcReply(200, null) }
        fun body(bytes: Int) = """{"a":"${"x".repeat(bytes - 8)}"}"""
        assertEquals(413, post(entry, "/imux/other", body(64 * 1024 + 1)))
        assertNull(received)
        assertEquals(200, post(entry, "/imux/other", body(64 * 1024)))
        assertTrue(received != null)
    }

    private companion object {
        const val PORT = 63342
        const val TOKEN = "token"
    }
}
