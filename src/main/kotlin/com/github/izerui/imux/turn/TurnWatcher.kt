package com.github.izerui.imux.turn

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.scanTail
import com.intellij.openapi.diagnostic.logger
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * 监控会话文件的轮次状态，产出「刚完成、需要提醒」的会话。
 *
 * **只服务没有「在不在跑」运行态文件的 agent（codex、pi）**：claude 有 CLI 亲自写的运行态文件
 * （`~/.claude/sessions/<pid>.json`），
 * 那是一手状态，由 [RuntimeStatusTracker] 判定完成即可。两边都监控会让同一轮完成被
 * 报两次——实测两个信号相隔约 0.1 秒，而轮询 1 秒一拍，约 10% 的概率跨拍，此时
 * [com.github.izerui.imux.monitor.SessionMonitor] 的 `distinct()` 只能同拍去重，
 * 兜不住，于是弹出两个通知气泡（[TurnNotifier] 覆盖 active 时也不 expire 旧的）。
 *
 * codex 与 pi 没有等价的运行态文件（codex 那个运行态 sqlite 只答「这个 pid 在写哪个
 * 会话」，不答「在不在跑」），只能从会话文件的轮次信号推断
 * （codex 是 `task_started` / `task_complete`，pi 是 assistant 消息的 `stopReason`），
 * 因此这里保留。Claude 的那份轮次来源不再被生产链路调用，但作为纯函数保留：
 * 它是按 8535 条真实记录调出来的，将来 claude 若不再写运行态文件可以直接启用。
 *
 * 各家盯哪些文件、读到什么算开始和结束，由各家登记的 [TurnSource] 决定；这里只做共用的事，不认是哪一家。
 *
 * 增量读取：追加写的文件每个记住已读到的字节偏移，每轮只读新追加的部分（会话文件的单行可达数 MB，全量重读不可接受）；
 * 整份改写的文件（[TurnFile.rewritten]）变了才整份重读。
 *
 * 开始监控时偏移直接设到文件末尾——只关心「开始监控之后」的跃迁，
 * 历史内容不参与**提醒**判定。这也是插件启动后历史会话不会被误标的原因。
 *
 * 但初始**状态**要回溯尾部推断出来，见 [initialStateOf]：一个已经在跑的会话
 * 必须一打开就是执行中，否则标记要等到下一轮才亮。
 */
class TurnWatcher(
    private val clock: () -> Instant = { Instant.now() },
    /** 各家的轮次来源；测试换成自造的来源，验证多文件、整份改写这些各家可能用到的读法。 */
    private val sourceOf: (AgentType, Path) -> TurnSource = TurnSource::forAgent,
) {
    /** 一个被盯的文件读到了哪里。 */
    private class FileCursor(
        val file: TurnFile,
        /** 追加读：已读到的字节偏移。 */
        var offset: Long,
        /** 追加读：上一拍看到文件末尾有一段没换行的半行时的文件大小；没有半行时为 -1。 */
        var pendingTailSize: Long = -1,
        /** 整读：上次读时的大小与修改时间；文件不存在时为 null。 */
        var stamp: String? = null,
    )

    private class Entry(
        val agentType: AgentType,
        val source: TurnSource,
        val cursors: List<FileCursor>,
        /** 后台轮询线程写，EDT 渲染时读，故必须 volatile。 */
        @Volatile var state: TurnState,
        /** 本轮开始执行的时刻；不在执行中时为 null。 */
        @Volatile var workingSince: Instant? = null,
    )

    /** 最近一次完成的耗时，供提醒展示。 */
    private val durations = ConcurrentHashMap<String, Duration>()

    /**
     * 并发容器：[watch] / [unwatch] 由 EDT 调用（用户点击），而 [poll] 与
     * [workingIds] 由后台轮询线程调用。普通 HashMap 会在两者撞上时抛
     * ConcurrentModificationException。
     */
    private val entries = ConcurrentHashMap<String, Entry>()

    /** 文件之外报来的最终失败收口（Pi 扩展的上报）；等文件里的信号先把状态推进到执行中后，由这家的来源判断能不能收。 */
    private val settlements = ConcurrentHashMap<String, TurnSettlement>()
    private val settledFailures = ConcurrentHashMap<String, String>()
    private val progressTransitions = ConcurrentHashMap<String, List<TurnTransition>>()

    /** All boundaries in the last poll, including aborts and a finish followed by another start. */
    fun progressTransitions(sessionId: String): List<TurnTransition> = progressTransitions[sessionId].orEmpty()

    /** 仅返回本次 poll 确认收口的失败消息，调用方必须匹配当前源记录。 */
    fun settledFailureMessageId(sessionId: String): String? = settledFailures[sessionId]

    /**
     * 纳入监控。**自带运行态文件的 agent 一律拒绝**——它们由运行态文件判定，见本类 KDoc。
     */
    fun watch(
        sessionId: String,
        agentType: AgentType,
        file: Path,
        inferInitialState: Boolean = true,
    ) {
        if (agentType.hasRuntimeStatusFile) return
        if (entries.containsKey(sessionId)) return
        val source = sourceOf(agentType, file)
        val initial = if (inferInitialState) initialStateOf(source, file) else TurnState.IDLE
        entries[sessionId] =
            Entry(
                agentType = agentType,
                source = source,
                // 监控从此刻起：追加读的文件偏移设到末尾，整读的文件记下当前的样子，之前的内容都不算新内容
                cursors = source.files.map { f ->
                    if (f.rewritten) FileCursor(f, offset = 0, stamp = stampOf(f.path)) else FileCursor(f, offset = currentSize(f.path))
                },
                // workingSince 保持 null：起点在观察窗口之外，报一个从此刻算起的耗时是错的
                state = initial,
            )
    }

    /**
     * 开始监控时该会话「此刻」处于什么状态——回溯文件尾部推断，而不是一律当作空闲。
     *
     * 偏移设在文件末尾意味着此前那条 `task_started` 再也读不到。若初始状态硬编码为
     * 空闲，点开一个正在跑的会话就不会亮标记；新建会话更是必然不亮，因为绑定发生在
     * CLI 已经开跑之后，第一轮的开始信号早就写进去了。
     *
     * 只推断状态，不产出事件：历史内容仍然不该触发任何提醒。
     *
     * 窗口里一个信号都没有时返回 null，交由 [scanTail] 把窗口翻倍重来；
     * 到了文件头仍找不到，说明这个文件里就没有轮次信号，按空闲处理。
     */
    private fun initialStateOf(
        source: TurnSource,
        file: Path,
    ): TurnState = scanTail(file) { lines -> source.initialState(lines) } ?: TurnState.IDLE

    fun unwatch(sessionId: String) {
        entries.remove(sessionId)
        durations.remove(sessionId)
        settlements.remove(sessionId)
        settledFailures.remove(sessionId)
        progressTransitions.remove(sessionId)
    }

    /**
     * 文件之外的渠道确认这一轮最终失败（Pi：自动重试、压缩重试和后续消息全部结束，见 [PiTurnSource.settlement]）。
     * 下一次 [poll] 时，这一轮还在执行中、且这家的来源认这个收口，才算结束；正常结束仍由会话文件直接判定，不会重复提醒。
     */
    fun reportSettled(
        sessionId: String,
        settlement: TurnSettlement,
    ) {
        settlements[sessionId] = settlement
    }

    /** 该会话最近一轮跑了多久；未观察到完整的一轮时为 null。 */
    fun lastDuration(sessionId: String): Duration? = durations[sessionId]

    /**
     * 指定 agent 中当前处于「执行中」的会话 id。
     *
     * 状态由 [poll] 推进，本方法只读。因此调用顺序有意义：要拿最新的，先 poll 再读。
     */
    fun workingIds(agentType: AgentType): Set<String> =
        entries
            .filterValues { it.agentType == agentType && it.state == TurnState.WORKING }
            .keys
            .toSet()

    /**
     * 所有被监控的会话中当前处于「执行中」的 id，不分 agent。
     *
     * 本类监控的本就只有「没有『在不在跑』运行态文件、只能从会话文件推断」的那些 agent，
     * 全取即可。逐个 agent 点名的写法每加一个 agent 就得改一次调用点，漏了就静默不亮。
     */
    fun workingIds(): Set<String> =
        entries
            .filterValues { it.state == TurnState.WORKING }
            .keys
            .toSet()

    private val aborted = mutableListOf<String>()

    /**
     * 上一次 [poll] 里被用户中断（Codex 的 turn_aborted、Pi 的 stopReason=aborted）而停下的 sessionId。
     * 不提醒，所以不进 [poll] 的返回值；但这一轮确实结束了，副驾驶要据此认定「被打断的那一轮」已经过去。
     * 中断后同一批又开始了新一轮（仍在执行中）的不算。
     */
    fun abortedInLastPoll(): List<String> = aborted.toList()

    /** 返回本轮刚完成、需要提醒的 sessionId。 */
    fun poll(): List<String> {
        settledFailures.clear()
        progressTransitions.clear()
        aborted.clear()
        val completed = mutableListOf<String>()
        for ((sessionId, entry) in entries) {
            val fileEvent = advance(sessionId, entry)
            val settledEvent = applySettled(sessionId, entry)
            if (fileEvent == TurnEvent.COMPLETED || settledEvent == TurnEvent.COMPLETED) {
                completed += sessionId
            } else if (fileEvent == TurnEvent.ABORTED && entry.state == TurnState.IDLE) {
                aborted += sessionId
            }
        }
        return completed
    }

    private fun applySettled(
        sessionId: String,
        entry: Entry,
    ): TurnEvent {
        if (entry.state != TurnState.WORKING) return TurnEvent.NONE
        val settled = settlements[sessionId] ?: return TurnEvent.NONE
        if (!entry.source.settles(settled)) return TurnEvent.NONE
        settlements.remove(sessionId, settled)
        settledFailures[sessionId] = settled.messageId
        progressTransitions[sessionId] = progressTransitions(sessionId) +
            TurnTransition(TurnState.WORKING, TurnState.IDLE, TurnEvent.COMPLETED, clock().toEpochMilli())

        entry.state = TurnState.IDLE
        entry.workingSince?.let { durations[sessionId] = Duration.between(it, clock()) }
            ?: durations.remove(sessionId)
        entry.workingSince = null
        return TurnEvent.COMPLETED
    }

    private fun advance(
        sessionId: String,
        entry: Entry,
    ): TurnEvent =
        runCatching {
            val inputs = mutableListOf<TurnInput>()
            for (cursor in entry.cursors) {
                if (cursor.file.rewritten) {
                    readRewritten(cursor)?.let { inputs += it }
                    continue
                }
                val size = currentSize(cursor.file.path)

                // 文件被截断或重建：重置到末尾、回到空闲，不产出事件
                if (size < cursor.offset) {
                    cursor.offset = size
                    cursor.pendingTailSize = -1
                    entry.state = TurnState.IDLE
                    entry.workingSince = null
                    return@runCatching TurnEvent.NONE
                }
                if (size == cursor.offset) continue

                // 只解析到最后一个换行符：CLI 写一行可能分几次落盘，写到一半的行前后两半都解析不出来，
                // 恰好是完成信号时会一直显示执行中。末尾那段半行留到下一拍；它连着两拍都不再增长，
                // 说明这一行就是没有换行符的最后一行，照常解析。按字节切，不会把多字节字符切成乱码。
                val bytes = readRange(cursor.file.path, cursor.offset, size)
                val lastNewline = bytes.lastIndexOf('\n'.code.toByte())
                val consumed =
                    when {
                        lastNewline == bytes.size - 1 || size == cursor.pendingTailSize -> bytes.size
                        else -> lastNewline + 1
                    }
                cursor.pendingTailSize = if (consumed < bytes.size) size else -1
                if (consumed == 0) continue
                cursor.offset += consumed
                inputs += TurnInput.Appended(cursor.file, String(bytes, 0, consumed, Charsets.UTF_8).lines())
            }
            if (inputs.isEmpty()) return@runCatching TurnEvent.NONE

            val result = entry.source.parse(entry.state, inputs)
            progressTransitions[sessionId] = result.transitions
            val observedAt = clock()
            var startedInThisBatch = false

            for (transition in result.transitions) {
                when {
                    transition.to == TurnState.WORKING -> {
                        entry.workingSince = observedAt
                        startedInThisBatch = true
                    }

                    transition.from == TurnState.WORKING && transition.to == TurnState.IDLE -> {
                        if (transition.event == TurnEvent.COMPLETED) {
                            val startedAt = entry.workingSince
                            if (startedAt != null && !startedInThisBatch) {
                                durations[sessionId] = Duration.between(startedAt, observedAt)
                            } else {
                                // 本批次内开始又完成，真实起点未知，不能沿用上一轮耗时。
                                durations.remove(sessionId)
                            }
                        }
                        entry.workingSince = null
                        startedInThisBatch = false
                    }
                }
            }

            entry.state = result.state
            result.event
        }.getOrElse { error ->
            LOG.warn("轮次监控读取失败：${entry.cursors.joinToString { it.file.path.toString() }}", error)
            TurnEvent.NONE
        }

    /** 整份改写的文件：大小或修改时间变了才重读，返回改写后的全文；没变、不存在或读不了返回 null。 */
    private fun readRewritten(cursor: FileCursor): TurnInput? {
        val stamp = stampOf(cursor.file.path)
        if (stamp == cursor.stamp) return null
        if (stamp == null) {
            cursor.stamp = null
            return null
        }
        // 读成功才记下：读的那一刻正被改写或删掉时，下一拍再读
        val text = runCatching { Files.readString(cursor.file.path) }.getOrNull() ?: return null
        cursor.stamp = stamp
        return TurnInput.Rewritten(cursor.file, text)
    }

    private fun stampOf(file: Path): String? =
        runCatching {
            if (!Files.isRegularFile(file)) null else "${Files.size(file)}:${Files.getLastModifiedTime(file).toMillis()}"
        }.getOrNull()

    private fun currentSize(file: Path): Long = if (Files.isRegularFile(file)) Files.size(file) else 0L

    private fun readRange(
        file: Path,
        from: Long,
        to: Long,
    ): ByteArray =
        Files.newByteChannel(file).use { channel ->
            channel.position(from)
            val buffer = ByteBuffer.allocate((to - from).toInt())
            while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
            buffer.array().copyOf(buffer.position())
        }

    private companion object {
        val LOG = logger<TurnWatcher>()
    }
}
