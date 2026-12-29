package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.MessageDelivery
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes
import com.github.izerui.imux.shell.resolveShell
import com.github.izerui.imux.shell.shellCommandLine
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import com.intellij.terminal.frontend.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.plugins.terminal.settings.TerminalLocalOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val LOG = logger<SessionInbox>()

/**
 * 把一条独立的消息交给会话里的 CLI：结对审查意见、会话之间传话、手机发来的话、先聊再做的结论都走这里。
 *
 * 先走这家 CLI 自己的收件接口（见 [MessageDelivery]），不碰输入框：用户在输入框里写了一半的话原样留着，不会和这条消息拼在一起发出去。
 * 这次会话接不上（CLI 版本旧、注入失效、Codex 会话还没有编号、`codex queue` 报错）就照旧粘贴到输入框再回车（[submitPromptText]），
 * 与以前一样能用，只是仍会带上草稿。斜杠命令、`!` 开头的话要按用户打字的意思执行（收件接口只当普通消息），也照旧粘贴。
 *
 * 返回 true 为已交给 CLI（收件接口收下，或粘贴写进了终端）；false 为终端这一刻收不了（括号粘贴没开），由调用方重试或如实报告。
 * 同一个标签的消息按调用先后排队交出，Codex 起进程的那几秒里后来的不会抢到前面。
 */
internal suspend fun deliverMessage(
    project: Project,
    view: TerminalView,
    text: String,
): Boolean {
    val edt = Dispatchers.EDT + ModalityState.any().asContextElement()
    val file = withContext(edt) {
        if (project.isDisposed) null else TerminalHost.getInstance(project).openTerminalFiles().firstOrNull { it.terminalView === view }
    }
    if (file == null || typedCommand(text)) return withContext(edt) { submitPromptText(view.createSendTextBuilder(), text) }
    return submitSessionMessage(file, text) != null
}

/** 返回实际收件的会话编号。Codex 排队期间标签可能已经换号，成功时仍以交给 queue 的编号为准。 */
internal suspend fun submitSessionMessage(file: AgentTerminalVirtualFile, text: String): String? =
    withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        deliveryLock(file.tabId).withLock {
            when (file.agentType.messageDelivery) {
                MessageDelivery.CLAUDE_MOD, MessageDelivery.PI_EXTENSION, MessageDelivery.FREEHAND_INJECTION ->
                    if (SessionInbox.shared.offer(file.tabId, text)) return@withLock file.tagKey
                MessageDelivery.CODEX_QUEUE -> {
                    val sessionId = file.sessionId
                    if (sessionId != null && CodexQueue.shared.send(sessionId, text)) return@withLock sessionId
                }
            }
            if (submitPromptText(file.terminalView.createSendTextBuilder(), text)) file.tagKey else null
        }
    }

/** 用户打这句话时 CLI 会当命令执行（斜杠命令、`!` 开头的 shell 命令）：收件接口只当普通消息，这种照旧经输入框。 */
internal fun typedCommand(text: String): Boolean = text.trimStart().let { it.startsWith("/") || it.startsWith("!") }

private val deliveryLocks = ConcurrentHashMap<String, Mutex>()

private fun deliveryLock(tabId: String): Mutex = deliveryLocks.computeIfAbsent(tabId) { Mutex() }

/** 标签关了：收件箱和排队锁一起清掉。 */
internal fun releaseMessageDelivery(tabId: String) {
    SessionInbox.shared.closed(tabId)
    deliveryLocks.remove(tabId)
}

/**
 * imux 这边的收件箱：Claude 的 mod、Pi 的扩展、Freehand 的注入脚本各自不停地来取信（经会话工具的地址，正文 `{"imux_inbox": {}}`），
 * 没有信就在这里等一会儿（[POLL_MILLIS]），有信马上带回去，由它们用 CLI 自己的接口提交。
 *
 * 一个标签的收件端「接上了」= 正在等信，或刚取完信不久（[ATTACHED_GRACE_MILLIS] 内，取完交给 CLI 后马上会再来）。
 * 接上了才收信（[offer]），否则返回 false，由调用方照旧粘贴：CLI 版本旧不认 mod、注入失效时，收件端从来不来取，消息不会白放在这里。
 * 不为「取走之后 CLI 才退出」这类空档保证不丢：终端没在运行时调用方本来就按离线处理。
 */
internal class SessionInbox(private val now: () -> Long = System::currentTimeMillis) {
    private class Box {
        val messages = Channel<String>(Channel.UNLIMITED)
        val polling = AtomicInteger()

        @Volatile
        var lastSeen = 0L
    }

    private val boxes = ConcurrentHashMap<String, Box>()

    fun attached(tabId: String): Boolean {
        val box = boxes[tabId] ?: return false
        return box.polling.get() > 0 || now() - box.lastSeen <= ATTACHED_GRACE_MILLIS
    }

    /** 收件端接上了就收下这条（返回 true），没接上返回 false。 */
    fun offer(tabId: String, text: String): Boolean {
        if (!attached(tabId)) return false
        val box = boxes[tabId] ?: return false
        return box.messages.trySend(text).isSuccess
    }

    /** 收件端来取信：有就立刻全部带走，没有就最多等 [waitMillis]，等不到返回空。 */
    suspend fun poll(tabId: String, waitMillis: Long = POLL_MILLIS): List<String> {
        val box = boxes.computeIfAbsent(tabId) { Box() }
        box.polling.incrementAndGet()
        box.lastSeen = now()
        try {
            val first = withTimeoutOrNull(waitMillis) { box.messages.receiveCatching().getOrNull() } ?: return emptyList()
            return buildList {
                add(first)
                while (true) add(box.messages.tryReceive().getOrNull() ?: break)
            }
        } finally {
            box.polling.decrementAndGet()
            box.lastSeen = now()
        }
    }

    fun closed(tabId: String) {
        boxes.remove(tabId)?.messages?.close()
    }

    companion object {
        val shared = SessionInbox()

        /** 收件端一次最多在这里等多久；收件端那边的请求超时要比它长（mod 60 秒）。 */
        const val POLL_MILLIS = 20_000L

        /** 取完信后多久内仍算接上：交给 CLI 后马上会再来，留足登录慢、机器忙时的余量。 */
        const val ATTACHED_GRACE_MILLIS = 10_000L
    }
}

/**
 * Codex：`codex queue --thread <会话> --message <正文>`（Codex 0.179 实测：imux 用的 `--no-daemon` 会话也收得到，原终端照常显示，
 * 输入框里的草稿不动）。经登录 shell 起进程，PATH、CODEX_HOME 与终端里一致。退出码为 0 算送进去了。
 * 认不得 `queue` 的旧版本记下来，之后不再起进程、直接粘贴。
 *
 * 还没说过话的新会话走不了这条路，第一条只能粘贴：编号其实一启动就有（进程占着 `thread-writer-locks/<编号>.lock`），但会话记录文件要到
 * 第一轮才写，此前 `codex queue` 报「no rollout found for thread id」（Codex 0.180 实测），所以不必为它提前去认编号。
 */
internal class CodexQueue(
    private val run: suspend (command: List<String>) -> QueueRun = ::runQueueProcess,
    private val shell: () -> String = ::userShell,
) {
    @Volatile
    private var unsupported = false

    suspend fun send(sessionId: String, text: String): Boolean {
        if (unsupported) return false
        val shellPath = shell()
        val dialect = dialectOf(shellPath)
        val script = "codex queue --thread ${quote(dialect, sessionId)} --message ${quoteEmbeddingDoubleQuotes(dialect, text, "codex")}"
        val result = runCatching { run(shellCommandLine(shellPath, script)) }.getOrElse {
            LOG.warn("codex queue 没能运行，改为粘贴", it)
            return false
        }
        if (result.exitCode == 0) return true
        if (UNKNOWN_SUBCOMMAND.containsMatchIn(result.output)) unsupported = true
        LOG.warn("codex queue 退出码 ${result.exitCode}，改为粘贴：${result.output.take(400)}")
        return false
    }

    companion object {
        val shared = CodexQueue()

        /** clap 对不认得的子命令的报错（旧版 Codex 没有 queue）。 */
        private val UNKNOWN_SUBCOMMAND = Regex("unrecognized subcommand|unexpected argument 'queue'")
    }
}

internal class QueueRun(val exitCode: Int, val output: String)

private const val QUEUE_TIMEOUT_SECONDS = 30L

private suspend fun runQueueProcess(command: List<String>): QueueRun = runInterruptible(Dispatchers.IO) {
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.PIPE).start()
    process.outputStream.close()
    val output = StringBuilder()
    val reader = Thread({
        runCatching { process.inputStream.bufferedReader().forEachLine { if (output.length < 4000) output.appendLine(it) } }
    }, "imux-codex-queue").apply { isDaemon = true; start() }
    if (!process.waitFor(QUEUE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        return@runInterruptible QueueRun(-1, "timed out")
    }
    reader.join(1000)
    QueueRun(process.exitValue(), output.toString())
}

private fun userShell(): String = resolveShell(
    System.getenv("SHELL"),
    isWindows = SystemInfo.isWindows,
    configuredShell = ApplicationManager.getApplication()?.let { TerminalLocalOptions.getInstance().shellPath },
)

internal fun messageInboxLaunch(delivery: MessageDelivery, modDir: (String) -> java.nio.file.Path?): TerminalLaunchContribution =
    when (delivery) {
        MessageDelivery.CLAUDE_MOD -> modDir(INBOX_MOD)?.let { TerminalLaunchContribution(claudePluginDirs = listOf(it)) }
            ?: TerminalLaunchContribution()
        MessageDelivery.FREEHAND_INJECTION -> TerminalLaunchContribution(environment = mapOf(FREEHAND_INBOX_ENV to "1"))
        MessageDelivery.PI_EXTENSION, MessageDelivery.CODEX_QUEUE -> TerminalLaunchContribution()
    }

/** 打包的 Claude Code 收件 mod（`src/main/claude-mods/imux-inbox`）。 */
internal const val INBOX_MOD = "imux-inbox"

/** Freehand 注入脚本读到它才装收件（`imux_inbox.ENABLE_ENV`），读完就从环境里拿掉。 */
internal const val FREEHAND_INBOX_ENV = "IMUX_FREEHAND_INBOX"
