package com.github.izerui.imux.peer

import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class PeerRun {
    val cancelled = AtomicBoolean(false)
    @Volatile private var delivery: Job? = null
    val delivering: Boolean get() = delivery != null
    val reviewing = AtomicBoolean(false)
    val process = AtomicReference<Process?>()
    @Volatile var bindingGeneration: Long = 0
    @Volatile var passed: Boolean = false
    /** 本轮的审查要求（用户在“审查一次”里填的）；只属于这一轮，结对后续各轮为 null。 */
    @Volatile var instruction: String? = null
    /** 这一轮已经对外报告了结局（结果或中止原因），之后的取消不再重复报告。 */
    @Volatile var concluded: Boolean = false
    private val progressLock = Any()
    private var round = 0
    private var startedAtMillis = System.currentTimeMillis()
    private var completedActions = 0
    private var current = PeerProgressEvent(PeerProgressKind.STARTING)

    fun startProgress(round: Int) = synchronized(progressLock) {
        this.round = round
        startedAtMillis = System.currentTimeMillis()
        completedActions = 0
        current = PeerProgressEvent(PeerProgressKind.STARTING)
    }

    fun recordProgress(event: PeerProgressEvent) = synchronized(progressLock) {
        current = event
        if (event.kind == PeerProgressKind.TOOL_FINISHED) completedActions++
    }

    fun progressSnapshot(): PeerProgressSnapshot = synchronized(progressLock) {
        PeerProgressSnapshot(
            round = round,
            startedAtMillis = startedAtMillis,
            completedActions = completedActions,
            current = current,
        )
    }

    fun attach(started: Process?) {
        process.set(started)
        if (started != null && cancelled.get()) destroyProcessTree(started)
    }

    /** 反馈交接也属于本轮审查，取消时终止等待，不影响同一标签的其他发送。 */
    suspend fun <T> deliver(send: suspend () -> T): T = coroutineScope {
        delivery = coroutineContext.job
        try {
            if (cancelled.get()) throw kotlinx.coroutines.CancellationException()
            send()
        } finally {
            delivery = null
        }
    }

    fun markCancelled() {
        cancelled.set(true)
        delivery?.cancel()
    }

    fun killProcess() {
        process.getAndSet(null)?.let(::destroyProcessTree)
    }

    fun cancel() {
        markCancelled()
        killProcess()
    }
}

internal data class StartResult(val run: PeerRun, val cancelled: PeerRun?)

internal class PeerSessionGuard {
    private val lock = Any()
    private var activeRun: PeerRun? = null

    val isReviewing: Boolean
        get() = synchronized(lock) { activeRun?.reviewing?.get() == true }

    fun progressSnapshot(): PeerProgressSnapshot? = synchronized(lock) {
        activeRun?.takeIf { it.reviewing.get() }?.progressSnapshot()
    }

    fun tryStart(
        bindingGeneration: Long,
        currentGeneration: () -> Long?,
        onStart: () -> Unit = {},
    ): StartResult? = synchronized(lock) {
        if (currentGeneration() != bindingGeneration) return@synchronized null
        val old = activeRun
        old?.markCancelled()
        val newRun = PeerRun().also {
            it.bindingGeneration = bindingGeneration
            activeRun = it
            onStart()
        }
        StartResult(newRun, old)
    }

    fun isActive(run: PeerRun): Boolean = synchronized(lock) { activeRun === run }
    val delivering: Boolean get() = synchronized(lock) { activeRun?.delivering == true }

    fun cancelAndDetach(): PeerRun? = synchronized(lock) {
        val run = activeRun
        run?.markCancelled()
        activeRun = null
        run
    }

    fun onFinished(run: PeerRun): PeerRun? = synchronized(lock) {
        if (activeRun === run) {
            run.markCancelled()
            activeRun = null
            run
        } else {
            null
        }
    }

    fun cancel() = synchronized(lock) {
        activeRun?.cancel()
        activeRun = null
    }
}
