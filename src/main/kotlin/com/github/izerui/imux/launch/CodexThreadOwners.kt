package com.github.izerui.imux.launch

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** 每个共享服务一份。锁内只改归属，网络请求在锁外执行。 */
internal class CodexThreadOwners {
    private val owners = mutableMapOf<String, Tab>()

    data class Launch(val resumeId: String?)
    data class Session(val id: String, val turn: String? = null)

    inner class Tab {
        private val pending = mutableMapOf<String, Launch>()
        @Volatile var current: Session? = null
            private set
        @Volatile var closed = false
            private set

        fun begin(request: String, resumeId: String?): Boolean = synchronized(owners) {
            if (closed || request in pending) return false
            if (resumeId != null && owners.getOrPut(resumeId.lowercase()) { this } !== this) return false
            pending[request] = Launch(resumeId)
            true
        }

        fun launch(request: String): Launch? = synchronized(owners) { pending[request] }

        // 未成功打开主会话时传 null，只撤销预占。其他并发请求仍可持有同一编号。
        fun finish(request: String, id: String?): Boolean = synchronized(owners) {
            val launch = pending.remove(request) ?: return false
            val accepted = id == null || owners.getOrPut(id.lowercase()) { this } === this
            val previous = current?.id
            if (accepted && id != null && id != previous) current = Session(id)
            releaseUnused(launch.resumeId)
            releaseUnused(previous)
            accepted
        }

        private fun releaseUnused(id: String?) {
            if (id != null && !id.equals(current?.id, true) && pending.values.none { id.equals(it.resumeId, true) }) {
                owners.remove(id.lowercase(), this)
            }
        }

        fun updateTurn(id: String, turn: String, started: Boolean): Boolean = synchronized(owners) {
            val session = current ?: return false
            if (session.id != id) return false
            if (started || session.turn == turn) current = Session(id, if (started) turn else null)
            started
        }

        fun close(): Boolean = synchronized(owners) {
            if (closed) return false
            closed = true
            pending.clear()
            owners.values.removeAll { it === this }
            true
        }
    }
}

/** 每条连接串行发起恢复。先注册再查询，通知只负责唤醒，最终以服务实际加载状态为准。 */
internal class CodexUnload(private val waitMillis: Long = 1500) {
    private class Waiter(val id: String, val signal: CompletableDeferred<Unit> = CompletableDeferred())
    @Volatile private var waiting: Waiter? = null

    fun onClosed(id: String) {
        waiting?.takeIf { it.id.equals(id, ignoreCase = true) }?.signal?.complete(Unit)
    }

    fun stop() {
        waiting?.signal?.complete(Unit)
    }

    suspend fun await(id: String, isLoaded: suspend () -> Boolean?): Boolean {
        val waiter = Waiter(id)
        waiting = waiter
        try {
            return withTimeoutOrNull(2000) {
                when (isLoaded()) {
                    null -> false
                    false -> true
                    true -> {
                        withTimeoutOrNull(waitMillis) { waiter.signal.await() }
                        isLoaded() == false
                    }
                }
            } ?: false
        } finally {
            waiting = null
        }
    }
}
