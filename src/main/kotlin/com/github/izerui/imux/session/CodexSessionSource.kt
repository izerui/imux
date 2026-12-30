package com.github.izerui.imux.session

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import java.nio.file.Files
import java.nio.file.Path

/** 会话列表与进程探测必须用同一来源判据，不能把同进程的子任务认成用户的终端。 */
internal fun isInteractiveCodexSession(meta: String): Boolean =
    runCatching {
        val record = JsonParser.parseString(meta).asJsonObject
        if (record.get("type")?.asString != "session_meta") return false
        isInteractiveCodexThread(record.getAsJsonObject("payload") ?: return false)
    }.getOrDefault(false)

/** 历史记录省略 thread_source，恢复响应中同一字段可能是显式的 threadSource: null。 */
internal fun isInteractiveCodexThread(info: JsonObject): Boolean {
    val origin = info["threadSource"] ?: info["thread_source"]
    if (origin != null && !origin.isJsonNull && (!origin.isJsonPrimitive || origin.asString != "user")) return false
    val source = info["source"] ?: return true
    return source.isJsonPrimitive && source.asString in setOf("cli", "vscode")
}

/** 只读首行；写入未完成、文件已关闭删除或不可读时不猜测会话身份。 */
internal fun isInteractiveCodexRollout(path: String): Boolean =
    runCatching {
        Files.newBufferedReader(Path.of(path)).use { reader ->
            reader.readLine()?.let(::isInteractiveCodexSession) == true
        }
    }.getOrDefault(false)
