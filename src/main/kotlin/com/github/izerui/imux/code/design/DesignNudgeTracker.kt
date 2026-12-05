package com.github.izerui.imux.code.design

import com.github.izerui.imux.code.CodeQuery
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 一个终端一份：把钩子送来的工具完成翻译成设计交底提醒。
 *
 * 钩子的回复不能等识别（Claude 只等 1 秒，Pi 只等 300 毫秒），所以识别在 [scope] 里后台跑，
 * 识别出的设计先挂起，到该代理下一次工具完成时才送出。轮次结束后、代理结束后才完成的识别作废，
 * 免得把上一轮的提醒带进下一轮，或给已经结束的子代理记账。
 *
 * [DesignNudgePolicy] 不是线程安全的：钩子线程与后台识别都经 [lock] 串行访问它。
 * Codex 不接这条路：它的钩子要用户先信任工程才生效，imux 不替用户做这个决定，所以 Codex 不提醒。
 */
internal class DesignNudgeTracker(
    private val scope: CoroutineScope,
    private val enabled: () -> Boolean,                       // 已挂代码工具 && designBriefNudgeEnabled
    private val chinese: () -> Boolean,
    private val resolveFile: suspend (String) -> List<DesignHit>,
    private val resolveBrief: suspend (CodeQuery) -> List<String>,
) {
    /**
     * 一次进行中的后台识别；被轮次结束或代理结束移出 [inFlight] 后，结果作废。
     * [file] 是编辑识别的文件：同一代理同一文件已有识别在跑时不再起新的（连改同一文件只识别一次）；领单识别为 null，不合并。
     */
    private class Resolution(val agent: String, val survivesTurn: Boolean, val file: String?) {
        var job: Job? = null
    }

    private val lock = Any()
    private val policy = DesignNudgePolicy()
    private val inFlight = mutableSetOf<Resolution>()

    /** 立即返回：取出该代理挂起的全部提醒合成一条，再在后台识别这一次的改动或领取。 */
    fun toolCompleted(agent: String, tool: String, input: JsonObject?, failed: Boolean): String? {
        // 关着（或会话没挂代码工具）时不识别、不送出；挂起的提醒留到轮次结束自然清掉。
        if (!enabled()) return null
        val event = designHookEvent(tool, input)
        // AI 刚领完交底，这次回复不催它「去领交底」：挂起的留到下一次，届时领单识别多半已作废同设计的挂起项。
        val hits = if (event is DesignHookEvent.BriefFetched) emptyList()
        else synchronized(lock) { policy.takePending(agent, failed) }
        // 出错的编辑没改成文件、出错的领取没领到交底，都不必识别。
        if (!failed) when (event) {
            is DesignHookEvent.Edited ->
                resolve(agent, survivesTurn = false, event.file, { resolveFile(event.file) }) { policy.designsResolved(agent, it) }
            // 领过交底跨轮次有效，只随代理结束作废。
            is DesignHookEvent.BriefFetched ->
                resolve(agent, survivesTurn = true, null, { resolveBrief(event.query) }) { policy.briefFetched(agent, it) }
            null -> Unit
        }
        return hits.takeIf { it.isNotEmpty() }?.let { designNudgeText(chinese(), it) }
    }

    fun agentEnded(agent: String) = synchronized(lock) {
        inFlight.filter { it.agent == agent }.forEach(::discard)
        policy.agentEnded(agent)
    }

    fun turnEnded() = synchronized(lock) {
        inFlight.filter { !it.survivesTurn }.forEach(::discard)
        policy.turnEnded()
    }

    /** 调用方已持有 [lock]。 */
    private fun discard(resolution: Resolution) {
        inFlight.remove(resolution)
        resolution.job?.cancel()
    }

    private fun <T> resolve(agent: String, survivesTurn: Boolean, file: String?, work: suspend () -> List<T>, apply: (List<T>) -> Unit) {
        val resolution = Resolution(agent, survivesTurn, file)
        synchronized(lock) {
            // 同一代理同一文件的识别还在跑：连改同一个文件时设计归属很少变，不再叠一次识别（每次都要搜索，叠多了拖慢 IDE）。
            if (file != null && inFlight.any { it.agent == agent && it.file == file }) return
            inFlight.add(resolution)
        }
        val job = scope.launch {
            val result = try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 识别失败只当作「不提醒」。
                LOG.debug("design recognition failed", e)
                emptyList()
            }
            synchronized(lock) {
                // 已被轮次结束或代理结束移出的，结果作废。
                if (inFlight.remove(resolution) && result.isNotEmpty()) apply(result)
            }
        }
        // 立即执行的调度器可能已跑完；已作废的顺手取消，省下识别。
        synchronized(lock) { if (resolution in inFlight) resolution.job = job else job.cancel() }
    }

    private companion object {
        val LOG = logger<DesignNudgeTracker>()
    }
}
