package com.github.izerui.imux.turn

import com.github.izerui.imux.model.AgentType
import java.nio.file.Path

/** 一个要盯的文件。[rewritten] 为真：这个文件会被整份改写，变了就整份重读；否则只读新追加的完整行。 */
data class TurnFile(val path: Path, val rewritten: Boolean = false)

/** 某个文件这一拍读到的新内容。 */
sealed interface TurnInput {
    val file: TurnFile

    /** 追加读的文件：新写进来的完整行。 */
    data class Appended(override val file: TurnFile, val lines: List<String>) : TurnInput

    /** 整读的文件：改写后的全文。 */
    data class Rewritten(override val file: TurnFile, val text: String) : TurnInput
}

/** 会话文件之外的渠道（例如 Pi 扩展的上报）报来的「这一轮最终失败收口」；[messageId] 是收口的那条消息。 */
data class TurnSettlement(val messageId: String)

/**
 * 一家智能体的轮次来源：盯哪些文件、每个文件怎么读、读到什么算开始和结束。
 *
 * [TurnWatcher] 只做各家共用的事（记住每个文件读到哪、处理写了一半的行、状态跃迁、耗时、汇总），
 * 不认是哪一家；各家不同的都在这里。每个被监控的会话一份实例，可以带这家自己的状态（例如 Pi 记着最后一条消息）。
 * 新增智能体时 [forAgent] 的 `when` 逼着登记一份；改一家只动它自己的那份。
 *
 * 自带运行态文件的智能体（[AgentType.hasRuntimeStatusFile]，即 Claude）不经这里判定，见 [TurnWatcher]；
 * 它的那份仍登记着，供将来不再写运行态文件时直接启用。
 */
interface TurnSource {
    /** 要盯的文件，第一个是会话记录本身。 */
    val files: List<TurnFile>

    /** 打开会话时，从会话记录尾部这几行推断此刻的状态；一个信号都没有时返回 null（调用方把窗口翻倍再试）。只推状态，不出事件。 */
    fun initialState(tail: List<String>): TurnState?

    /** 这一拍各文件读到的新内容（顺序同 [files]，只含有新内容的）翻译成跃迁，接着 [previous] 往下。 */
    fun parse(previous: TurnState, inputs: List<TurnInput>): TurnParseResult

    /** 文件之外报来的收口 [settlement] 能不能结束正在执行的这一轮。默认不收。 */
    fun settles(settlement: TurnSettlement): Boolean = false

    companion object {
        /** [record] 是这个会话的记录文件。 */
        fun forAgent(agent: AgentType, record: Path): TurnSource = when (agent) {
            AgentType.CLAUDE -> RecordTurnSource(record, ClaudeTurnSignals)
            AgentType.CODEX -> RecordTurnSource(record, CodexTurnSignals)
            AgentType.PI -> PiTurnSource(record)
            AgentType.FREEHAND -> FreehandTurnSource(record)
        }
    }
}

/** 只盯会话记录一个文件、逐行认信号的来源（Claude、Codex；Pi 在它之上加收口；freehand 另盯状态文件，见 [FreehandTurnSource]）。 */
internal class RecordTurnSource(record: Path, private val signals: TurnLineSignals) : TurnSource {
    override val files: List<TurnFile> = listOf(TurnFile(record))

    override fun initialState(tail: List<String>): TurnState? =
        TurnSignalParser.parse(signals, TurnState.IDLE, tail).takeIf { it.transitions.isNotEmpty() }?.state

    override fun parse(previous: TurnState, inputs: List<TurnInput>): TurnParseResult =
        TurnSignalParser.parse(signals, previous, inputs.appendedLines())
}

/** 各追加读文件的新行，按文件顺序接起来。 */
internal fun List<TurnInput>.appendedLines(): List<String> = flatMap { (it as? TurnInput.Appended)?.lines.orEmpty() }
