package com.github.izerui.imux.agent

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.process.DESCENDANT_POLL_MILLIS
import com.github.izerui.imux.process.TrackedProcess
import com.github.izerui.imux.process.releaseProcess
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.session.AgentHomes
import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val LOG = logger<OneShotAgentException>()

internal open class OneShotAgentException(message: String) : RuntimeException(message)

internal class OneShotAgentTimeoutException(val timeoutSeconds: Long) :
    OneShotAgentException("Agent CLI timed out after ${timeoutSeconds}s")

/**
 * 运行一次智能体 CLI：prompt 经 stdin 写入，逐行解析 stdout 的 JSON 事件，返回最终回答。
 *
 * - 进度经 [onProgress] 回调（在读取线程上调用，调用方自行切线程）。
 * - 超时抛 [OneShotAgentTimeoutException]；prompt 未完整送达、输出读取失败、回答超限、
 *   CLI 报告失败或退出码非零，都抛 [OneShotAgentException]，带上 stderr 便于排查。
 * - CLI 存活期间定时扫描、并在每个工具事件时记录子进程，CLI 先退出也能清理工具留下的后台进程。
 * - 返回前销毁并等待整个进程树退出；没在截止时间内退出的，引用留在 [processRef] 里，
 *   调用方可交给 [com.github.izerui.imux.process.cleanupProcesses] / [com.github.izerui.imux.process.UnexitedProcesses] 兜底。
 * - Claude 即使不保存会话，工具输出过大时仍会写临时文件，结束后按会话 ID 清掉。
 */
internal fun runOneShotAgent(
    agentType: AgentType,
    invocation: OneShotAgentInvocation,
    cwd: Path,
    prompt: String,
    timeoutSeconds: Long,
    processRef: AtomicReference<TrackedProcess?> = AtomicReference(),
    onStarted: (Process) -> Unit = {},
    claudeHome: () -> Path? = { runCatching { AgentHomes.current().claude }.getOrNull() },
    onProgress: (AgentProgressEvent) -> Unit = {},
    descendantPollMillis: Long = DESCENDANT_POLL_MILLIS,
    onCodexThread: (String) -> Unit = {},
    start: ProcessStarter = ProcessStarter.DEFAULT,
): String {
    var tracked: TrackedProcess? = null
    val parser = AgentJsonEventParser(agentType, onCodexThread = onCodexThread, onProgress = { event ->
        // 工具开始/结束时 CLI 还活着，它启动的后台进程此刻一定能从父进程找到：立即记下，
        // 不必等定时扫描（CLI 若紧接着退出，下一次扫描就来不及了）
        if (event.kind == AgentProgressKind.TOOL_STARTED || event.kind == AgentProgressKind.TOOL_FINISHED) {
            tracked?.captureDescendants()
        }
        onProgress(event)
    })
    val fallbackOutput = StringBuilder()
    val fallbackOverflowed = AtomicBoolean(false)
    try {
        val outcome =
            runCliProcess(
                start = { start.start(invocation, cwd) },
                input = prompt,
                timeoutSeconds = timeoutSeconds,
                outputMarker = AGENT_OUTPUT_MARKER,
                onLine = { line ->
                    if (!parser.accept(line) && !appendCapped(fallbackOutput, line)) fallbackOverflowed.set(true)
                },
                onTimeout = ::OneShotAgentTimeoutException,
                onStarted = {
                    tracked = it
                    processRef.set(it)
                    onStarted(it.process)
                },
                descendantPollMillis = descendantPollMillis,
                threadName = "imux-agent-cli",
                // 先清理再注销：只有确认退出才清空引用，未退出的进程仍可被兜底清理拿到
                finish = { releaseProcess(it, processRef) },
            )
        // prompt 没有完整送达时，CLI 即便正常退出，也只是回答了一部分输入
        if (!outcome.inputDelivered) throw OneShotAgentException("Prompt was not fully sent to the CLI")
        outcome.inputError?.let { throw OneShotAgentException("Prompt was not fully sent to the CLI: ${it.message}") }
        if (!outcome.outputDrained) throw OneShotAgentException("CLI output did not finish draining")
        outcome.readError?.let { throw OneShotAgentException("Failed to read CLI output: ${it.message}") }

        val failure = parser.failureDetail()
        if (failure != null || outcome.exitCode != 0) {
            val detail =
                listOfNotNull(outcome.stderr.ifEmpty { null }, failure?.ifEmpty { null })
                    .joinToString("; ")
                    .ifEmpty { "exit code ${outcome.exitCode}" }
            throw OneShotAgentException(detail)
        }
        val finalText = parser.finalText()
        if (finalText != null) {
            if (parser.outputOverflowed) {
                throw OneShotAgentException("Agent answer exceeded $MAX_AGENT_OUTPUT_CHARS characters and would be truncated")
            }
            return finalText
        }
        if (fallbackOverflowed.get()) {
            throw OneShotAgentException("CLI output exceeded $MAX_AGENT_OUTPUT_CHARS characters and would be truncated")
        }
        return fallbackOutput.toString().trim().ifEmpty { throw OneShotAgentException("No answer from the CLI") }
    } finally {
        if (BackgroundCommandFormat.forAgent(agentType).leavesScratchDirs) {
            parser.claudeSessionId?.let { id -> claudeHome()?.let { removeClaudeScratchDirs(it, id) } }
        }
    }
}

/** 启动 CLI 进程；测试注入假进程。 */
internal fun interface ProcessStarter {
    fun start(invocation: OneShotAgentInvocation, cwd: Path): Process

    companion object {
        val DEFAULT = ProcessStarter { invocation, cwd ->
            ProcessBuilder(invocation.command)
                .directory(cwd.toFile())
                .apply { environment().putAll(invocation.environment) }
                .start()
        }
    }
}

/**
 * 删除 Claude 为这次调用写下的临时目录 `<claudeHome>/projects/<任意项目>/<sessionId>/`。
 *
 * 只删存在于某个项目目录下、且旁边没有同名 `<sessionId>.jsonl` 的目录：有会话文件说明它是正常保存的会话，不能动。
 * sessionId 必须是 UUID，防止异常输入拼出别的路径。返回删除的目录。
 */
internal fun removeClaudeScratchDirs(claudeHome: Path, sessionId: String): List<Path> {
    if (!UUID_PATTERN.matches(sessionId)) return emptyList()
    val projects = claudeHome.resolve("projects")
    if (!Files.isDirectory(projects)) return emptyList()
    val removed = mutableListOf<Path>()
    runCatching {
        Files.list(projects).use { dirs ->
            dirs.filter(Files::isDirectory).forEach { projectDir ->
                val scratch = projectDir.resolve(sessionId)
                if (Files.isDirectory(scratch) && !Files.exists(projectDir.resolve("$sessionId.jsonl"))) {
                    runCatching {
                        scratch.toFile().deleteRecursively().also { if (it) removed.add(scratch) }
                    }.onFailure { LOG.warn("单次智能体调用：清理 Claude 临时目录失败 $scratch", it) }
                }
            }
        }
    }.onFailure { LOG.warn("单次智能体调用：扫描 Claude 项目目录失败", it) }
    return removed
}

/** 追加一行；超出上限返回 false（调用方据此报错，而不是返回截断的内容）。 */
private fun appendCapped(output: StringBuilder, line: String): Boolean {
    val needed = line.length + if (output.isNotEmpty()) 1 else 0
    if (output.length + needed > MAX_AGENT_OUTPUT_CHARS) return false
    if (output.isNotEmpty()) output.append('\n')
    output.append(line)
    return true
}


internal val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
