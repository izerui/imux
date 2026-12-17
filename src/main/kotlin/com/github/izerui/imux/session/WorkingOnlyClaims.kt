package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import java.time.Instant

/**
 * 只在一轮进行中才认得出的会话（[AgentType.claimableOnlyWhileWorking]）的补探。
 *
 * 认领平时只在「新会话第一次出现」时开一次探测窗口。对随时认得出的家（Claude 读运行态、Codex 看持有的记录文件）这就够了；
 * 只在一轮进行中才认得出的家，第一次探测时这一轮可能已经结束（第一轮很短），之后就再没有触发，标签永远认不上。
 * 这里记下这类无主会话，之后它每有新动静（最后活动时间往后走，说明又在干活）就要求再探测一次，直到认上、消失或补探次数用完。
 *
 * 随时认得出的家一条也不记，对它们没有任何影响。补探有上限：用户在 IDE 外面自己开的会话永远认不上，不封顶就会一直去翻进程表。
 * 只在总调度的一个线程里调用，不做并发保护。
 */
class WorkingOnlyClaims(
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    /** 哪家只在干活时认得出；默认读名单，测试换成别的（现有三家都随时认得出，没有一家能走到补探）。 */
    private val onlyWhileWorking: (AgentType) -> Boolean = { it.claimableOnlyWhileWorking },
) {
    private class Waiting(var seenActiveAt: Instant, var retries: Int = 0)

    private val waiting = HashMap<String, Waiting>()

    /**
     * 本轮扫描之后：[fresh] 是这轮新出现的无主会话，[sessionOf] 查会话当前的样子，[claimedNow] 取已经绑到某个标签上的会话
     * （用到才取：没有要记的会话时一次都不调用）。返回要再探测一次的会话（之前没认上、这轮又有了新动静的）。
     */
    fun update(
        fresh: List<String>,
        sessionOf: (String) -> AgentSession?,
        claimedNow: () -> Set<String>,
    ): List<String> {
        val candidates = fresh.filter { id -> sessionOf(id)?.agentType?.let(onlyWhileWorking) == true }
        if (candidates.isEmpty() && waiting.isEmpty()) return emptyList()
        val claimed = claimedNow()
        for (id in candidates) {
            val session = sessionOf(id) ?: continue
            if (id !in claimed) waiting[id] = Waiting(session.lastActiveAt)
        }
        val again = mutableListOf<String>()
        val iterator = waiting.entries.iterator()
        while (iterator.hasNext()) {
            val (id, state) = iterator.next()
            val session = sessionOf(id)
            if (session == null || id in claimed) {
                iterator.remove()
                continue
            }
            if (id in fresh || !session.lastActiveAt.isAfter(state.seenActiveAt)) continue
            state.seenActiveAt = session.lastActiveAt
            state.retries++
            again += id
            if (state.retries >= maxRetries) iterator.remove()
        }
        return again
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 5
    }
}
