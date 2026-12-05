package com.github.izerui.imux.code.design

/** 主会话用空字符串，子代理用各自的 agent id。 */
internal const val MAIN_AGENT = ""

/**
 * 决定何时提醒 AI 领取设计交底的纯逻辑，一个会话一份，不碰 IO，由调用方加锁。
 * 每个代理独立记账；轮次结束只清挂起，代理结束才清掉它的已领、已提醒记录。
 */
internal class DesignNudgePolicy {
    private class AgentState {
        val fetched = mutableSetOf<String>()
        val nudged = mutableSetOf<String>()
        val pending = LinkedHashMap<String, DesignHit>()
    }

    private val agents = mutableMapOf<String, AgentState>()

    fun designsResolved(agent: String, hits: List<DesignHit>) {
        val state = agents.getOrPut(agent) { AgentState() }
        for (hit in hits) {
            if (hit.key !in state.fetched && hit.key !in state.nudged) {
                state.pending[hit.key] = hit
            }
        }
    }

    fun briefFetched(agent: String, keys: Collection<String>) {
        val state = agents.getOrPut(agent) { AgentState() }
        for (key in keys) {
            state.fetched.add(key)
            state.pending.remove(key)
        }
    }

    /** 该代理所有挂起的设计按识别顺序一次交出（合成一条提醒），并都记为已提醒；出错那次一条都不交。 */
    fun takePending(agent: String, failed: Boolean): List<DesignHit> {
        if (failed) return emptyList()
        val state = agents[agent] ?: return emptyList()
        val hits = state.pending.values.toList()
        state.pending.clear()
        hits.forEach { state.nudged.add(it.key) }
        return hits
    }

    fun agentEnded(agent: String) {
        agents.remove(agent)
    }

    fun turnEnded() {
        agents.values.forEach { it.pending.clear() }
    }
}
