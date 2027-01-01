package com.github.izerui.imux.launch

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.IDEA_MORE_SERVER
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.session.isInteractiveCodexThread
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.java_websocket.WebSocket as TerminalSocket
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap

/** 原生终端 --remote 不传递本地 -c。只在本标签创建、恢复或派生线程时附上它自己的配置。 */
internal class CodexTabClient(
    val port: Int, token: String, private val cwd: String,
    private val environment: Map<String, String>,
    private val bound: (String) -> Unit, owners: CodexThreadOwners,
    private val release: () -> Unit,
    val tools: CodexToolDisplay = CodexToolDisplay(),
) : BackgroundSender {
    val clientEnvironment = mapOf(TOKEN_ENV to token)
    private val tab = owners.Tab()
    private val unload = CodexUnload()
    private val outgoing = Channel<suspend (WebSocket) -> String?>(Channel.UNLIMITED)
    private val queries = ConcurrentHashMap<String, CompletableDeferred<JsonObject?>>()
    private val first = CompletableDeferred<String?>()
    private val responses = ConcurrentHashMap<String, CompletableDeferred<BackgroundDelivery>>()
    private val order = Mutex()
    private var instructions: String? = null
    private val servers = JsonObject()
    @Volatile private var terminal: TerminalSocket? = null
    private val thread get() = tab.current?.id

    fun configure(idea: IdeaMcpEndpoint?, listing: McpToolListing, additional: List<TerminalMcpServer>, guidance: String?) {
        instructions = guidance
        fun direct() = JsonArray().apply { add("deferred") }
        if (idea != null) {
            val shared = JsonObject().apply {
                addProperty("url", idea.url)
                add("http_headers", JsonObject().apply { addProperty(IDEA_MCP_PROJECT_HEADER, idea.projectPath) })
            }
            val tools = listing.directIdeaTools?.let { JsonArray().apply { it.forEach { name -> add(name) } } }
            servers.add("idea", shared.deepCopy().apply {
                if (tools != null) add("enabled_tools", tools)
                add("omit_tools_from", direct())
            })
            if (tools != null) servers.add(IDEA_MORE_SERVER, shared.apply { add("disabled_tools", tools) })
        }
        additional.forEach { server ->
            val token = environment.getValue(server.tokenEnvironment)
            servers.add(server.name, JsonObject().apply {
                addProperty("url", server.url)
                add("http_headers", JsonObject().apply { addProperty("Authorization", "Bearer $token") })
                addProperty("tool_timeout_sec", server.timeoutSeconds)
                add("omit_tools_from", direct())
            })
        }
    }

    @Synchronized
    fun attach(scope: CoroutineScope, socket: TerminalSocket, upstream: Int, credential: String): Boolean {
        if (tab.closed || terminal != null) return false
        terminal = socket
        scope.launch(Dispatchers.IO) {
            try {
                val backend = http.newWebSocketBuilder().header("Authorization", "Bearer $credential")
                    .buildAsync(URI("ws://127.0.0.1:$upstream"), Listener()).await()
                try {
                    for (message in outgoing) {
                        if (tab.closed) break
                        val text = message(backend) ?: continue
                        if (!tab.closed) backend.sendText(text, true).await()
                    }
                    // 先等服务处理停止和退订，再断开连接。写出请求不代表服务已释放线程。
                    tab.current?.let { unsubscribe(backend, it.id, it.turn) }
                } finally {
                    backend.abort()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // 连接中断时不能把未确认的输入再发一遍。
            } finally {
                close()
            }
        }
        return true
    }

    private suspend fun unsubscribe(backend: WebSocket, id: String, interrupt: String? = null) {
        withTimeoutOrNull(2000) {
            if (interrupt != null) query(backend, "turn/interrupt", JsonObject().apply {
                addProperty("threadId", id)
                addProperty("turnId", interrupt)
            })
            query(backend, "thread/unsubscribe", JsonObject().apply { addProperty("threadId", id) })
        }
    }

    fun forward(raw: String) {
        if (tab.closed) return
        val message = JsonParser.parseString(raw).asJsonObject
        val method = message.get("method")?.asString
        tools.request(message)
        // 预测分支继承父线程配置，不能覆盖参数，也不能接管主会话。
        if (method !in OPEN || message.getAsJsonObject("params")?.get("experimentalPredictionMode")
                ?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
            outgoing.trySend { raw }
            return
        }
        val params = message.getAsJsonObject("params")
        val resumeId = if (method == "thread/resume") params["threadId"]?.takeIf { it.isJsonPrimitive }?.asString else null
        val request = message["id"].toString()
        if (!tab.begin(request, resumeId)) {
            rejectOpen(message, ImuxBundle.message("terminal.codex.inUse"))
            return
        }
        val config = params.get("config")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        if (servers.size() > 0) {
            val merged = config.get("mcp_servers")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            servers.entrySet().forEach { (name, server) -> merged.add(name, server) }
            config.add("mcp_servers", merged)
        }
        config.addProperty("thread_unload_delay_secs", 0)
        params.add("config", config)
        params.addProperty("cwd", cwd)
        outgoing.trySend { backend ->
            // 标签已关闭时，服务仍可能在清理旧线程。直接恢复会沿用旧目录和凭证。
            if (resumeId != null && resumeId != thread && !unloaded(backend, resumeId)) {
                tab.finish(request, null)
                rejectOpen(message, ImuxBundle.message("terminal.codex.retry"))
                return@trySend null
            }
            instructions?.let { guidance ->
                val explicit = params.get("developerInstructions")?.takeIf { it.isJsonPrimitive }
                    ?: config.get("developer_instructions")?.takeIf { it.isJsonPrimitive }
                val original = explicit?.asString ?: configuredInstructions(backend)
                // 配置读取失败时保留 Codex 自身的设置，不能用插件引导覆盖未知的用户指令。
                if (original != null) params.addProperty("developerInstructions", joinGuidance(original, guidance))
            }
            message.toString()
        }
    }

    private suspend fun unloaded(backend: WebSocket, id: String): Boolean =
        unload.await(id) {
            if (tab.closed) return@await null
            query(backend, "thread/loaded/list", JsonObject())?.get("data")?.takeIf { it.isJsonArray }
                ?.asJsonArray?.any { it.asString.equals(id, ignoreCase = true) }
        }

    /** 由 Codex 解析当前工作目录的配置层级。只在开线程时读取，不进入普通传话路径。 */
    private suspend fun configuredInstructions(backend: WebSocket): String? {
        val result = query(backend, "config/read", JsonObject().apply {
            addProperty("cwd", cwd)
            addProperty("excludeOrigins", true)
            addProperty("includeLayers", false)
        })
        val effective = result?.get("config")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return effective.get("developer_instructions")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    }

    private suspend fun query(backend: WebSocket, method: String, params: JsonObject): JsonObject? =
        query(method, params) { request ->
            backend.sendText(request, true).await()
            true
        }

    // 发送与等待分开。启动和退订是有先后依赖的事务，界面查询只把写入排进队列。
    private suspend fun query(method: String, params: JsonObject, write: suspend (String) -> Boolean): JsonObject? {
        val id = PREFIX + UUID.randomUUID()
        val reply = CompletableDeferred<JsonObject?>()
        queries[id] = reply
        try {
            val request = JsonObject().apply {
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
            }
            if (!write(request.toString())) return null
            return withTimeoutOrNull(3000) { reply.await() }
        } finally {
            queries.remove(id)
        }
    }

    private fun rejectOpen(message: JsonObject, reason: String) {
        if (tab.closed) return
        terminal?.send(JsonObject().apply {
            add("id", message["id"])
            add("error", JsonObject().apply {
                addProperty("code", -32602)
                addProperty("message", reason)
            })
        }.toString())
    }

    private fun sameDirectory(actual: String?): Boolean {
        if (actual == cwd) return true
        return actual != null && runCatching { Files.isSameFile(Path.of(actual), Path.of(cwd)) }.getOrDefault(false)
    }

    private fun receive(raw: String) {
        val msg = JsonParser.parseString(raw).asJsonObject
        val method = msg.get("method")?.asString
        if (method == null && msg.has("id")) {
            val key = msg.get("id")
            val result = msg.get("result")?.takeIf { it.isJsonObject }?.asJsonObject
            if (key.isJsonPrimitive && queries.remove(key.asString)?.complete(result) != null) return
            if (tab.closed) return
            tab.launch(key.toString())?.let { launch ->
                val info = result?.get("thread")?.takeIf { it.isJsonObject }?.asJsonObject
                val id = info?.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                val previous = thread
                val mismatch = launch.resumeId != null && id != null &&
                    !sameDirectory(result["cwd"]?.takeIf { it.isJsonPrimitive }?.asString)
                val main = id != null && !mismatch && info["ephemeral"]?.takeIf { it.isJsonPrimitive }?.asBoolean != true &&
                    isInteractiveCodexThread(info)
                if (!tab.finish(key.toString(), id.takeIf { main })) {
                    rejectOpen(msg, ImuxBundle.message("terminal.codex.inUse"))
                    return
                }
                val detached = if (mismatch) id else if (main) previous else null
                if (detached != null && detached != thread) {
                    outgoing.trySend { backend ->
                        unsubscribe(backend, detached)
                        null
                    }
                }
                if (mismatch) {
                    rejectOpen(msg, ImuxBundle.message("terminal.codex.retry"))
                    return
                }
                if (main) {
                    first.complete(id)
                    if (info["path"]?.isJsonPrimitive == true) bound(id)
                }
            }
            if (key.isJsonPrimitive && key.asString.startsWith(PREFIX)) {
                responses.remove(key.asString)?.complete(when {
                    msg.has("error") -> BackgroundDelivery.UNAVAILABLE
                    result?.getAsJsonObject("turn")?.has("id") == true -> BackgroundDelivery.ACCEPTED
                    else -> BackgroundDelivery.UNKNOWN
                })
                return
            }
        }
        if (tab.closed) return
        if (method == "thread/closed") {
            msg.getAsJsonObject("params")?.get("threadId")?.asString?.let(unload::onClosed)
        }
        if (method == "turn/started" || method == "turn/completed") {
            val params = msg.getAsJsonObject("params")
            val id = params["threadId"].asString
            val active = params.getAsJsonObject("turn")["id"].asString
            if (tab.updateTurn(id, active, method == "turn/started")) bound(id)
        }
        tools.render(msg, raw, thread)?.let { terminal?.send(it) }
    }

    suspend fun toolDetails(): String? {
        val target = thread ?: return null
        val snapshot = tools.snapshot(target)
        val result = query("thread/read", JsonObject().apply {
            addProperty("threadId", target)
            addProperty("includeTurns", true)
        }) { request ->
            outgoing.trySend { request }.isSuccess
        } ?: return null
        if (tab.closed || target != thread) return null
        return tools.details(result, snapshot)
    }

    override suspend fun send(sessionId: String?, text: String): BackgroundDelivery = order.withLock {
        withTimeoutOrNull(5000) { first.await() } ?: return BackgroundDelivery.UNAVAILABLE
        val target = thread ?: return BackgroundDelivery.UNAVAILABLE
        if (tab.closed || (sessionId != null && target != sessionId)) return BackgroundDelivery.UNAVAILABLE
        val id = PREFIX + UUID.randomUUID()
        val response = CompletableDeferred<BackgroundDelivery>()
        responses[id] = response
        try {
            val request = rpc(id, "turn/start", target).apply {
                getAsJsonObject("params").add("input", JsonArray().apply {
                    add(JsonObject().apply { addProperty("type", "text"); addProperty("text", text) })
                })
            }
            withTimeoutOrNull(5000) {
                // 实际写出由连接协程执行，排到这条消息时要检查原发送任务是否仍有效。
                val sender = coroutineContext.job
                val queued = outgoing.trySend {
                    if (sender.isActive && thread == target) request.toString() else {
                        response.complete(BackgroundDelivery.UNAVAILABLE)
                        null
                    }
                }
                if (queued.isSuccess) response.await() else BackgroundDelivery.UNAVAILABLE
            } ?: BackgroundDelivery.UNKNOWN
        } finally {
            responses.remove(id)
        }
    }

    private fun rpc(id: String, method: String, target: String) = JsonObject().apply {
        addProperty("id", id)
        addProperty("method", method)
        add("params", JsonObject().apply { addProperty("threadId", target) })
    }

    override fun close() {
        // WebSocket 可能持有自己的锁回调 close，标签锁内只收回归属。
        synchronized(this) {
            if (!tab.close()) return
        }
        unload.stop()
        tools.clear()
        first.complete(null)
        queries.values.forEach { it.complete(null) }
        outgoing.close()
        responses.values.forEach { it.complete(BackgroundDelivery.UNKNOWN) }
        try { terminal?.close() } finally { release() }
    }

    private inner class Listener : WebSocket.Listener {
        private val buffer = StringBuilder()
        override fun onText(socket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                receive(buffer.toString())
                buffer.setLength(0)
            }
            socket.request(1)
            return null
        }
        override fun onError(socket: WebSocket, error: Throwable) = close()
        override fun onClose(socket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            close()
            return null
        }
    }

    companion object {
        const val TOKEN_ENV = "IMUX_CODEX_TAB_TOKEN"
        private const val PREFIX = "imux-"
        private val OPEN = setOf("thread/start", "thread/resume", "thread/fork")
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .proxy(object : ProxySelector() {
                override fun select(uri: URI) = listOf(Proxy.NO_PROXY)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
            }).build()
    }
}
