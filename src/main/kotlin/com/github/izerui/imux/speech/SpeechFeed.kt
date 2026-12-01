package com.github.izerui.imux.speech

import com.github.izerui.imux.model.AgentType
import java.nio.file.Path
import java.time.Instant

/**
 * 朗读关心的会话事件。由会话记录解码而来（三个 CLI 已统一），朗读自己不认识记录格式：
 * 解码器属于手机桥接，桥接只能依赖别人、不能被别人依赖，所以由桥接实现 [SpeechTranscripts] 把事件翻译过来。
 */
sealed interface SpokenEvent {
    /** 有人说话、CLI 注入了新一轮，或者用户按 Esc 中断了这一轮：没念完的都作废。 */
    data object NewTurn : SpokenEvent

    /** 助手写下的一段正文。 */
    data class Text(val text: String) : SpokenEvent

    /** 记录里明确标为过程说明的正文（Codex）：全念时念，只念最终回复时不念。 */
    data class Note(val text: String) : SpokenEvent

    /** 助手发起了工具调用：此前的正文只是过程说明。 */
    data object ToolCall : SpokenEvent

    /** 记录里的本轮结束标记。 */
    data object TurnEnd : SpokenEvent
}

/** 跟着一份会话记录往后读。 */
fun interface SpeechTranscriptCursor {
    /** 读出上次以来新增的事件；文件被替换时从新末尾重来，不报错。 */
    fun poll(): List<SpokenEvent>
}

/** 打开会话记录的读取器。实现在 bridge 包（复用它的解码器），经 plugin.xml 注册为应用服务。 */
interface SpeechTranscripts {
    /**
     * [fromStart] 为 false 时从当前末尾读，之前的历史不念；为 true 时从头读，但跳过 fork 等复制进来的、
     * 早于 [createdAt] 的旧历史。
     */
    fun open(
        file: Path,
        agentType: AgentType,
        createdAt: Instant,
        fromStart: Boolean,
    ): SpeechTranscriptCursor
}

/** 会话记录里读到一批事件后，朗读要做的事。 */
sealed interface SpeechCommand {
    /** 新的一轮开始了（有人说话、CLI 注入了新一轮）：上一轮还没念完的全部作废。 */
    data object Clear : SpeechCommand

    data class Speak(val text: String) : SpeechCommand
}

/**
 * 从会话事件决定念什么。纯状态机，三个 CLI 共用（事件已由各自的记录解码器统一）。
 *
 * - 全念（默认）：助手每写下一段正文就念，包括工具调用前的过程说明，跟着 AI 的进度走。
 * - 只念最终回复：正文先攒着，遇到工具调用就作废（那只是过程说明），本轮结束时把最后攒下的念出来。
 *   本轮结束以记录里的结束标记为准；Claude 的收尾不一定带标记，另由 IDE 的「本轮完成」调用 [turnCompleted] 兜底。
 */
class SpeechFeed(
    private val now: () -> Long = System::currentTimeMillis,
    private val finalOnly: () -> Boolean,
) {
    private var pending: String? = null

    /**
     * IDE 的「本轮完成」先到、最后那段正文还没写进记录时，在这个时刻之前到达的正文直接念：
     * 否则它会被攒着，等下一轮开始时被清掉，这一轮的结论就漏念了（手机桥接为同一时序也留了宽限）。
     */
    private var lateReplyUntil = 0L

    fun accept(events: List<SpokenEvent>): List<SpeechCommand> {
        val out = mutableListOf<SpeechCommand>()
        for (event in events) {
            when (event) {
                SpokenEvent.NewTurn -> {
                    pending = null
                    lateReplyUntil = 0L
                    out += SpeechCommand.Clear
                }
                is SpokenEvent.Text ->
                    when {
                        !finalOnly() -> out += SpeechCommand.Speak(event.text)
                        now() < lateReplyUntil -> {
                            lateReplyUntil = 0L
                            out += SpeechCommand.Speak(event.text)
                        }
                        else -> pending = pending?.let { it + "\n\n" + event.text } ?: event.text
                    }
                is SpokenEvent.Note -> if (!finalOnly()) out += SpeechCommand.Speak(event.text)
                SpokenEvent.ToolCall -> pending = null
                SpokenEvent.TurnEnd -> {
                    lateReplyUntil = 0L
                    takePending()?.let { out += it }
                }
            }
        }
        return out
    }

    /** IDE 报告本轮完成：只念最终回复时交出攒着的正文；还没读到时留 [LATE_REPLY_MS] 等它。 */
    fun turnCompleted(): SpeechCommand? {
        val taken = takePending()
        if (taken == null && finalOnly()) lateReplyUntil = now() + LATE_REPLY_MS
        return taken
    }

    fun reset() {
        pending = null
        lateReplyUntil = 0L
    }

    private fun takePending(): SpeechCommand? {
        val text = pending ?: return null
        pending = null
        return if (finalOnly()) SpeechCommand.Speak(text) else null
    }

    companion object {
        const val LATE_REPLY_MS = 5_000L
    }
}
