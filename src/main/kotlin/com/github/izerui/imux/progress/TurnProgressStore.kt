package com.github.izerui.imux.progress

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 工程内保存每个会话最后一次直接上报；不读取或解析 CLI 会话文件。
 *
 * 界面通过 [state] 订阅，每个会话一个 [StateFlow]，只承载「此刻的进度」：
 * 订阅方晚到或中间漏看几次都无妨，拿到的一定是最新值，不存在「通知丢了界面就永远停在旧值」。
 * 以前用手写的监听名单加「已在排队」合并标记，标记没被清掉时整个工程的进度条全部停更，
 * 插件却照常回复上报已接受——这正是改成状态流的原因。
 */
/** 最近这么久内上报过（或正在上报）就不再提醒。 */
private const val RECENT_REPORT_MILLIS = 10_000L

@Service(Service.Level.PROJECT)
internal class TurnProgressStore : Disposable {
    private val entries = mutableMapOf<String, ProgressRecord>()
    private val states = mutableMapOf<String, MutableStateFlow<ProgressSnapshot>>()
    private val nudges = mutableMapOf<String, ProgressNudgePolicy>()
    /** AI 开始调用上报工具的时刻（Claude 的 PreToolUse）；同一批并行工具先完成时，据此不再递提醒。 */
    private val reportStarts = mutableMapOf<String, Long>()

    @Synchronized
    fun snapshot(sessionId: String): ProgressSnapshot =
        entries[sessionId]?.snapshot() ?: ProgressSnapshot()

    @Synchronized
    fun activeGeneration(sessionId: String): Long? = entries[sessionId]?.activeGeneration()

    /** 该会话进度的状态流；会话尚无记录时是空进度，之后的任何变化都会写进同一个流。 */
    @Synchronized
    fun state(sessionId: String): StateFlow<ProgressSnapshot> =
        states.getOrPut(sessionId) { MutableStateFlow(snapshot(sessionId)) }.asStateFlow()

    @Synchronized
    fun register(sessionId: String) {
        entries.getOrPut(sessionId) { ProgressRecord() }
    }

    fun observe(
        sessionId: String,
        active: Boolean,
        waiting: Boolean?,
        endReason: ProgressEndReason? = null,
        transitions: List<com.github.izerui.imux.turn.TurnTransition> = emptyList(),
        sampledAt: Long = System.currentTimeMillis(),
        sessionRunning: Boolean? = null,
    ) = update(sessionId) { it.observe(active, waiting, endReason, transitions, sampledAt, sessionRunning) }

    fun start(sessionId: String, at: Long = System.currentTimeMillis(), sequence: Long? = null) =
        update(sessionId) {
            if (it.acceptStartSequence(sequence)) {
                it.start(at)
                // 迟到的开始信号若保留了较新的上报，提醒计时和连续额度也必须保留。
                if (it.snapshot().reportedAt == null) nudge(sessionId).turnStarted(at)
            }
        }

    fun requestFinish(sessionId: String) = update(sessionId) { it.requestFinish() }

    fun setWaiting(sessionId: String, waiting: Boolean, at: Long = System.currentTimeMillis(), sequence: Long? = null) =
        update(sessionId) { it.setWaiting(waiting, at, sequence) }

    fun report(sessionId: String, percent: Int, message: String): Boolean {
        var accepted = false
        update(sessionId) {
            accepted = it.report(percent, message)
            if (accepted) nudge(sessionId).reported(it.snapshot().reportedAt ?: System.currentTimeMillis())
        }
        return accepted
    }

    /**
     * 主会话一次工具调用完成：返回此刻是否该提醒 AI 上报（null 为不提醒）。
     * 是否真的送出提醒由调用方按设置开关决定；这里只负责计数与判断。
     */
    fun toolCompleted(
        sessionId: String,
        tool: String,
        failed: Boolean,
        at: Long = System.currentTimeMillis(),
        allowNudge: Boolean = true,
    ): NudgeReason? {
        var reason: NudgeReason? = null
        update(sessionId) {
            // 等用户确认、设置关闭或最近 10 秒内刚上报过（含正在上报）：只计数，不占连续提醒额度。
            val lastReport = listOfNotNull(it.snapshot().reportedAt, reportStarts[sessionId]).maxOrNull()
            val justReported = lastReport != null && at - lastReport < RECENT_REPORT_MILLIS
            val quiet = !allowNudge || it.snapshot().waiting || justReported
            reason = nudge(sessionId).toolCompleted(tool, failed || quiet, at)
        }
        return reason
    }

    /** AI 开始调用上报工具（结果还没出来）；之后 10 秒内同一会话不再递提醒。 */
    @Synchronized
    fun reportStarting(sessionId: String, at: Long = System.currentTimeMillis()) {
        reportStarts[sessionId] = at
    }

    /** 后台任务或子任务返回了结果（Claude 的 SubagentStop）。 */
    @Synchronized
    fun backgroundReturned(sessionId: String) = nudge(sessionId).backgroundReturned()

    private fun nudge(sessionId: String) = nudges.getOrPut(sessionId) { ProgressNudgePolicy() }

    /** 改记录与写状态流在同一把锁里完成，并发的两次变化不会以相反顺序落到流上。 */
    @Synchronized
    private fun update(sessionId: String, action: (ProgressRecord) -> Unit) {
        val record = entries.getOrPut(sessionId) { ProgressRecord() }
        val wasActive = record.snapshot().active
        action(record)
        // 轮次结束（执行中 → 未运行）时清空提醒计数，下一轮从头算。
        if (wasActive && !record.snapshot().active) nudges[sessionId]?.turnEnded()
        states[sessionId]?.value = record.snapshot()
    }

    /**
     * 会话关闭或换了 key：先把正在订阅的界面置回空进度（进度条收起），再丢掉这个流。
     * 之后若有人再订阅同一个 key，拿到的是新建的流，同样从最新记录开始。
     */
    @Synchronized
    fun forget(sessionId: String) {
        entries.remove(sessionId)
        nudges.remove(sessionId)
        reportStarts.remove(sessionId)
        states.remove(sessionId)?.value = ProgressSnapshot()
    }

    /**
     * 会话换了编号（Claude 首句后 `pending-…` 换成真实编号、`/clear` 后换新编号）：本轮进度、提醒计数跟着搬到
     * 新编号，旧编号的订阅置回空进度。新编号已有记录时以它为准，不被旧的覆盖。
     */
    @Synchronized
    fun migrate(from: String, to: String) {
        if (from == to) return
        entries.remove(from)?.let { entries.putIfAbsent(to, it) }
        nudges.remove(from)?.let { nudges.putIfAbsent(to, it) }
        reportStarts.remove(from)?.let { reportStarts.putIfAbsent(to, it) }
        states.remove(from)?.value = ProgressSnapshot()
        states[to]?.value = snapshot(to)
    }

    @Synchronized
    override fun dispose() {
        entries.clear()
        states.clear()
        nudges.clear()
        reportStarts.clear()
    }

    companion object {
        fun getInstance(project: Project): TurnProgressStore =
            project.getService(TurnProgressStore::class.java)
    }
}
