package com.github.izerui.imux.speech

import com.github.izerui.imux.peer.mcp.PeerToolResult
import com.github.izerui.imux.peer.mcp.SpeechToolAction
import com.google.gson.JsonObject

/** 朗读开关能做的事，供 MCP 工具调用；真实实现就是 [SpeechService]，测试可换成假的。 */
interface SpeechControl {
    val snapshot: SpeechSnapshot
    val featureEnabled: Boolean

    fun isTarget(target: SpeechTarget): Boolean

    fun enable(target: SpeechTarget): Boolean

    fun disable(): Boolean
}

/**
 * 一个终端会话通过 `imux_session` 调用的朗读开关，只作用于调用方自己这个会话（[target] 由插件按凭证给出）。
 * 须在 EDT 上调用。开、关不另弹通知：喇叭按钮的红色与红框就是看得见的结果。
 */
internal class SpeechSessionTools(
    private val target: () -> SpeechTarget?,
    private val control: SpeechControl,
) {
    fun run(action: SpeechToolAction): PeerToolResult {
        val self = target() ?: return failed("session_closed")
        return when (action) {
            SpeechToolAction.STATUS -> status(self)
            SpeechToolAction.ENABLE -> enable(self)
            SpeechToolAction.DISABLE -> disable(self)
        }
    }

    private fun status(self: SpeechTarget): PeerToolResult {
        val on = control.isTarget(self)
        val snapshot = control.snapshot
        return PeerToolResult(
            JsonObject().apply {
                addProperty("enabled", on)
                addProperty("speaking", on && snapshot.speaking)
                addProperty("feature_enabled", control.featureEnabled)
                // 开在别的会话上：说明一下，免得模型以为没开
                addProperty("reading_other_session", !on && snapshot.target != null)
                // 用户说了停止口令、还没说完新的要求：这一轮剩下的不念
                addProperty("stopped_for_user", on && snapshot.heldForUser)
                if (on) snapshot.error?.let { addProperty("last_error", it) }
            },
        )
    }

    private fun enable(self: SpeechTarget): PeerToolResult {
        if (control.isTarget(self)) return outcome("already_enabled")
        if (!control.featureEnabled) return failed("feature_disabled")
        val switched = control.snapshot.target != null
        if (!control.enable(self)) return failed("feature_disabled")
        return outcome(if (switched) "switched_from_other_session" else "enabled")
    }

    private fun disable(self: SpeechTarget): PeerToolResult {
        if (!control.isTarget(self)) return outcome("already_disabled")
        control.disable()
        return outcome("disabled")
    }

    private fun outcome(value: String) = PeerToolResult(JsonObject().apply { addProperty("outcome", value) })

    private fun failed(reason: String) = PeerToolResult(JsonObject().apply { addProperty("reason", reason) }, failed = true)
}
