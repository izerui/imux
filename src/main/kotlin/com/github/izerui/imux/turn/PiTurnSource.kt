package com.github.izerui.imux.turn

import com.github.izerui.imux.session.JsonLineScanner
import com.github.izerui.imux.session.PiStopReason
import java.nio.file.Path

/**
 * Pi 的轮次来源：会话记录逐行认信号（[PiTurnSignals]），另外接 Pi 扩展的 `agent_settled` 上报收口。
 *
 * error / length 写入会话记录时不算结束（Pi 可能自动重试或压缩后重试），先保持执行中；扩展确认这一轮最终失败后
 * 报来收口（[settlement]），且收口的正是最后一条用户或助手消息时才结束——之后又开始了新一轮的，旧收口不算。
 * 为此这里记着会话记录里最后一条用户或助手消息的 id。
 */
internal class PiTurnSource(record: Path) : TurnSource {
    private val lines = RecordTurnSource(record, PiTurnSignals)

    /** 会话记录里最后一条用户或助手消息的 id；监控线程读写。 */
    @Volatile private var lastMessageId: String? = null

    override val files: List<TurnFile> get() = lines.files

    override fun initialState(tail: List<String>): TurnState? =
        lines.initialState(tail)?.also { lastMessageId = lastMessageId(tail) }

    override fun parse(previous: TurnState, inputs: List<TurnInput>): TurnParseResult {
        val result = lines.parse(previous, inputs)
        lastMessageId(inputs.appendedLines())?.let { lastMessageId = it }
        return result
    }

    override fun settles(settlement: TurnSettlement): Boolean = lastMessageId == settlement.messageId

    companion object {
        /** 扩展报来的 `agent_settled`：只有最终失败（error、length）才要收口，正常 stop 由会话记录直接判定，不重复提醒。 */
        fun settlement(stopReason: PiStopReason, messageId: String): TurnSettlement? =
            if (stopReason == PiStopReason.ERROR || stopReason == PiStopReason.LENGTH) TurnSettlement(messageId) else null

        private const val PI_MESSAGE = "message"
        private const val PI_USER = "user"
        private const val PI_ASSISTANT = "assistant"

        private fun lastMessageId(lines: List<String>): String? =
            lines
                .asReversed()
                .firstNotNullOfOrNull { line ->
                    if (JsonLineScanner.topLevelStringValue(line, "type") != PI_MESSAGE) return@firstNotNullOfOrNull null
                    val role = JsonLineScanner.objectStringValue(line, "message", "role")
                    if (role != PI_USER && role != PI_ASSISTANT) return@firstNotNullOfOrNull null
                    JsonLineScanner.topLevelStringValue(line, "id")
                }
    }
}
