package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.readIdeaToolCatalog
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress

class IdeaToolCatalogTest {
    @Test
    fun `IDEA 分页失败不展示残缺清单并可重新读取`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val endpoint = IdeaMcpEndpoint(server.address.port, "/project")
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/stream") { exchange ->
            exchange.use {
                val json = if (it.requestMethod == "DELETE") null else
                    JsonParser.parseReader(it.requestBody.reader()).asJsonObject
                val method = json?.get("method")?.asString ?: "DELETE"
                val cursor = json?.getAsJsonObject("params")?.get("cursor")?.asString
                val headers = it.requestHeaders
                events += "$method:${headers.getFirst("IJ_MCP_SERVER_PROJECT_PATH")}:${headers.getFirst("Mcp-Session-Id")}:$cursor"
                val result = when (method) {
                    "initialize" -> {
                        it.responseHeaders.add("Mcp-Session-Id", "test-session")
                        """{"protocolVersion":"2025-06-18"}"""
                    }
                    "tools/list" -> when {
                        cursor == null -> """{"tools":[{"name":"read_file","description":"Read an IDE file"}],"nextCursor":"second"}"""
                        events.size == 4 -> """{}"""
                        else -> """{"tools":[{"name":"new_tool","description":"Inspect a new object"},{"name":"read_file"}]}"""
                    }
                    else -> null
                }
                if (result == null) it.sendResponseHeaders(202, -1)
                else {
                    val body = """{"jsonrpc":"2.0","id":${json!!["id"]},"result":$result}""".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
        }
        server.start()
        try {
            assertNull(readIdeaToolCatalog(endpoint))
            val catalog = readIdeaToolCatalog(endpoint)!!
            assertEquals(mapOf("new_tool" to "Inspect a new object", "read_file" to "Read an IDE file"), catalog)
            val pages = sessionInfoPages(com.github.izerui.imux.model.AgentType.CODEX,
                com.github.izerui.imux.session.SessionUsage(), null, listOf(InfoRow("idea")),
                mapOf("idea" to catalog.keys.toList()), catalog.mapKeys { "mcp__idea__${it.key}" })
            val rows = pages.first().rows.single().children!!.rows
            assertEquals("Inspect a new object", rows.first().detail)
            assertEquals(sessionToolLabel("mcp__idea__read_file")!!.second, rows.last().detail)
            val expected = listOf("initialize:/project:null:null", "notifications/initialized:/project:test-session:null",
                "tools/list:/project:test-session:null", "tools/list:/project:test-session:second",
                "DELETE:/project:test-session:null")
            assertEquals(expected + expected, events)
        } finally {
            server.stop(0)
        }
    }
}
