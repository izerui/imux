package com.github.izerui.imux.voice

import com.google.gson.Gson
import com.google.gson.JsonObject

/** 桥进程 stdout 上行的事件。 */
sealed interface VoiceEvent {
    data object Ready : VoiceEvent

    data object Started : VoiceEvent

    data class Volume(val value: Double) : VoiceEvent

    data class Temp(val text: String) : VoiceEvent

    data class Final(val text: String) : VoiceEvent

    data class Error(val code: String?, val message: String) : VoiceEvent

    data object Complete : VoiceEvent
}

/** 发往桥进程 stdin 的命令。 */
sealed interface VoiceCommand {
    fun toLine(): String

    data object Start : VoiceCommand {
        override fun toLine() = """{"type":"start"}"""
    }

    data object Stop : VoiceCommand {
        override fun toLine() = """{"type":"stop"}"""
    }

    data object Cancel : VoiceCommand {
        override fun toLine() = """{"type":"cancel"}"""
    }

    data object Shutdown : VoiceCommand {
        override fun toLine() = """{"type":"shutdown"}"""
    }

    /** IDE 端采集 PCM 的兜底通道（本期不发送）。[pcmBase64] 为 48k/16bit/单声道小端 PCM。 */
    data class Audio(val pcmBase64: String) : VoiceCommand {
        override fun toLine() = """{"type":"audio","pcm":"$pcmBase64"}"""
    }
}

/**
 * voice-bridge.mjs 的 JSON-lines 协议。桥的 stderr 有腾讯库的 profiling 噪音，
 * 能走到这里的已是干净行；坏行或未知 type 返回 null，由调用方忽略，不抛异常。
 */
object VoiceProtocol {
    private val gson = Gson()

    fun parseEvent(line: String): VoiceEvent? =
        try {
            decodeEvent(line)
        } catch (_: Exception) {
            // JSON 语法合法不代表字段类型正确，坏帧不能终止 stdout 消费。
            null
        }

    private fun decodeEvent(line: String): VoiceEvent? {
        val json =
            try {
                gson.fromJson(line, JsonObject::class.java) ?: return null
            } catch (_: Exception) {
                return null
            }
        return when (json.get("type")?.takeIf { !it.isJsonNull }?.asString) {
            "ready" -> VoiceEvent.Ready
            "started" -> VoiceEvent.Started
            "complete" -> VoiceEvent.Complete
            "volume" -> json.get("value")?.takeIf { !it.isJsonNull }?.asDouble?.let { VoiceEvent.Volume(it) }
            "temp" -> json.get("text")?.asString?.takeIf { it.isNotEmpty() }?.let { VoiceEvent.Temp(it) }
            "final" -> json.get("text")?.asString?.takeIf { it.isNotEmpty() }?.let { VoiceEvent.Final(it) }
            "error" -> {
                val code = json.get("code")?.takeIf { !it.isJsonNull }?.let { if (it.isJsonPrimitive) it.asString else it.toString() }
                val message = json.get("message")?.takeIf { !it.isJsonNull }?.asString ?: ""
                VoiceEvent.Error(code, message)
            }
            else -> null
        }
    }
}
