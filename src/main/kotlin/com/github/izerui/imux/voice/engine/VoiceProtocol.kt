package com.github.izerui.imux.voice.engine

import com.google.gson.Gson
import com.google.gson.JsonObject

/** 桥进程 stdout 上行的事件。 */
sealed interface VoiceEvent {
    data object Ready : VoiceEvent

    data object Started : VoiceEvent

    data class Temp(val text: String) : VoiceEvent

    data class Final(val text: String) : VoiceEvent

    data class Error(val code: String?, val message: String) : VoiceEvent

    data object Complete : VoiceEvent
}

/** 发往桥进程 stdin 的命令。 */
enum class VoiceCommand(private val type: String) {
    START("start"),
    STOP("stop"),
    CANCEL("cancel"),
    SHUTDOWN("shutdown"),
    ;

    fun toLine(): String = """{"type":"$type"}"""
}

/**
 * voice-bridge.mjs 的 JSON-lines 协议。桥的 stderr 有腾讯库的 profiling 噪音，
 * 能走到这里的已是干净行；坏行或未知 type 返回 null，由调用方忽略，不抛异常。
 */
object VoiceProtocol {
    /** 麦克风授权被拒；其余错误码只作日志与通用文案的补充。 */
    const val MIC_PERMISSION_DENIED = "MIC_PERMISSION_DENIED"

    private val gson = Gson()

    fun parseEvent(line: String): VoiceEvent? =
        try {
            decodeEvent(line)
        } catch (_: Exception) {
            // JSON 语法合法不代表字段类型正确，坏帧不能终止 stdout 消费。
            null
        }

    private fun decodeEvent(line: String): VoiceEvent? {
        val json = gson.fromJson(line, JsonObject::class.java) ?: return null
        return when (json.get("type")?.takeIf { !it.isJsonNull }?.asString) {
            "ready" -> VoiceEvent.Ready
            "started" -> VoiceEvent.Started
            "complete" -> VoiceEvent.Complete
            "temp" -> json.get("text")?.asString?.takeIf { it.isNotEmpty() }?.let { VoiceEvent.Temp(it) }
            "final" -> json.get("text")?.asString?.takeIf { it.isNotEmpty() }?.let { VoiceEvent.Final(it) }
            "error" -> {
                val code = json.get("code")?.takeIf { !it.isJsonNull }?.let { if (it.isJsonPrimitive) it.asString else it.toString() }
                val message = json.get("message")?.takeIf { !it.isJsonNull }?.asString ?: ""
                VoiceEvent.Error(code, message)
            }
            // volume 等未知类型（旧版桥脚本）直接忽略
            else -> null
        }
    }
}
