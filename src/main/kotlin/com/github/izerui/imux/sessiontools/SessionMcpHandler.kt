package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.code.design.DESIGN_HOOK_INPUT_FIELDS
import com.github.izerui.imux.mcp.LocalMcpHandler
import com.github.izerui.imux.mcp.McpRequestTooLargeException
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.netty.buffer.ByteBufInputStream
import io.netty.handler.codec.http.FullHttpRequest
import java.io.Reader

const val SESSION_MCP_PATH = "/imux/session-mcp"

class SessionMcpHandler : LocalMcpHandler(SESSION_MCP_PATH) {
    private val service get() = SessionMcpService.getInstance()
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
            // 进度提醒只要工具名；字段异常时只丢这一项，不能让整个钩子失败。
            "tool_name" -> optionalString(reader)?.takeIf { it.length <= 256 }?.let { result.addProperty(name, it) }
            // imux 自己的扩展（目前只有 Pi）报上身份，好把设计提醒放进单独字段；Claude Code 不带这个字段。
            HOOK_CLIENT_FIELD -> optionalString(reader)?.takeIf { it.length <= 32 }?.let { result.addProperty(name, it) }
            // 设计交底提醒只要定位参数（改动的文件、领交底的位置）；Write 的正文等一律跳过，不进内存。
            "tool_input" -> toolInputLocation(reader)?.let { result.add(name, it) }
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    require(reader.peek() == JsonToken.END_DOCUMENT)
    require(result.has("hook_event_name"))
    result
}

/** 只留 [DESIGN_HOOK_INPUT_FIELDS] 里的短字符串与数字；不是对象或一个都没有时为 null。 */
private fun toolInputLocation(reader: JsonReader): JsonObject? {
    if (reader.peek() != JsonToken.BEGIN_OBJECT) return null.also { reader.skipValue() }
    val result = JsonObject()
    reader.beginObject()
    while (reader.hasNext()) {
        val name = reader.nextName()
        val token = reader.peek()
        if (name !in DESIGN_HOOK_INPUT_FIELDS || (token != JsonToken.STRING && token != JsonToken.NUMBER)) {
            reader.skipValue()
            continue
        }
        val value = reader.nextString()
        if (value.length > 4096) continue
        if (token == JsonToken.NUMBER) value.toIntOrNull()?.let { result.addProperty(name, it) }
        else result.addProperty(name, value)
    }
    reader.endObject()
    return result.takeIf { it.size() > 0 }
}

private fun optionalString(reader: JsonReader): String? =
    if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
