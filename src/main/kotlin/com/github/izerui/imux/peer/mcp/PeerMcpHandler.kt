package com.github.izerui.imux.peer.mcp

import com.github.izerui.imux.mcp.LocalMcpHandler
import com.github.izerui.imux.mcp.McpRequestTooLargeException
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.netty.buffer.ByteBufInputStream
import io.netty.handler.codec.http.FullHttpRequest
import java.io.Reader

const val SESSION_MCP_PATH = "/imux/session-mcp"

class PeerMcpHandler : LocalMcpHandler(SESSION_MCP_PATH) {
    private val service get() = PeerMcpService.getInstance()
    override val scope get() = service.scope
    override fun receiver(token: String) = service.protocol(token)?.let { it::receive }

    override fun readBody(request: FullHttpRequest) =
        if (request.uri() == "$SESSION_MCP_PATH?progress-hook") {
            // Claude attaches prompt/answer text. Skip it without building a second in-memory JSON tree.
            // The higher bound applies only to this authenticated metadata-only endpoint.
            if (request.content().readableBytes() > 16 * 1024 * 1024) throw McpRequestTooLargeException()
            ByteBufInputStream(request.content().duplicate()).reader(Charsets.UTF_8).use(::readProgressHook)
        } else super.readBody(request)
}

internal fun readProgressHook(input: Reader): JsonObject = JsonReader(input).use { reader ->
    val result = JsonObject()
    reader.beginObject()
    while (reader.hasNext()) {
        when (val name = reader.nextName()) {
            "hook_event_name", "session_id", "agent_id" -> {
                require(reader.peek() == JsonToken.STRING)
                val value = reader.nextString()
                require(value.length <= 256)
                result.addProperty(name, value)
            }
            // 进度提醒与「刚才：…」只要工具名和 Bash 的说明；字段异常时只丢这一项，不能让整个钩子失败。
            "tool_name" -> optionalString(reader)?.takeIf { it.length <= 256 }?.let { result.addProperty(name, it) }
            "tool_input" -> toolDescription(reader)?.let { result.addProperty("tool_description", it) }
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    require(reader.peek() == JsonToken.END_DOCUMENT)
    require(result.has("hook_event_name"))
    result
}

private const val MAX_TOOL_DESCRIPTION = 80

private fun optionalString(reader: JsonReader): String? =
    if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }

/** 只取 `tool_input.description`（截到 80 字），其余参数一概跳过，不建 JSON 树。 */
private fun toolDescription(reader: JsonReader): String? {
    if (reader.peek() != JsonToken.BEGIN_OBJECT) return null.also { reader.skipValue() }
    var description: String? = null
    reader.beginObject()
    while (reader.hasNext()) {
        if (reader.nextName() == "description") description = optionalString(reader)?.take(MAX_TOOL_DESCRIPTION)
        else reader.skipValue()
    }
    reader.endObject()
    return description
}
