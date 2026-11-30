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
@Service(Service.Level.PROJECT)
internal class TurnProgressStore : Disposable {
    private val entries = mutableMapOf<String, ProgressRecord>()
    private val states = mutableMapOf<String, MutableStateFlow<ProgressSnapshot>>()

    @Synchronized
    fun snapshot(sessionId: String): ProgressSnapshot =
        entries[sessionId]?.snapshot() ?: ProgressSnapshot()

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
        update(sessionId) { if (it.acceptExternalSequence(sequence)) it.start(at) }

    fun requestFinish(sessionId: String) = update(sessionId) { it.requestFinish() }

    fun setWaiting(sessionId: String, waiting: Boolean, at: Long = System.currentTimeMillis(), sequence: Long? = null) =
        update(sessionId) { if (it.acceptExternalSequence(sequence)) it.setWaiting(waiting, at) }

    fun report(sessionId: String, percent: Int, message: String): Boolean {
        var accepted = false
        update(sessionId) { accepted = it.report(percent, message) }
        return accepted
    }

    /** 改记录与写状态流在同一把锁里完成，并发的两次变化不会以相反顺序落到流上。 */
    @Synchronized
    private fun update(sessionId: String, action: (ProgressRecord) -> Unit) {
        val record = entries.getOrPut(sessionId) { ProgressRecord() }
        action(record)
        states[sessionId]?.value = record.snapshot()
    }

    /**
     * 会话关闭或换了 key：先把正在订阅的界面置回空进度（进度条收起），再丢掉这个流。
     * 之后若有人再订阅同一个 key，拿到的是新建的流，同样从最新记录开始。
     */
    @Synchronized
    fun forget(sessionId: String) {
        entries.remove(sessionId)
        states.remove(sessionId)?.value = ProgressSnapshot()
    }

    @Synchronized
    override fun dispose() {
        entries.clear()
        states.clear()
    }

    companion object {
        fun getInstance(project: Project): TurnProgressStore =
            project.getService(TurnProgressStore::class.java)
    }
}
