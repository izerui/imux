package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.mcp.LocalMcpHandler
import com.github.izerui.imux.mcp.McpRpcReply
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.netty.buffer.ByteBufInputStream
import io.netty.handler.codec.http.FullHttpRequest
import java.io.Reader

const val SESSION_MCP_PATH = "/imux/session-mcp"

open class SessionMcpHandler : LocalMcpHandler(SESSION_MCP_PATH) {
    private val service get() = SessionMcpService.getInstance()
    override val scope get() = service.scope
    override fun receiver(token: String): ((JsonObject) -> McpRpcReply)? = service.protocol(token)?.let { it::receive }

    /**
     * 比其他入口宽：Claude 的钩子会带上提问与回答全文；会话之间传话没有字数上限，太长的收下后由 imux 存成文件（INLINE_TEXT_CHARS），
     * 不能在这里先被一个看不懂的 413 挡掉。
     */
    override val maxBodyBytes: Int get() = 16 * 1024 * 1024

    override fun readBody(request: FullHttpRequest) =
        if (request.uri() == "$SESSION_MCP_PATH?progress-hook") {
            // Claude attaches prompt/answer text. Skip it without building a second in-memory JSON tree.
            ByteBufInputStream(request.content().duplicate()).reader(Charsets.UTF_8).use(::readProgressHook).apply {
                val env = modelEnvironment(request.headers()::get)
                if (env != null) add("model_environment", env)
            }
        } else super.readBody(request)
}

internal fun modelEnvironment(header: (String) -> String?): JsonObject? {
    val result = JsonObject()
    for ((name, key) in modelHeaders) {
        val value = header(name)?.trim() ?: continue
        if (value.length <= 256 && !value.startsWith('$')) result.addProperty(key, value)
    }
    return result.takeIf { it.size() > 0 }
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
            else -> reader.skipValue()
        }
    }
    reader.endObject()
    require(reader.peek() == JsonToken.END_DOCUMENT)
    require(result.has("hook_event_name"))
    result
}

private fun optionalString(reader: JsonReader): String? =
    if (reader.peek() == JsonToken.STRING) reader.nextString() else null.also { reader.skipValue() }
