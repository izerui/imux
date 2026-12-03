package com.github.izerui.imux.turn

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.JsonLineScanner
import com.github.izerui.imux.session.PiStopReason

enum class TurnState { WORKING, IDLE }

enum class TurnEvent {
    /** 跃迁到空闲，应当提醒 */
    COMPLETED,

    /** 跃迁到空闲，但不提醒（用户自己中断的） */
    ABORTED,

    /** 无跃迁 */
    NONE,
}

data class TurnTransition(
    val from: TurnState,
    val to: TurnState,
    val event: TurnEvent,
    val timestampMillis: Long? = null,
)

data class TurnParseResult(
    val state: TurnState,
    val transitions: List<TurnTransition>,
    /** 仅 Codex：本批记录里最后一次工具调用的名字，供进度条「刚才：…」；Claude、Pi 由钩子／扩展直接给出，这里不产出。 */
    val lastTool: String? = null,
) {
    val event: TurnEvent
        get() = transitions.lastOrNull { it.event != TurnEvent.NONE }?.event ?: TurnEvent.NONE
}

/**
 * 把会话文件新追加的行解析成轮次状态跃迁。
 *
 * 纯函数，无 IO、无平台依赖——本功能的全部判定规则集中于此，可完整单测。
 * 这是与上一个失败的运行状态标记最实质的区别：那个依赖终端运行时状态，无法离线验证。
 *
 * 进度提醒（该报时刻悄悄提醒 AI 上报进度，见 progress/ProgressNudgePolicy）三端结论：
 * - Claude Code：`--settings` 注入的 http 钩子（PostToolUse 等）回 `additionalContext`，不需用户确认。
 * - Pi：插件扩展在工具结束时询问插件，经 `context` 事件只给下一次请求临时附加，不写会话文件。
 * - Codex：**不做提醒**——它的外部钩子首次需要用户信任，违反「不弹确认」；只从这里解析的 [TurnParseResult.lastTool]
 *   得到进度条「刚才：…」，以及进度线平滑等界面改进。
 */
object TurnSignalParser {

    fun parse(agentType: AgentType, previous: TurnState, lines: List<String>): TurnParseResult {
        var state = previous
        val transitions = mutableListOf<TurnTransition>()
        var lastTool: String? = null

        for (line in lines) {
            if (agentType == AgentType.CODEX) codexTool(line)?.let { lastTool = it }
            val signal = when (agentType) {
                AgentType.CLAUDE -> claudeSignal(line)
                AgentType.CODEX -> codexSignal(line)
                AgentType.PI -> piSignal(line)
            } ?: continue

            if (state != signal.state) {
                val event = if (state == TurnState.WORKING && signal.state == TurnState.IDLE) {
                    signal.eventOnIdle
                } else {
                    TurnEvent.NONE
                }
                val timestamp = JsonLineScanner.topLevelStringValue(line, "timestamp")
                    ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
                transitions += TurnTransition(state, signal.state, event, timestamp)
            }
            state = signal.state
        }

        return TurnParseResult(state, transitions, lastTool)
    }

    /** Codex 的工具调用记录：`response_item` 且 `payload.type` 以 `_call` 结尾；有 name 用 name，否则用类型名去掉 `_call`。只认顶层字段。 */
    private fun codexTool(line: String): String? {
        if (JsonLineScanner.topLevelStringValue(line, "type") != "response_item") return null
        val type = JsonLineScanner.objectStringValue(line, "payload", "type") ?: return null
        if (!type.endsWith("_call")) return null
        return JsonLineScanner.objectStringValue(line, "payload", "name") ?: type.removeSuffix("_call")
    }

    private class Signal(val state: TurnState, val eventOnIdle: TurnEvent)

    /**
     * Claude 用黑名单判定：只有 tool_use 算进行中，其余一律算完成。
     *
     * 实测 8535 条 assistant 记录中 stop_reason 有四种取值：
     * tool_use / end_turn / stop_sequence / null。若只把 end_turn 当完成，
     * 以 stop_sequence 收尾的会话（71 个中有 7 个）永远不会提醒。
     */
    private fun claudeSignal(line: String): Signal? = when {
        line.contains(STOP_REASON_KEY) -> {
            val reason = runCatching { JsonLineScanner.stringValue(line, "stop_reason") }.getOrNull()
            if (reason == TOOL_USE) {
                Signal(TurnState.WORKING, TurnEvent.NONE)
            } else {
                Signal(TurnState.IDLE, TurnEvent.COMPLETED)
            }
        }

        // 工具结果回填，说明这一轮还在跑
        line.contains(USER_RECORD) -> Signal(TurnState.WORKING, TurnEvent.NONE)

        else -> null
    }

    private fun codexSignal(line: String): Signal? {
        // 正文和工具结果也可能包含轮次关键字，只认事件记录的直接字段。
        if (JsonLineScanner.topLevelStringValue(line, "type") != "event_msg") return null
        return when (JsonLineScanner.objectStringValue(line, "payload", "type")) {
            TASK_STARTED -> Signal(TurnState.WORKING, TurnEvent.NONE)
            TASK_COMPLETE -> Signal(TurnState.IDLE, TurnEvent.COMPLETED)
            TURN_ABORTED -> Signal(TurnState.IDLE, TurnEvent.ABORTED)
            else -> null
        }
    }

    /**
     * pi 没有 codex 那样的 task_started / task_complete 事件，判据是 assistant 消息的
     * stopReason，取值为 stop | length | toolUse | error | aborted。
     *
     * error / length 不能在写入时立即算完成：pi 可能自动重试或压缩后重试。
     * 它们先保持 WORKING，最终失败由扩展的 agent_settled 上报收口。
     *
     * 用户消息开启新一轮，但要排掉 toolResult——它的 role 不是 user，
     * 所以按 role 精确匹配即可，不能用「行里含 user」这种子串判断。
     */
    private fun piSignal(line: String): Signal? {
        if (JsonLineScanner.topLevelStringValue(line, "type") != PI_MESSAGE) return null
        return when (JsonLineScanner.objectStringValue(line, "message", "role")) {
            PI_USER -> Signal(TurnState.WORKING, TurnEvent.NONE)
            PI_ASSISTANT -> when (
                PiStopReason.fromWire(JsonLineScanner.objectStringValue(line, "message", "stopReason"))
            ) {
                PiStopReason.STOP -> Signal(TurnState.IDLE, TurnEvent.COMPLETED)
                PiStopReason.ABORTED -> Signal(TurnState.IDLE, TurnEvent.ABORTED)
                PiStopReason.TOOL_USE,
                PiStopReason.ERROR,
                PiStopReason.LENGTH,
                -> Signal(TurnState.WORKING, TurnEvent.NONE)

                null -> null
            }

            else -> null
        }
    }

    private const val STOP_REASON_KEY = "\"stop_reason\""
    private const val TOOL_USE = "tool_use"
    private const val USER_RECORD = "\"type\":\"user\""

    private const val PI_MESSAGE = "message"
    private const val PI_USER = "user"
    private const val PI_ASSISTANT = "assistant"

    private const val TASK_STARTED = "task_started"
    private const val TASK_COMPLETE = "task_complete"
    private const val TURN_ABORTED = "turn_aborted"
}
