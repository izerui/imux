package com.github.izerui.imux.process

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 一次后台 CLI 进程跑完后的情况。哪种情况算失败、按什么先后报，由各调用方自己决定：
 * 副驾驶先看退出码再看提示词是否送达，一次性调用反过来，生成标题对两者都不追究。
 */
internal class CliOutcome(
    val exitCode: Int,
    /** stderr 的前 [MAX_STDERR_CHARS] 个字符，已去掉首尾空白。 */
    val stderr: String,
    /** 提示词在截止前写完；没有提示词时恒为 true。 */
    val inputDelivered: Boolean,
    val inputError: Throwable?,
    /** stdout 在截止前读完（必要时已先结束占着管道的后台进程）。 */
    val outputDrained: Boolean,
    val readError: Throwable?,
)

/**
 * 「在后台跑一次 CLI」的公共部分：生成标题、副驾驶审查、一次性 agent（先聊再做、进度总览）共用。
 *
 * - [input] 经 stdin 写入后关闭；为 null 时立即关闭 stdin。
 * - stdout 逐行交给 [onLine]；[outputMarker] 不为 null 时跳过它之前（含它本身）的行——登录 shell 启动时会往
 *   stdout 打欢迎语，CLI 命令前先打一行标记，从标记之后才算 CLI 的输出。
 * - CLI 活着时持续记下它起的子进程：CLI 先退出后后台进程被系统重新托管，事后再查就找不到了。
 * - CLI 退出后输出读不完，多半是后台进程继承了输出管道还占着：先结束记下的后台进程再接着读。
 * - 超时抛 [onTimeout] 给出的异常；无论成败，返回前都经 [finish] 清理进程树。
 */
internal fun runCliProcess(
    start: () -> Process,
    input: String?,
    timeoutSeconds: Long,
    outputMarker: String?,
    onLine: (String) -> Unit,
    onTimeout: (Long) -> Throwable,
    onStarted: (TrackedProcess) -> Unit = {},
    descendantPollMillis: Long = DESCENDANT_POLL_MILLIS,
    threadName: String = "imux-cli",
    finish: (TrackedProcess) -> Unit = { destroyAndAwait(it) },
): CliOutcome {
    var tracked: TrackedProcess? = null
    try {
        val started = start()
        tracked = TrackedProcess(started)
        tracked.watchDescendants(descendantPollMillis)
        onStarted(tracked)

        val finishedWriting = CountDownLatch(1)
        val inputError = AtomicReference<Throwable?>()
        daemon("$threadName-writer") {
            try {
                if (input == null) started.outputStream.close()
                else started.outputStream.bufferedWriter().use { it.write(input) }
            } catch (e: Throwable) {
                inputError.set(e)
            } finally {
                finishedWriting.countDown()
            }
        }

        val finishedReading = CountDownLatch(1)
        val readError = AtomicReference<Throwable?>()
        daemon("$threadName-reader") {
            try {
                started.inputStream.bufferedReader().use { reader ->
                    var markerFound = outputMarker == null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!markerFound) {
                            markerFound = line.contains(outputMarker!!)
                            continue
                        }
                        onLine(line)
                    }
                }
            } catch (e: Throwable) {
                readError.set(e)
            } finally {
                finishedReading.countDown()
            }
        }

        val stderr = StringBuilder()
        val finishedStderr = CountDownLatch(1)
        daemon("$threadName-stderr") {
            runCatching {
                started.errorStream.bufferedReader().use { reader ->
                    val buffer = CharArray(2_048)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        synchronized(stderr) {
                            val room = MAX_STDERR_CHARS - stderr.length
                            if (room > 0) stderr.appendRange(buffer, 0, minOf(room, count))
                        }
                    }
                }
            }
            finishedStderr.countDown()
        }

        if (!started.waitFor(timeoutSeconds, TimeUnit.SECONDS)) throw onTimeout(timeoutSeconds)
        val inputDelivered = finishedWriting.await(CLI_DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        var outputDrained = finishedReading.await(CLI_DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!outputDrained) {
            destroyAndAwait(tracked)
            outputDrained = finishedReading.await(CLI_DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        finishedStderr.await(CLI_DRAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return CliOutcome(
            exitCode = started.exitValue(),
            stderr = synchronized(stderr) { stderr.toString().trim() },
            inputDelivered = inputDelivered,
            inputError = inputError.get(),
            outputDrained = outputDrained,
            readError = readError.get(),
        )
    } finally {
        tracked?.let(finish)
    }
}

/** CLI 退出后等 stdin 写完、stdout 与 stderr 读完的上限（秒）。 */
internal const val CLI_DRAIN_TIMEOUT_SECONDS = 2L
