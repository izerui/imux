package com.github.izerui.imux.bridge.transcript

import com.github.izerui.imux.bridge.core.SessionEvent
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.speech.SpeechTranscriptCursor
import com.github.izerui.imux.speech.SpeechTranscripts
import com.github.izerui.imux.speech.SpokenEvent
import java.nio.file.Path
import java.time.Instant

/**
 * 朗读读会话记录用的实现：复用桥接的记录尾随器与三个 CLI 的解码器，把事件翻译成朗读认识的 [SpokenEvent]。
 *
 * 放在 bridge 包里是为了守住依赖方向（桥接依赖别人，别人不依赖桥接）；朗读只认 [SpeechTranscripts] 接口，
 * 由 plugin.xml 把这个实现注册成应用服务。每次 [open] 都是一个独立的尾随器，不碰桥接自己的读取位置。
 */
class SpeechTranscriptsImpl : SpeechTranscripts {
    override fun open(
        file: Path,
        agentType: AgentType,
        createdAt: Instant,
        fromStart: Boolean,
    ): SpeechTranscriptCursor {
        val tail =
            TranscriptTail(
                file,
                TranscriptDecoders.forAgent(agentType),
                skipBefore = if (fromStart) copiedHistoryBefore(createdAt, Instant.now()) else null,
            )
        if (!fromStart) tail.startAtEnd()
        return SpeechTranscriptCursor { tail.poll().events.mapNotNull(::spokenEventOf) }
    }
}

/** 朗读只关心这几种事件；其余（后台任务、工具结果、失败原因……）不念。 */
internal fun spokenEventOf(event: SessionEvent): SpokenEvent? =
    when (event) {
        // 有人说话、CLI 开了新一轮、用户按 Esc 中断（三个 CLI 都记）：没念完的都停掉
        is SessionEvent.UserText, SessionEvent.TurnStarted, SessionEvent.TurnInterrupted -> SpokenEvent.NewTurn
        is SessionEvent.AssistantText -> SpokenEvent.Text(event.text)
        is SessionEvent.AssistantNote -> SpokenEvent.Note(event.text)
        SessionEvent.ToolStarted -> SpokenEvent.ToolCall
        SessionEvent.TurnEnded -> SpokenEvent.TurnEnd
        else -> null
    }
