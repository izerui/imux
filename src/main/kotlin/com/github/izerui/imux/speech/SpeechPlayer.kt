package com.github.izerui.imux.speech

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlin.coroutines.cancellation.CancellationException

/**
 * 播放进度的回调，在后台线程上调用。每次回调带着所属的代次：回调可能晚一拍才被处理（例如转到 EDT），
 * 处理时用 [SpeechPlayer.isCurrent] 判断，已被 [SpeechPlayer.clear] 作废的就丢掉，免得旧的一批把状态写回来。
 */
interface SpeechPlayerListener {
    /** 开始出声（true）或队列放完、被清空（false）。 */
    fun speaking(
        active: Boolean,
        generation: Long,
    )

    /** [text] 这一段没念出来（合成或播放失败）；之后排着的也一并丢掉，等用户重试或下一段新话。 */
    fun failed(
        text: String,
        failure: SpeechFailure,
        generation: Long,
    )
}

/**
 * 一条按顺序念的队列：边念当前这段，边提前合成后面 [prefetch] 段，段与段之间不留等待。
 *
 * [clear] 立刻停声、丢掉排着的和正在合成的；之后再 [enqueue] 的是新的一批。
 * 每一批由「代次」区分：旧代次的协程即使晚一拍醒来，也不会再出声或回调。
 */
class SpeechPlayer(
    private val scope: CoroutineScope,
    private val synthesizer: SpeechSynthesizer,
    private val audio: SpeechAudioOut,
    private val listener: SpeechPlayerListener,
    private val prefetch: Int = 2,
) {
    private val lock = Any()
    private val queue = ArrayDeque<String>()
    private var job: Job? = null

    @Volatile
    private var generation = 0L

    /**
     * 排入一批要念的段。[accept] 在队列锁里求值，返回 false 就整批丢掉：调用方在锁外做的检查
     * （读取是否已被关掉、听写是否开始）与「关掉 / 清空」之间有空档，放进锁里才不会漏过——
     * 关掉的一方先改标记再 [clear]，所以要么这批先进队被清掉，要么进锁时已看到新标记。
     */
    fun enqueue(
        chunks: List<String>,
        accept: () -> Boolean = { true },
    ) {
        if (chunks.isEmpty()) return
        synchronized(lock) {
            if (!accept()) return
            queue.addAll(chunks)
            if (job?.isActive != true) {
                val gen = generation
                job = scope.launch(Dispatchers.IO) { drain(gen) }
            }
        }
    }

    fun clear() {
        val (cancelled, gen) =
            synchronized(lock) {
                generation++
                queue.clear()
                (job.also { job = null }) to generation
            }
        cancelled?.cancel()
        // 不管有没有正在跑的批次都报一次「没在出声」：上一批刚念完、它的「没在出声」还在去 EDT 的路上时清空，
        // 那条回调会因代次过期被丢掉，不在这里补一次，按钮就会一直显示正在念（publish 自己会去重）
        listener.speaking(false, gen)
    }

    /** [gen] 这一批是否还有效（之后没有被清空过）。 */
    fun isCurrent(gen: Long): Boolean = gen == generation

    /** 是否还有没念完的（正在念或排着）。 */
    val busy: Boolean get() = synchronized(lock) { job?.isActive == true }

    private suspend fun drain(gen: Long) {
        var spoke = false
        try {
            coroutineScope {
                // 合成结果包成 Result：async 子任务一旦抛异常会连带取消整个 coroutineScope 并把异常抛出去，
                // 那样一次连不上服务就会变成 IDE 的内部错误；失败要当成普通结果交给 fail() 如实提示
                val ahead = ArrayDeque<Pair<String, Deferred<Result<ByteArray>>>>()
                while (true) {
                    synchronized(lock) {
                        if (gen != generation) return@coroutineScope
                        while (ahead.size < prefetch && queue.isNotEmpty()) {
                            val text = queue.removeFirst()
                            ahead += text to async(Dispatchers.IO) {
                                runCatching {
                                    runInterruptible {
                                        synthesizer.synthesize(
                                            text
                                        )
                                    }
                                }
                            }
                        }
                        if (ahead.isEmpty()) {
                            job = null
                            return@coroutineScope
                        }
                    }
                    val (text, pending) = ahead.removeFirst()
                    val mp3 =
                        pending.await().getOrElse { e ->
                            ensureActive()
                            fail(gen, text, e, ahead)
                            return@coroutineScope
                        }
                    ensureActive()
                    if (!spoke) {
                        spoke = true
                        listener.speaking(true, gen)
                    }
                    try {
                        runInterruptible { audio.play(mp3) { gen != generation } }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fail(gen, text, e, ahead)
                        return@coroutineScope
                    }
                }
            }
        } finally {
            if (spoke && gen == generation) listener.speaking(false, gen)
        }
    }

    private fun fail(
        gen: Long,
        text: String,
        error: Throwable,
        ahead: ArrayDeque<Pair<String, Deferred<Result<ByteArray>>>>,
    ) {
        ahead.forEach { it.second.cancel() }
        val current =
            synchronized(lock) {
                if (gen != generation) return
                queue.clear()
                job = null
                true
            }
        if (current) {
            val failure = error as? SpeechFailure ?: SpeechFailure(error.message ?: error.javaClass.simpleName, error)
            listener.failed(text, failure, gen)
        }
    }
}
