package com.github.izerui.imux.turn

import com.github.izerui.imux.session.freehandRow
import com.github.izerui.imux.session.freehandSessionDirOf
import com.github.izerui.imux.session.freehandTimestamp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * freehand 的轮次来源：盯两个文件（实测，freehand 0.1.5）。
 *
 * - `log/journal.jsonl`（追加读）：`user` 一轮开始；`interrupt` 用户打断；`turn_end` 且 `status: error` 出错结束。
 *   交互模式下**正常结束不写**任何记录。
 * - `.state/meta.json`（整份改写，变了就重读）：一轮结束时改写成 `status: idle`（正常、打断）或 `error`；一轮**中途**也会改写成
 *   `running`（工具结果之后），新会话第一轮跑到一半才第一次出现；下一轮开始到第一次中途改写之间仍是上一轮的值。
 *
 * 怎么分清状态文件里的「空闲」是这一轮的结束还是上一轮的旧值：每条 `user` 记录带着当时的轮数 N，这一轮跑完后状态文件的 `turn` 变成
 * 大于 N 的数。所以只有 `turn` 大于最近一条 `user` 的 N 时才算结束；同一拍里上一轮刚结束、新一轮又开始，也不会把新一轮认成已结束。
 */
internal class FreehandTurnSource(journal: Path) : TurnSource {
    private val meta: Path = freehandSessionDirOf(journal).resolve(".state").resolve("meta.json")

    override val files: List<TurnFile> = listOf(TurnFile(journal), TurnFile(meta, rewritten = true))

    /** 最近一条 `user` 记录的轮数；监控线程读写。 */
    @Volatile private var lastUserTurn: Long? = null

    override fun initialState(tail: List<String>): TurnState? {
        val rows = tail.mapNotNull(::freehandRow)
        val lastUser = rows.indexOfLast { it.kind() == USER }
        if (lastUser < 0) return null
        lastUserTurn = rows[lastUser].turn()
        // 那一句之后已经打断或出错收尾：空闲
        if (rows.drop(lastUser + 1).any { it.kind() == INTERRUPT || it.isErrorEnd() }) return TurnState.IDLE
        val state = runCatching { JsonParser.parseString(Files.readString(meta)).asJsonObject }.getOrNull()
        return if (state != null && endsTurn(state)) TurnState.IDLE else TurnState.WORKING
    }

    override fun parse(previous: TurnState, inputs: List<TurnInput>): TurnParseResult {
        var state = previous
        val transitions = mutableListOf<TurnTransition>()
        fun move(to: TurnState, event: TurnEvent, at: Long?) {
            if (state == to) return
            transitions += TurnTransition(state, to, if (state == TurnState.WORKING && to == TurnState.IDLE) event else TurnEvent.NONE, at)
            state = to
        }
        // 先记录、后状态文件：同一拍里新一轮的 user 先登记轮数，状态文件里上一轮的「空闲」才不会被当成这一轮的结束
        for (input in inputs.sortedBy { if (it is TurnInput.Appended) 0 else 1 }) when (input) {
            is TurnInput.Appended -> for (row in input.lines.mapNotNull(::freehandRow)) {
                val at = freehandTimestamp(row)?.toEpochMilli()
                when {
                    row.kind() == USER -> {
                        lastUserTurn = row.turn()
                        move(TurnState.WORKING, TurnEvent.NONE, at)
                    }
                    row.kind() == INTERRUPT -> move(TurnState.IDLE, TurnEvent.ABORTED, at)
                    row.isErrorEnd() -> move(TurnState.IDLE, TurnEvent.COMPLETED, at)
                }
            }
            is TurnInput.Rewritten -> {
                val row = runCatching { JsonParser.parseString(input.text).asJsonObject }.getOrNull() ?: continue
                if (endsTurn(row)) move(TurnState.IDLE, TurnEvent.COMPLETED, null)
            }
        }
        return TurnParseResult(state, transitions)
    }

    /** 状态文件说「最近那一轮已经结束」：`status` 是空闲或出错，且轮数已越过最近一条 user 的轮数。 */
    private fun endsTurn(state: JsonObject): Boolean {
        val status = state.text("status")
        if (status != IDLE_STATUS && status != ERROR_STATUS) return false
        val turn = state.turn() ?: return false
        val userTurn = lastUserTurn ?: return true
        return turn > userTurn
    }

    private fun JsonObject.kind(): String? = text("kind")

    private fun JsonObject.isErrorEnd(): Boolean = kind() == TURN_END && text("status") == ERROR_STATUS

    private fun JsonObject.turn(): Long? = get("turn")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong

    private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private companion object {
        const val USER = "user"
        const val INTERRUPT = "interrupt"
        const val TURN_END = "turn_end"
        const val IDLE_STATUS = "idle"
        const val ERROR_STATUS = "error"
    }
}
