package com.github.izerui.imux.launch

import com.github.izerui.imux.mcp.newMcpToken
import com.github.izerui.imux.process.destroyAndAwait
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.settings.ToolCallDisplay
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.shellCommandLine
import com.intellij.openapi.components.Service
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/** 一个 IDE 实例只持有一个 Codex app-server。每个原生终端只知道自己的连接凭证。 */
@Service(Service.Level.APP)
internal class CodexTabServer(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private var instance: Instance? = null

    internal suspend fun acquire(
        shell: String, cwd: String, environment: Map<String, String>,
        start: (ProcessBuilder) -> Process = { it.start() },
        bound: (String) -> Unit,
        display: ToolCallDisplay = ToolCallDisplay.ORIGINAL,
    ): CodexTabClient? {
        // 不拿着共享服务的锁等工程目录下的 shell。只有折叠会改变 TUI 启动参数。
        val clientVersion = if (display == ToolCallDisplay.FOLD) codexVersion(shell, cwd) else null
        return lock.withLock {
            val gateway = gateway(shell, start) ?: return@withLock null
            val tools = CodexToolDisplay.forLaunch(display, clientVersion, gateway.serverVersion)
            createTab(gateway, cwd, environment, bound, tools)
        }
    }

    private suspend fun gateway(shell: String, start: (ProcessBuilder) -> Process): Gateway? {
        val existing = instance?.takeIf { it.job.isActive }
        val active = existing ?: run {
            instance?.job?.join()
            Instance().also { next ->
                instance = next
                next.job = scope.launch(Dispatchers.IO) { next.run(shell, start) }
            }
        }
        return try {
            active.ready.await()
        } catch (cancel: CancellationException) {
            if (existing == null) active.job.cancel()
            throw cancel
        }
    }

    private fun createTab(
        gateway: Gateway, cwd: String, environment: Map<String, String>,
        bound: (String) -> Unit, tools: CodexToolDisplay,
    ): CodexTabClient {
        val active = checkNotNull(instance)
        val token = newMcpToken()
        val tab = CodexTabClient(gateway.port, token, cwd, environment, bound, gateway.owners, release = {
            gateway.tabs.remove(token)
            scope.launch(Dispatchers.IO) {
                lock.withLock {
                    if (instance === active && gateway.tabs.isEmpty()) {
                        active.job.cancelAndJoin()
                        instance = null
                    }
                }
            }
        }, tools = tools)
        gateway.tabs[token] = tab
        return tab
    }

    private class Instance {
        lateinit var job: Job
        val ready = CompletableDeferred<Gateway?>()

        suspend fun run(shell: String, start: (ProcessBuilder) -> Process) {
            try {
                val token = newMcpToken()
                val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))
                val command = "codex app-server --listen ws://127.0.0.1:0 --ws-auth capability-token --ws-token-sha256 $hash"
                // 不继承首个工程的目录、标签、凭证或引导词。每个线程在启动或恢复时单独注入。
                val home = System.getProperty("user.home")
                val process = start(ProcessBuilder(serverCommand(shell, command)).directory(File(home))
                    .redirectErrorStream(true).apply { environment().keys.removeIf { it.startsWith("IMUX_") } })
                coroutineScope {
                    // 服务可能比当前标签早启动，也可能和工程用的 Codex 版本不同。
                    val version = async { codexVersion(shell, home) }
                    val listening = CompletableDeferred<Int?>()
                    launch(Dispatchers.IO) {
                        try {
                            process.inputReader().useLines { lines ->
                                for (line in lines) {
                                    if (listening.isCompleted) continue
                                    val port = LISTENING.matchEntire(line.trim())?.groupValues?.get(1)?.toIntOrNull()
                                    if (port != null && port in 1..65535) listening.complete(port)
                                }
                            }
                        } catch (_: IOException) {
                            // 服务退出时管道关闭。
                        } finally {
                            listening.complete(null)
                        }
                    }
                    try {
                        val port = withTimeoutOrNull(10000) { listening.await() } ?: return@coroutineScope
                        val gateway = Gateway(this, port, token, version.await())
                        try {
                            gateway.start()
                            if (withTimeoutOrNull(3000) { gateway.started.await() } != true) return@coroutineScope
                            ready.complete(gateway)
                            process.onExit().await()
                        } finally {
                            gateway.stop(500)
                        }
                    } finally {
                        destroyAndAwait(process)
                    }
                }
            } catch (_: IOException) {
                // 旧版或命令不可用时保留普通终端。
            } finally {
                ready.complete(null)
            }
        }
    }

    /** 只在 IDE 内转接本机 WebSocket，每个原生 TUI 一条独立的上游连接。 */
    private class Gateway(
        private val scope: CoroutineScope, private val upstream: Int, private val credential: String,
        val serverVersion: String?,
    ) : WebSocketServer(InetSocketAddress("127.0.0.1", 0), 1) {
        val started = CompletableDeferred<Boolean>()
        val tabs = ConcurrentHashMap<String, CodexTabClient>()
        val owners = CodexThreadOwners()
        override fun onStart() { started.complete(true) }
        override fun onOpen(socket: WebSocket, handshake: ClientHandshake) {
            val auth = handshake.getFieldValue("Authorization")
            val tab = if (auth.startsWith("Bearer ")) tabs[auth.removePrefix("Bearer ")] else null
            if (tab == null || !tab.attach(scope, socket, upstream, credential)) {
                socket.close(1008)
                return
            }
            socket.setAttachment(tab)
        }
        override fun onMessage(socket: WebSocket, message: String) {
            socket.getAttachment<CodexTabClient?>()?.forward(message)
        }
        override fun onClose(socket: WebSocket, code: Int, reason: String, remote: Boolean) {
            socket.getAttachment<CodexTabClient?>()?.close()
        }
        override fun onError(socket: WebSocket?, error: Exception) {
            started.complete(false)
            socket?.close()
        }
    }

    private companion object {
        val LISTENING = Regex("""listening on: ws://127\.0\.0\.1:(\d+)""")

        suspend fun codexVersion(shell: String, cwd: String): String? = runInterruptible(Dispatchers.IO) {
            val process = ProcessBuilder(shellCommandLine(shell, "codex --version")).directory(File(cwd))
            var reported: String? = null
            try {
                val result = runCliProcess(
                    start = process::start, input = null, timeoutSeconds = 2, outputMarker = null,
                    onLine = { if (it.startsWith("codex-cli ")) reported = it.removePrefix("codex-cli ").trim() },
                    onTimeout = { IOException("Codex version timeout") },
                )
                reported.takeIf { result.exitCode == 0 && result.outputDrained && result.readError == null }
            } catch (_: IOException) {
                null
            }
        }

        // WebSocket 模式下 Codex 忽略 stdin 关闭。让启动它的 shell 持有 IDE 管道，
        // IDE 崩溃时 read 读到 EOF，仅结束自己启动的服务。正常关闭由 destroyAndAwait 统一处理。
        fun serverCommand(shell: String, command: String): List<String> = shellCommandLine(shell, when (dialectOf(shell)) {
            ShellDialect.POSIX -> "$command </dev/null & imuxPid=\$!; trap 'exit 0' CHLD; " +
                "read -r imuxStop; kill \"\$imuxPid\" 2>/dev/null; wait \"\$imuxPid\""
            ShellDialect.POWERSHELL -> command
        })
    }
}
