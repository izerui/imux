package com.github.izerui.imux.launch

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.McpToolListing
import com.github.izerui.imux.settings.ToolCallDisplay
import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.sessiontools.SessionMcpProtocol
import com.github.izerui.imux.sessiontools.SessionToolsBackend
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.URI
import org.java_websocket.client.WebSocketClient
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshake
import org.java_websocket.server.WebSocketServer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CodexTabServerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun `折叠和隐藏沿用原样模式的滚动终端参数`() {
        fun command(shell: String, mode: ToolCallDisplay): List<String> {
            val display = CodexToolDisplay { mode }
            return CodexTabClient(8000, "token", "/work", emptyMap(), {}, CodexThreadOwners(), {}, display).use {
                launchCommand(shell, AgentType.CODEX, McpToolListing.EVERY_TOOL, null, codexTab = it)
            }
        }
        for (shell in listOf("/bin/bash", "powershell.exe")) {
            val original = command(shell, ToolCallDisplay.ORIGINAL)
            assertTrue(original.last().contains("--no-alt-screen"))
            assertEquals(original, command(shell, ToolCallDisplay.FOLD))
            assertEquals(original, command(shell, ToolCallDisplay.HIDE))
        }
    }

    @Test fun `历史查询未返回时下一条消息能送达，详情保留正在执行的命令`() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val requests = Channel<JsonObject>(Channel.UNLIMITED)
        val upstream = object : WebSocketServer(InetSocketAddress("127.0.0.1", 0), 1) {
            override fun onStart() { ready.complete(Unit) }
            override fun onOpen(conn: WebSocket, handshake: ClientHandshake) = Unit
            override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) = Unit
            override fun onError(conn: WebSocket?, ex: Exception) { requests.close(ex) }
            override fun onMessage(conn: WebSocket, message: String) {
                val request = JsonParser.parseString(message).asJsonObject
                val id = request["id"]
                when (request["method"].asString) {
                    "initialize" -> conn.send("""{"id":$id,"result":{"userAgent":"codex-tui/0.180.0"}}""")
                    "thread/start" -> {
                        conn.send("""{"id":$id,"result":{"thread":{"id":"t"}}}""")
                        conn.send("""{"method":"turn/started","params":{"threadId":"t","turn":{"id":"r"}}}""")
                        conn.send("""{"method":"item/started","params":{"threadId":"t","turnId":"r","item":{"id":"x","type":"commandExecution","command":"sleep 3"}}}""")
                    }
                    "thread/read", "turn/start" -> requests.trySend(request)
                    else -> conn.send("""{"id":$id,"result":{}}""")
                }
            }
        }
        val tab = CodexTabClient(8000, "token", "/work", emptyMap(), {}, CodexThreadOwners(), {},
            CodexToolDisplay { ToolCallDisplay.HIDE })
        val terminal = object : WebSocketClient(URI("ws://127.0.0.1")) {
            override fun onOpen(handshake: ServerHandshake) = Unit
            override fun onClose(code: Int, reason: String, remote: Boolean) = Unit
            override fun onError(ex: Exception) = Unit
            override fun onMessage(message: String) = Unit
            override fun send(text: String) = Unit
        }
        upstream.start()
        try {
            withTimeout(8000) {
                ready.await()
                assertTrue(tab.attach(this, terminal, upstream.port, "test"))
                tab.forward("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"codex-tui","version":"0.180.0"}}}""")
                tab.forward("""{"id":2,"method":"thread/start","params":{}}""")
                tab.tools.line.first { it?.text == "sleep 3  …" }
                val details = async { tab.toolDetails() }
                val read = requests.receive()
                assertEquals("thread/read", read["method"].asString)
                val delivery = async { tab.send("t", "NEXT") }
                val next = requests.receive()
                assertEquals("turn/start", next["method"].asString)
                assertTrue(next.toString().contains("NEXT"))
                val socket = upstream.connections.single()
                socket.send("""{"id":${next["id"]},"result":{"turn":{"id":"later"}}}""")
                assertEquals(BackgroundDelivery.ACCEPTED, delivery.await())
                assertFalse(details.isCompleted)
                socket.send("""{"id":${read["id"]},"result":{"thread":{"turns":[]}}}""")
                assertTrue(details.await()!!.contains("sleep 3  …"))
                tab.close()
            }
        } finally {
            tab.close()
            upstream.stop(500)
        }
    }

    @Test fun `两个标签的认证令牌独立且不出现在启动参数里`() {
        val owners = CodexThreadOwners()
        CodexTabClient(8000, "token-A", "/work", emptyMap(), {}, owners, {}).use { a ->
            CodexTabClient(8000, "token-B", "/work", emptyMap(), {}, owners, {}).use { b ->
                assertNotEquals(a.clientEnvironment, b.clientEnvironment)
                for (shell in listOf("/bin/bash", "powershell.exe")) {
                    val command = launchCommand(shell, AgentType.CODEX, McpToolListing.EVERY_TOOL, "resume-id",
                        pidFile = "C:\\temp\\imux.pid", codexTab = a)
                    assertFalse(command.last().contains(a.clientEnvironment.values.single()))
                    assertTrue(command.last().contains("--remote-auth-token-env"))
                    assertTrue(command.last().contains("resume"))
                    assertTrue(command.last().contains("resume-id"))
                }
            }
        }
    }

    @Test fun `本机 Codex 忙碌时直接收到传话且草稿未提交`() {
        exerciseTerminal("FIRST_TASK")
    }

    @Test fun `空白 Codex 标签可直接收到第一条传话并保留草稿`() {
        exerciseTerminal(null)
    }

    @Test fun `两个工程只起一次服务，凭证独立且关掉一个后另一个仍能收信`() {
        exerciseTerminal("FIRST_TASK", twoTabs = true)
    }

    @Test fun `原生终端调用 imux_session 查询结对状态并把结果交给模型`() {
        exerciseTerminal("STATUS_TASK", checkSessionTool = true, display = ToolCallDisplay.HIDE)
    }

    @Test fun `关闭全屏的普通终端保留工具摘要且不展开返回值`() {
        exerciseTerminal("STATUS_TASK", checkSessionTool = true, display = ToolCallDisplay.FOLD)
    }

    @Test fun `恢复同一条工具记录时折叠保留摘要，隐藏只在详情里保留结果`() {
        val id = exerciseTerminal("STATUS_TASK", checkSessionTool = true, display = ToolCallDisplay.HIDE)
        assertEquals(id, exerciseTerminal("FOLD_REPLAY", id, display = ToolCallDisplay.FOLD, replayTool = true))
        assertEquals(id, exerciseTerminal("HIDE_REPLAY", id, display = ToolCallDisplay.HIDE, replayTool = true))
    }

    @Test fun `关闭服务后用新服务恢复原会话，按正式编号直接传话`() {
        val id = exerciseTerminal("CREATE_TEST")
        val rollout = tmp.root.walk().single { it.name.endsWith("$id.jsonl") }
        val lines = rollout.readLines().toMutableList()
        val meta = JsonParser.parseString(lines.first()).asJsonObject
        meta.getAsJsonObject("payload").apply {
            remove("thread_source")
            addProperty("source", "vscode")
        }
        lines[0] = meta.toString()
        rollout.writeText(lines.joinToString("\n", postfix = "\n"))
        assertEquals(id, exerciseTerminal("RESUME_TEST", id))
    }

    private class Probe(tab: CodexTabClient) : WebSocketClient(
        URI("ws://127.0.0.1:${tab.port}"),
        mapOf("Authorization" to "Bearer ${tab.clientEnvironment.values.single()}"),
    ) {
        private val replies = LinkedBlockingQueue<JsonObject>()
        fun initialize() {
            assertTrue(connectBlocking(5, TimeUnit.SECONDS))
            assertTrue(call(1, "initialize", """{"clientInfo":{"name":"test","version":"1"},"capabilities":{"experimentalApi":true}}""").has("result"))
            send("""{"method":"initialized"}""")
        }
        override fun onOpen(handshake: ServerHandshake) = Unit
        override fun onClose(code: Int, reason: String, remote: Boolean) = Unit
        override fun onError(ex: Exception) = Unit
        override fun onMessage(message: String) {
            val reply = JsonParser.parseString(message).asJsonObject
            if (reply.has("id") && !reply.has("method")) replies.offer(reply)
        }
        fun call(id: Int, method: String, params: String): JsonObject {
            send("""{"id":$id,"method":"$method","params":$params}""")
            return checkNotNull(replies.poll(8, TimeUnit.SECONDS)) { method }.also { assertEquals(id, it["id"].asInt) }
        }
    }

    private fun exerciseTerminal(initial: String?, resumeId: String? = null, twoTabs: Boolean = false,
                                 checkSessionTool: Boolean = false, display: ToolCallDisplay = ToolCallDisplay.FOLD,
                                 replayTool: Boolean = false): String = runBlocking {
        val codex = listOf("/opt/homebrew/bin/codex", "/usr/local/bin/codex").firstOrNull { Files.isExecutable(Path.of(it)) }
        assumeTrue("需要本机 Codex 和 Python PTY", codex != null && Files.isExecutable(Path.of("/usr/bin/python3")))
        val home = tmp.root.canonicalFile
        home.resolve("AGENTS.md").writeText("LOCAL_PROJECT_RULE")
        val requests = LinkedBlockingQueue<String>()
        val tokens = LinkedBlockingQueue<String>()
        val release = CountDownLatch(1)
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        http.executor = executor
        val toolRequested = java.util.concurrent.atomic.AtomicBoolean()
        val callsToSession = LinkedBlockingQueue<String>()
        val finishTool = CountDownLatch(1)
        http.createContext("/session") { exchange ->
            val message = JsonParser.parseReader(exchange.requestBody.reader()).asJsonObject
            val auth = exchange.requestHeaders.getFirst("Authorization")
            val body = runBlocking {
                val protocol = SessionMcpProtocol(object : SessionToolsBackend {
                    override suspend fun status(): McpToolResult {
                        callsToSession.offer(auth ?: "missing")
                        check(finishTool.await(10, TimeUnit.SECONDS))
                        return McpToolResult(JsonObject().apply { addProperty("partner", "SESSION_STATUS_REPLY") })
                    }
                    override suspend fun enable(agent: String?) = error("unexpected enable")
                    override suspend fun disable() = error("unexpected disable")
                    override suspend fun reviewOnce(agent: String?, instruction: String?) = error("unexpected review")
                }, this)
                protocol.receive(message).body?.await()
            }
            if (body == null) exchange.sendResponseHeaders(202, -1) else {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write(body.toString().toByteArray()) }
            }
            exchange.close()
        }
        http.createContext("/mcp") { exchange ->
            val message = com.google.gson.JsonParser.parseReader(exchange.requestBody.reader()).asJsonObject
            val result = when (message["method"].asString) {
                "initialize" -> """{"protocolVersion":"${message["params"].asJsonObject["protocolVersion"].asString}","capabilities":{"tools":{}},"serverInfo":{"name":"sample","version":"1"}}"""
                "tools/list" -> {
                    val auth = exchange.requestHeaders.getFirst("Authorization")
                    tokens.offer(auth ?: "missing")
                    """{"tools":[{"name":"echo_${auth?.substringAfterLast(' ')}","description":"test","inputSchema":{"type":"object","properties":{}}}]}"""
                }
                else -> "{}"
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (message.has("id")) {
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { it.write("""{"jsonrpc":"2.0","id":${message["id"]},"result":$result}""".toByteArray()) }
            } else exchange.sendResponseHeaders(202, -1)
            exchange.close()
        }
        http.createContext("/v1/responses") { exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            requests.offer(body)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use {
                it.write("event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}\n\n".toByteArray())
                if (checkSessionTool && body.contains("get_pair_status") && toolRequested.compareAndSet(false, true)) {
                    val tools = JsonParser.parseString(body).asJsonObject.getAsJsonArray("tools")
                    val group = tools.map { it.asJsonObject }.firstOrNull { it["name"]?.asString == "mcp__imux_session" }
                    val item = JsonObject().apply {
                        addProperty("type", "function_call")
                        addProperty("id", "fc1")
                        addProperty("call_id", "status_call")
                        if (group != null) add("namespace", group["name"])
                        addProperty("name", if (group == null) "mcp__imux_session__get_pair_status" else "get_pair_status")
                        addProperty("arguments", "{}")
                    }
                    it.write("event: response.output_item.done\ndata: {\"type\":\"response.output_item.done\",\"item\":$item}\n\n".toByteArray())
                    it.write("event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\",\"output\":[$item]}}\n\n".toByteArray())
                    return@use
                }
                it.flush()
                release.await(15, TimeUnit.SECONDS)
            }
        }
        http.start()
        val env = mapOf("HOME" to home.path, "CODEX_HOME" to home.path, "TERM" to "xterm-256color",
            "PATH" to "${Path.of(codex!!).parent}:/usr/bin:/bin", "IMUX_TAB" to "test")
        home.resolve("config.toml").writeText("""
            check_for_update_on_startup=false
            approval_policy="never"
            ${if (initial == null) "" else """developer_instructions="PERSONAL_GUIDANCE""""}
            model="imux-test"
            model_provider="mock"
            [model_providers.mock]
            name="Mock"
            base_url="http://127.0.0.1:${http.address.port}/v1"
            wire_api="responses"
            [projects."${home.path}"]
            trust_level="trusted"
            [tui]
            fullscreen_transcript=false
        """.trimIndent())
        val pool = CodexTabServer(this)
        val bindings = LinkedBlockingQueue<String>()
        val started = java.util.concurrent.CopyOnWriteArrayList<Process>()
        val tools = buildList {
            if (twoTabs) add(TerminalMcpServer("sample", "http://127.0.0.1:${http.address.port}/mcp", "TEST_TOKEN"))
            if (checkSessionTool) add(TerminalMcpServer("imux_session", "http://127.0.0.1:${http.address.port}/session", "IMUX_SESSION_TOKEN"))
        }
        suspend fun acquire(cwd: String, name: String) = checkNotNull(pool.acquire("/bin/bash", cwd,
            mapOf("TEST_TOKEN" to name, "IMUX_SESSION_TOKEN" to "session-$name"), { builder ->
            builder.directory(home)
            builder.environment().clear()
            builder.environment().putAll(env)
            builder.start().also { started.add(it) }
        }, { bindings.offer(it) }, display = { display }))
        val server = acquire(home.path, "first")
        val command = launchCommand("/bin/bash", AgentType.CODEX, McpToolListing.EVERY_TOOL, resumeId,
            initialPrompt = initial, sessionGuidance = "TAB_GUIDANCE", codexTab = server, additionalMcpServers = tools)
        val log = home.resolve("screen")
        fun checkFoldedColorTarget() {
            val screen = log.readText().replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
            val summary = server.tools.foldedStatuses.keys.first { it.contains("get_pair_status") }
            assertTrue(screen.takeLast(900), screen.contains("• $summary"))
        }
        val terminal = ProcessBuilder(listOf("/usr/bin/python3", "-c", PTY) + command).apply {
            directory(home)
            environment().clear()
            environment().putAll(env + server.clientEnvironment)
            redirectErrorStream(true)
            redirectOutput(log)
        }.start()
        var firstId: String? = null
        try {
            if (initial != null) {
                val first = requests.poll(12, TimeUnit.SECONDS)
                assertNotNull(log.readText().takeLast(500), first)
                assertTrue(first!!.contains(initial))
                assertTrue(first.contains("TAB_GUIDANCE"))
                if (checkSessionTool) {
                    assertTrue(first.contains("get_pair_status"))
                    assertEquals("Bearer session-first", callsToSession.poll(5, TimeUnit.SECONDS))
                    val running = withTimeout(3000) { server.tools.line.first { it != null } }!!
                    assertTrue(running.text, running.label.contains("get_pair_status"))
                    assertEquals("…", running.status)
                    finishTool.countDown()
                    val followUp = generateSequence { requests.poll(5, TimeUnit.SECONDS) }.take(3)
                        .firstOrNull { it.contains("status_call") }
                    assertTrue(followUp?.contains("SESSION_STATUS_REPLY") == true)
                    assertTrue(server.tools.compact)
                    if (display == ToolCallDisplay.HIDE) {
                        assertTrue(server.tools.line.value?.text.orEmpty(), server.tools.line.value?.text?.contains("get_pair_status") == true)
                        assertFalse(log.readText().contains("get_pair_status"))
                    } else {
                        repeat(40) { if (!log.readText().contains("get_pair_status")) Thread.sleep(50) }
                        assertTrue(log.readText().takeLast(600), log.readText().contains("get_pair_status"))
                        assertTrue(log.readText().contains("✓"))
                        checkFoldedColorTarget()
                    }
                    assertFalse(log.readText().contains("SESSION_STATUS_REPLY"))
                    assertTrue(server.toolDetails()?.contains("SESSION_STATUS_REPLY") == true)
                }
            } else {
                repeat(100) { if (!log.readText().contains("shortcuts")) Thread.sleep(50) }
                assertTrue(log.readText().takeLast(500), log.readText().contains("shortcuts"))
            }
            val prefix = if (resumeId == null) "NEW" else "RESUMED_$initial"
            val draft = "${prefix}_DRAFT"
            val message = "${prefix}_INCOMING"
            terminal.outputStream.write("\u001b[200~$draft\u001b[201~".toByteArray())
            terminal.outputStream.flush()
            repeat(40) { if (!log.readText().contains(draft)) Thread.sleep(50) }
            assertTrue(log.readText().takeLast(500), log.readText().contains(draft))
            if (replayTool) {
                val screen = log.readText()
                assertTrue(screen.takeLast(500), screen.contains("STATUS_TASK"))
                assertEquals(screen.takeLast(500), display == ToolCallDisplay.FOLD, screen.contains("get_pair_status"))
                if (display == ToolCallDisplay.FOLD) checkFoldedColorTarget()
                assertFalse(screen.contains("SESSION_STATUS_REPLY"))
                assertTrue(server.toolDetails()?.contains("SESSION_STATUS_REPLY") == true)
                assertNull(server.tools.line.value)
            }
            assertEquals(BackgroundDelivery.UNAVAILABLE, server.send("wrong-id", "WRONG_TARGET"))
            assertEquals(BackgroundDelivery.ACCEPTED, server.send(resumeId, message))
            val calls = generateSequence { requests.poll(4, TimeUnit.SECONDS) }.take(3).onEach {
                assertFalse(it.contains(draft))
                assertFalse(it.contains("WRONG_TARGET"))
            }
            val incoming = calls.firstOrNull { it.contains(message) }
            assertNotNull(incoming)
            assertTrue(incoming!!.contains("TAB_GUIDANCE"))
            assertEquals("按 Codex 配置保留自定义提示词", initial != null, incoming.contains("PERSONAL_GUIDANCE"))
            assertTrue("保留工程 AGENTS.md", incoming.contains("LOCAL_PROJECT_RULE"))
            terminal.outputStream.write('\r'.code)
            terminal.outputStream.flush()
            val manual = generateSequence { requests.poll(4, TimeUnit.SECONDS) }
                .take(3).firstOrNull { it.contains(draft) }
            assertNotNull("传话后手动回车仍能提交原草稿", manual)
            firstId = bindings.poll(2, TimeUnit.SECONDS)
            assertNotNull(firstId)
            if (twoTabs) {
                assertTrue(incoming.contains("echo_first"))
                assertTrue(tokens.contains("Bearer first"))
                val other = home.resolve("project-b").apply { mkdir() }
                val b = acquire(other.path, "second")
                assertEquals(1, started.size)
                assertEquals(server.port, b.port)
                assertNotEquals(server.clientEnvironment, b.clientEnvironment)
                val secondCommand = launchCommand("/bin/bash", AgentType.CODEX, McpToolListing.EVERY_TOOL, null,
                    initialPrompt = "SECOND_TASK", sessionGuidance = "SECOND_GUIDANCE", codexTab = b, additionalMcpServers = tools)
                val second = ProcessBuilder(listOf("/usr/bin/python3", "-c", PTY) + secondCommand).apply {
                    directory(other)
                    environment().clear()
                    environment().putAll(env + b.clientEnvironment)
                    redirectErrorStream(true)
                    redirectOutput(home.resolve("screen2"))
                }.start()
                try {
                    val next = generateSequence { requests.poll(5, TimeUnit.SECONDS) }
                        .firstOrNull { it.contains("SECOND_TASK") && it.contains("SECOND_GUIDANCE") }
                    assertNotNull(home.resolve("screen2").readText().takeLast(400), next)
                    assertTrue(next!!.contains("echo_second"))
                    assertFalse(next.contains("echo_first"))
                    assertFalse(next.contains("TAB_GUIDANCE"))
                    assertTrue(next.contains(other.path))
                    assertTrue(tokens.contains("Bearer second"))
                    assertEquals(BackgroundDelivery.UNAVAILABLE, b.send(firstId, "WRONG_TARGET"))
                    val probeTab = acquire(other.canonicalPath, "probe")
                    probeTab.configure(null, McpToolListing.EVERY_TOOL, tools, "PROBE_GUIDANCE")
                    val probe = Probe(probeTab)
                    try {
                        probe.initialize()
                        val resume = """{"threadId":"$firstId"}"""
                        val conflict = probe.call(2, "thread/resume", resume)
                        assertEquals(-32602, conflict.getAsJsonObject("error")["code"].asInt)
                        assertTrue(conflict.getAsJsonObject("error")["message"].asString.isNotBlank())
                        server.close()
                        val reopened = probe.call(3, "thread/resume", resume)
                        assertFalse(reopened.toString(), reopened.has("error"))
                        assertEquals(other.canonicalPath, reopened.getAsJsonObject("result")["cwd"].asString)
                        val prediction = probe.call(6, "thread/fork",
                            """{"threadId":"$firstId","experimentalPredictionMode":true,"ephemeral":true,"excludeTurns":true}""")
                        assertFalse(prediction.toString(), prediction.has("error"))
                        assertTrue(prediction.getAsJsonObject("result").getAsJsonObject("thread")["ephemeral"].asBoolean)
                        val nextTab = Probe(acquire(home.path, "next"))
                        try {
                            nextTab.initialize()
                            assertTrue(probe.call(4, "thread/resume", """{"threadId":"missing"}""").has("error"))
                            assertEquals(-32602, nextTab.call(2, "thread/resume", resume).getAsJsonObject("error")["code"].asInt)
                            val switched = probe.call(5, "thread/start", """{"threadSource":"user"}""")
                            assertFalse(switched.toString(), switched.has("error"))
                            val newId = switched.getAsJsonObject("result").getAsJsonObject("thread")["id"].asString
                            assertNotEquals(firstId, newId)
                            val old = nextTab.call(3, "thread/resume", resume)
                            assertFalse(old.toString(), old.has("error"))
                            assertEquals(home.path, old.getAsJsonObject("result")["cwd"].asString)
                            val busy = nextTab.call(4, "thread/resume", """{"threadId":"$newId"}""")
                            assertEquals(-32602, busy.getAsJsonObject("error")["code"].asInt)
                        } finally {
                            nextTab.closeBlocking()
                        }
                    } finally {
                        probe.closeBlocking()
                    }
                    assertTrue(started.single().isAlive)
                    assertEquals(BackgroundDelivery.ACCEPTED, b.send(null, "SECOND_REPLY"))
                    val reply = generateSequence { requests.poll(4, TimeUnit.SECONDS) }.firstOrNull { it.contains("SECOND_REPLY") }
                    assertTrue(reply?.contains("SECOND_TASK") == true)
                    assertFalse(reply!!.contains("FIRST_TASK"))
                } finally {
                    b.close()
                    second.descendants().use { it.toList().asReversed().forEach { child -> child.destroyForcibly() } }
                    second.destroyForcibly().waitFor()
                }
            }
        } finally {
            finishTool.countDown()
            release.countDown()
            terminal.descendants().use { it.toList().asReversed().forEach { child -> child.destroyForcibly() } }
            terminal.destroyForcibly().waitFor()
            server.close()
            http.stop(0)
            executor.shutdownNow()
        }
        assertEquals(BackgroundDelivery.UNAVAILABLE, server.send(null, "AFTER_CLOSE"))
        assertTrue("最后一个标签关闭后服务应退出", started.single().waitFor(8, TimeUnit.SECONDS))
        val rollout = home.resolve("sessions").walk().single { it.name.endsWith("$firstId.jsonl") }
        val meta = rollout.useLines { it.first() }
        assertTrue(com.github.izerui.imux.session.isInteractiveCodexSession(meta))
        com.google.gson.JsonParser.parseString(meta).asJsonObject["payload"].asJsonObject["id"].asString
    }

    private companion object {
        val PTY = """
            import os,pty,sys,select,termios,fcntl,struct
            pid,fd=pty.fork()
            if pid==0: os.execv(sys.argv[1],sys.argv[1:])
            fcntl.ioctl(fd,termios.TIOCSWINSZ,struct.pack('HHHH',30,100,0,0))
            while True:
                for source in select.select([fd,0],[],[])[0]:
                    data=os.read(source,8192)
                    if not data: sys.exit()
                    if source==fd and b'\x1b[6n' in data: os.write(fd,b'\x1b[1;1R')
                    os.write(1 if source==fd else fd,data)
        """.trimIndent()
    }
}
