package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.IDEA_MCP_PROJECT_HEADER
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI

/** 只连接这个标签启动时注入的本机 IDEA /stream，不使用 CLI 的会话或鉴权信息。 */
internal fun readIdeaToolCatalog(endpoint: IdeaMcpEndpoint): Map<String, String>? {
    var session: String? = null
    fun request(method: String?, id: Int? = null, params: JsonObject = JsonObject()): JsonObject? {
        val connection = URI(endpoint.url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 500
            connection.readTimeout = 1500
            connection.setRequestProperty("Accept", "application/json, text/event-stream")
            connection.setRequestProperty(IDEA_MCP_PROJECT_HEADER, endpoint.projectPath)
            session?.let { connection.setRequestProperty("Mcp-Session-Id", it) }
            if (method == null) {
                connection.requestMethod = "DELETE"
                connection.responseCode
                return null
            }
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            val body = JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("method", method)
                if (id != null) addProperty("id", id)
                add("params", params)
            }
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            check(connection.responseCode in 200..299)
            if (method == "initialize") session = connection.getHeaderField("Mcp-Session-Id")
            if (id == null) return null
            val bytes = connection.inputStream.use { it.readNBytes(2_000_001) }
            check(bytes.size <= 2_000_000)
            val reply = JsonParser.parseString(bytes.toString(Charsets.UTF_8)).asJsonObject
            check(reply["id"]?.asInt == id)
            return checkNotNull(reply.getAsJsonObject("result"))
        } finally {
            connection.disconnect()
        }
    }
    return try {
        request("initialize", 1, JsonObject().apply {
            addProperty("protocolVersion", "2025-06-18")
            add("capabilities", JsonObject())
            add("clientInfo", JsonObject().apply {
                addProperty("name", "imux-session-info")
                addProperty("version", "1")
            })
        })
        request("notifications/initialized")
        val entries = sortedMapOf<String, String>()
        var cursor: String? = null
        var id = 2
        do {
            check(id < 12 && !Thread.currentThread().isInterrupted)
            val page = checkNotNull(request("tools/list", id++, JsonObject().apply {
                cursor?.let { addProperty("cursor", it) }
            }))
            for (tool in page.getAsJsonArray("tools")) {
                val name = tool.asJsonObject["name"].asJsonPrimitive
                check(name.isString && name.asString.isNotBlank())
                val text = tool.asJsonObject["description"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString?.trim().orEmpty()
                if (text.isNotEmpty() || name.asString !in entries) entries[name.asString] = text
            }
            cursor = page["nextCursor"]?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }
        } while (cursor != null)
        entries
    } catch (_: Exception) {
        null
    } finally {
        if (session != null) runCatching { request(null) }
    }
}
