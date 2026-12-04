package com.github.izerui.imux.voice

import com.github.izerui.imux.peer.mcp.PeerToolResult
import com.google.gson.JsonObject

/** 对话和手机只改同一份电脑端偏好，不启动麦克风。调用方在 EDT 执行。 */
internal fun continuousDictationSettings(settings: VoiceSettings, enabled: Boolean?): PeerToolResult {
    if (enabled != null) settings.update { it.copy(stopAfterSend = !enabled) }
    return PeerToolResult(JsonObject().apply {
        addProperty("continuous_dictation", !settings.state.stopAfterSend)
        addProperty("auto_submit", settings.state.autoSubmit)
        addProperty("scope", "application")
    })
}
