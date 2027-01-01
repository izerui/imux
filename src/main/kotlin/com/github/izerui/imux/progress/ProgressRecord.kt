package com.github.izerui.imux.progress

import com.github.izerui.imux.turn.TurnEvent
import com.github.izerui.imux.turn.TurnState
import com.github.izerui.imux.turn.TurnTransition

internal data class ProgressSnapshot(
    val reportedAt: Long? = null,
    val progress: TurnProgress? = null,
    val active: Boolean = false,
    val waiting: Boolean = false,
    val endReason: ProgressEndReason? = null,
)

/** 上报直接归到调用它的会话；运行态只负责开始、等待和结束。 */
internal class ProgressRecord(private val clock: () -> Long = System::currentTimeMillis) {
    private var value = ProgressSnapshot()
    private var runtimeSeenActive = false
    private var externalWaiting = false
    private var waitingChangedAt: Long? = null
    private var startedAt: Long? = null
    private var finishRequestedAt: Long? = null
    private var endedAt: Long? = null
    private var startSequence = 0L
    private var waitingSequence = 0L
    private var generation = 0L

    @Synchronized
    fun activeGeneration(): Long? = generation.takeIf { value.active || externalWaiting }

    @Synchronized
    fun acceptStartSequence(sequence: Long?): Boolean {
        if (sequence == null) return true
        if (sequence <= startSequence) return false
        startSequence = sequence
        return true
    }

    @Synchronized
    fun start(at: Long = clock()) {
        if (startedAt?.let { it > at } == true) return
        if (endedAt?.let { it > at } == true) return
        generation++
        if (value.reportedAt?.let { it > at } != true) value = ProgressSnapshot(active = true)
        runtimeSeenActive = false
        startedAt = at
        finishRequestedAt = null
    }

    /** A Stop hook precedes other hooks; wait for an idle sample before concluding the turn. */
    @Synchronized
    fun requestFinish() {
        finishRequestedAt = clock()
    }

    @Synchronized
    fun setWaiting(waiting: Boolean, at: Long = clock(), sequence: Long? = null) {
        // 提问和轮次可乱序到达。只有更新的交互事件才能覆盖上一次交互。
        if (sequence != null) {
            if (sequence <= waitingSequence) return
            waitingSequence = sequence
        } else if (waitingChangedAt?.let { it > at } == true) return
        externalWaiting = waiting
        waitingChangedAt = at
    }

    @Synchronized
    fun snapshot() = if (externalWaiting) value.copy(waiting = true) else value

    @Synchronized
    fun observe(
        active: Boolean,
        waiting: Boolean? = false,
        endReason: ProgressEndReason? = null,
        transitions: List<TurnTransition> = emptyList(),
        sampledAt: Long = clock(),
        sessionRunning: Boolean? = null,
    ) {
        val wasActive = value.active
        var staleEnd = false
        for (transition in transitions) {
            staleEnd = false
            val at = transition.timestampMillis ?: sampledAt
            val newerReport = value.reportedAt?.let { it > at } == true
            val newerStart = startedAt?.let { it > at } == true
            if (newerReport || newerStart) {
                runtimeSeenActive = transition.to == TurnState.WORKING
                staleEnd = !runtimeSeenActive
                continue
            }
            if (transition.to == TurnState.WORKING) {
                val firstUnstampedStart = transition.timestampMillis == null && !runtimeSeenActive && value.active
                if (!firstUnstampedStart) {
                    generation++
                    value = ProgressSnapshot(active = true)
                }
                runtimeSeenActive = true
                finishRequestedAt = null
            } else {
                finish(
                    if (transition.event == TurnEvent.ABORTED) ProgressEndReason.INTERRUPTED
                    else endReason ?: ProgressEndReason.NORMAL,
                    at,
                )
            }
        }
        // The coarse completion summary describes the same old boundary, not the newer report.
        if (staleEnd && !active) return
        // Reading files happens off the EDT. An intervening report or UI event is newer than that sample.
        val latestUpdate = listOfNotNull(value.reportedAt, startedAt, finishRequestedAt).maxOrNull()
        if (latestUpdate != null && latestUpdate > sampledAt) return
        if (active) {
            // 停止钩子之后运行态仍忙（等后台 agent、后台命令、其它停止钩子让 CLI 继续），就照实显示「执行中」。
            // 不另设宽限期强行收起：进度条与标签图标共用同一个运行态（见 sessionProgressNotice），
            // 图标停了它自然收起；自行收起只会让两者不一致，下一拍又被忙碌采样重开、把已上报的进度清空。
            if (!value.active) {
                generation++
                value = ProgressSnapshot(active = true)
            }
            value = value.copy(active = true, waiting = waiting == true, endReason = null)
            runtimeSeenActive = true
            return
        }
        // 前台轮次已结束（停止钩子、结束跃迁都算），但后台命令还在跑：Claude 运行态是 `shell`，
        // 标签图标照转（sessionRunning 为真），进度条也得照常显示，并保留本轮最后一次上报。
        // 以前这里直接按轮次结束收起，用户看到的就是「明明后台还在跑，进度条自己没了」。
        // 只延续本来就开着的进度条：没有进行中的轮次时，后台命令不凭空打开它。
        // codex/pi 的运行集合与轮次集合同源，active 为假时 sessionRunning 不会为真，不受影响。
        if (sessionRunning == true && (wasActive || value.active)) {
            value = value.copy(active = true, waiting = false, endReason = null)
            runtimeSeenActive = false
            finishRequestedAt = null
            return
        }
        // Reuse the tab's running state when a start/report never received a matching end.
        // Waiting is deliberately excluded: a paused tab is not a finished turn.
        val idleFallback = sessionRunning == false && waiting != true && !externalWaiting
        if (runtimeSeenActive || endReason != null || finishRequestedAt != null || idleFallback && value.active) {
            finish(endReason ?: ProgressEndReason.NORMAL, sampledAt)
        }
    }

    private fun finish(reason: ProgressEndReason, at: Long) {
        value = value.copy(active = false, waiting = false, endReason = reason)
        runtimeSeenActive = false
        finishRequestedAt = null
        endedAt = maxOf(endedAt ?: Long.MIN_VALUE, at)
    }


    @Synchronized
    fun report(percent: Int, message: String): Boolean {
        val progress = TurnProgress(percent, message)
        if (!value.active) {
            generation++
            value = ProgressSnapshot(active = true)
        }
        value = value.copy(
            reportedAt = clock(),
            progress = progress,
            active = true,
            endReason = null,
        )
        return true
    }
}
