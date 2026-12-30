package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.session.SessionUpdate
import com.github.izerui.imux.sessionlink.SessionQuery
import com.github.izerui.imux.speech.SpeechToolAction
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionMcpProtocolTest {
    private class Backend : SessionToolsBackend {
        val calls = mutableListOf<String>()
        override suspend fun progress(args: JsonObject) = result("progress")
        var lifecycleError = false
        var receivedEnv: Map<String, String>? = null
        override suspend fun lifecycle(event: String, sessionId: String, modelEnv: Map<String, String>?) {
            receivedEnv = modelEnv
            calls += "$event:$sessionId"
            if (lifecycleError) error("boom")
        }
        override suspend fun status() = result("status")
        override suspend fun enable(agent: String?) = result("enable:$agent")
        override suspend fun reviewOnce(agent: String?, instruction: String?) = result("review:$agent:$instruction")
        override suspend fun speech(action: SpeechToolAction) = result("speech:$action")
        val voiceSettings = com.github.izerui.imux.voice.VoiceSettings()
        override suspend fun continuousDictation(enabled: Boolean?) =
            com.github.izerui.imux.voice.continuousDictationSettings(voiceSettings, enabled)
        var nudge: String? = null
        var nudgeError = false
        override suspend fun toolCompleted(tool: String, failed: Boolean): String? {
            calls += "tool:$tool:$failed"
            if (nudgeError) error("boom")
            return nudge
        }
        override suspend fun backgroundReturned() { calls += "background" }
        override suspend fun keepaliveMod(event: JsonObject): JsonObject {
            calls += "keepalive:$event"
            return JsonObject().apply { addProperty("wakeAt", 1797400000000L); addProperty("warm", false) }
        }
        override suspend fun reportStarting() { calls += "reportStarting" }
        override suspend fun listSessions(query: SessionQuery) = result(if (query == SessionQuery()) "list" else "list:${query.tags}:${query.agent}:${query.state}:${query.includeFiles}")
        override suspend fun updateSession(id: String?, change: SessionUpdate) = result("update:$id:${change.title}:${change.tags}")
        override suspend fun closeSession(sessionId: String, handoffTo: String?) = result("close:$sessionId:$handoffTo")
        override suspend fun inbox(request: JsonObject) = JsonObject().apply { add("received", request) }
        override suspend fun readSession(sessionId: String, limit: Int?) = result("read:$sessionId:$limit")
        override suspend fun sendToSession(sessionId: String, text: String, change: SessionUpdate) =
            result("send:$sessionId:$text:${change.title}:${change.tags}")
        override suspend fun openSession(agent: String, text: String?, change: SessionUpdate) =
            result("open:$agent:$text:${change.tags.orEmpty()}" + change.title?.let { ":$it" }.orEmpty())
        override suspend fun disable() = McpToolResult(JsonObject().apply { addProperty("reason", "session_closed") }, failed = true).also { calls += "disable" }
        private fun result(call: String) = McpToolResult(JsonObject().apply { addProperty("call", call) }).also { calls += call }
    }
    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
    private fun call(name: String, args: String = "{}") =
        json("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$args}}""")

    @Test fun `主会话开始和结束的被动钩子不返回审批决定`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        for (event in listOf("UserPromptSubmit", "Stop", "StopFailure")) {
            val reply = protocol.receive(json("""{"hook_event_name":"$event","session_id":"main"}"""))
            assertEquals(0, reply.body!!.await().asJsonObject.size())
            assertEquals("$event:main", backend.calls.last())
        }
        assertEquals(3, backend.calls.size)
        for (event in listOf("UserPromptSubmit", "Stop", "StopFailure")) {
            val reply = protocol.receive(hook("""{"hook_event_name":"$event","session_id":"main","agent_id":"child"}""")).body!!.await()
            assertEquals(JsonObject(), reply)
            assertEquals("子代理 $event 不能改变主会话进度", 3, backend.calls.size)
            protocol.receive(hook("""{"hook_event_name":"$event"}""")).body!!.await()
            assertEquals("没有会话号的 $event 不改变进度", 3, backend.calls.size)
        }
    }

    @Test fun `进度钩子配置沿用会话凭证并保持短超时`() {
        val hooks = json(progressHookSettings("http://127.0.0.1:123/imux/session-mcp")).getAsJsonObject("hooks")
        assertEquals(setOf("UserPromptSubmit", "Stop", "StopFailure", "PreToolUse", "PostToolUse", "PostToolUseFailure", "SubagentStop"), hooks.keySet())
        for (event in hooks.keySet()) {
            val hook = hooks.getAsJsonArray(event)[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
            assertEquals("http", hook["type"].asString)
            assertEquals("http://127.0.0.1:123/imux/session-mcp?progress-hook", hook["url"].asString)
            assertEquals("Bearer \$IMUX_SESSION_TOKEN", hook.getAsJsonObject("headers")["Authorization"].asString)
            assertEquals(1, hook["timeout"].asInt)
        }
    }

    @Test fun `Claude 回调仅传模型设置，子代理不能更改主会话环境`() = runBlocking {
        val settings = json(progressHookSettings("http://127.0.0.1:123/imux/session-mcp"))
        assertFalse(settings.has("statusLine"))
        val hooks = settings.getAsJsonObject("hooks")
        fun config(event: String) = hooks.getAsJsonArray(event)[0].asJsonObject.getAsJsonArray("hooks")[0].asJsonObject
        val submit = config("UserPromptSubmit")
        val allowed = submit.getAsJsonArray("allowedEnvVars").map { it.asString }
        assertTrue("ANTHROPIC_MODEL" in allowed)
        assertFalse("ANTHROPIC_API_KEY" in allowed)
        assertEquals("\$ANTHROPIC_MODEL", submit.getAsJsonObject("headers")["X-Imux-ANTHROPIC-MODEL"].asString)
        assertFalse(config("PostToolUse").getAsJsonObject("headers").has("X-Imux-ANTHROPIC-MODEL"))

        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        val headers = mapOf("X-Imux-ANTHROPIC-MODEL" to "claude-opus-4-5", "X-Imux-ANTHROPIC-API-KEY" to "ignore")
        val metadata = hook("""{"hook_event_name":"UserPromptSubmit","session_id":"main"}""")
        metadata.add("model_environment", modelEnvironment(headers::get))
        protocol.receive(metadata).body!!.await()
        assertEquals(mapOf("ANTHROPIC_MODEL" to "claude-opus-4-5"), backend.receivedEnv)
        metadata.addProperty("agent_id", "child")
        metadata.remove("model_environment")
        protocol.receive(metadata).body!!.await()
        assertEquals(listOf("UserPromptSubmit:main"), backend.calls)
    }

    @Test fun `长正文钩子只保留生命周期元信息且仍隔离子代理`() = runBlocking {
        val input = JsonObject().apply {
            addProperty("last_assistant_message", "正文".repeat(100_000))
            addProperty("hook_event_name", "Stop")
            addProperty("session_id", "main")
            addProperty("agent_id", "child")
        }
        val metadata = readProgressHook(input.toString().reader())
        assertEquals(setOf("hook_event_name", "session_id", "agent_id"), metadata.keySet())
        val backend = Backend()
        SessionMcpProtocol(backend, this).receive(metadata).body!!.await()
        assertTrue(backend.calls.isEmpty())
        input.remove("agent_id")
        SessionMcpProtocol(backend, this).receive(readProgressHook(input.toString().reader())).body!!.await()
        assertEquals(listOf("Stop:main"), backend.calls)
    }

    @Test fun `插件的报告交给保温服务并原样返回回复`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this).receive(json("""{"imux_keepalive":{"event":"hello"}}"""))
        assertEquals(200, reply.status)
        assertEquals(json("""{"wakeAt":1797400000000,"warm":false}"""), reply.body!!.await())
        assertEquals(listOf("""keepalive:{"event":"hello"}"""), backend.calls)
    }

    @Test fun `插件的报到请求不当作工具调用也不当作钩子`() = runBlocking {
        val backend = Backend()
        SessionMcpProtocol(backend, this)
            .receive(json("""{"imux_keepalive":{"event":"turn","at":1,"promptTokens":2,"sessionId":"s"},"hook_event_name":"Stop","session_id":"main"}"""))
            .body!!.await()
        assertTrue("没有转去钩子：${backend.calls}", backend.calls.none { it.startsWith("Stop") || it.startsWith("tool:") })
        assertEquals(1, backend.calls.count { it.startsWith("keepalive:") })
    }

    @Test fun `imux_keepalive 不是对象时回不用再问、也不续`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this).receive(json("""{"imux_keepalive":"hello"}""")).body!!.await()
        assertTrue(reply.get("wakeAt").isJsonNull)
        assertFalse(reply.get("warm").asBoolean)
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun `工具列表是会话工具包含单个进度入口且不暴露内部身份`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
        val tools = reply.getAsJsonObject("result").getAsJsonArray("tools").map { it.asJsonObject }
        assertEquals(
            listOf(
                "get_pair_status", "enable_pair_programming", "review_once", "report_progress", "disable_pair_programming",
                "get_read_aloud_status", "enable_read_aloud", "disable_read_aloud",
                "continuous_dictation", "list_project_sessions", "read_session_messages", "send_to_session", "open_session", "set_session_tags",
                "set_session_title", "close_session",
            ),
            tools.map { it["name"].asString },
        )
        val properties = tools.map { it.getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet() }
        assertEquals(
            listOf(emptySet(), setOf("agent"), setOf("agent", "instruction"), setOf("percent", "message"), emptySet(), emptySet(), emptySet(), emptySet(), setOf("enabled"),
                setOf("agent", "state", "tags", "include_files"), setOf("session_id", "limit"), setOf("session_id", "text", "title", "tags"), setOf("agent", "text", "tags", "title"),
                setOf("session_id", "tags"), setOf("session_id", "title"), setOf("session_id", "handoff_to")),
            properties,
        )
        assertTrue(tools[2]["description"].asString.contains("starts when your current turn ends"))
        val progressDescription = tools[3]["description"].asString
        assertTrue(progressDescription.contains("directly", true))
        assertFalse(progressDescription.contains("stale", true))
        assertFalse(progressDescription.contains("observed foreground turn", true))
        assertTrue(tools[4]["description"].asString.contains("explicitly asks"))
    }

    @Test fun `会话之间的三个工具各自分派到后端：看其他会话、读对话、发给对方`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("list_project_sessions")).body!!.await()
        protocol.receive(call("read_session_messages", """{"session_id":"s1"}""")).body!!.await()
        protocol.receive(call("read_session_messages", """{"session_id":"s1","limit":20}""")).body!!.await()
        protocol.receive(call("send_to_session", """{"session_id":"s2","text":"别动 Login.kt"}""")).body!!.await()
        assertEquals(listOf("list", "read:s1:null", "read:s1:20", "send:s2:别动 Login.kt:null:null"), backend.calls)
    }

    @Test fun `开新会话分派到后端：带第一件事、只开标签；不认识的智能体、缺智能体、正文不是文字、多余字段不进后端`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("open_session", """{"agent":"codex","text":"审一下"}""")).body!!.await()
        protocol.receive(call("open_session", """{"agent":"pi"}""")).body!!.await()
        assertEquals(listOf("open:codex:审一下:[]", "open:pi:null:[]"), backend.calls)
        for (args in listOf("""{"agent":"gemini"}""", """{"text":"审一下"}""", """{"agent":"codex","text":1}""", """{"agent":"codex","close":true}""")) {
            val reply = protocol.receive(call("open_session", args)).body!!.await().asJsonObject
            assertEquals(args, -32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        assertEquals("坏参数没进后端", 2, backend.calls.size)
    }

    @Test fun `改名可指定对方，错误的编号不能变成改自己`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("set_session_title", """{"title":" 资料验收 "}""")).body!!.await()
        protocol.receive(call("set_session_title", """{"session_id":"other","title":"修改"}""")).body!!.await()
        for (args in listOf("{}", """{"title":" "}""", """{"title":"a\u2028b"}""", """{"session_id":"","title":"修改"}""")) {
            val reply = protocol.receive(call("set_session_title", args)).body!!.await()
            assertEquals(args, -32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        assertEquals(listOf("update:null:资料验收:null", "update:other:修改:null"), backend.calls)
    }

    @Test fun `新建和派活能独立指定任务名，拒绝非文本和多行标题`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("open_session", """{"agent":"pi","title":"核对第三批","tags":["校对员"],"text":"开始吧"}""")).body!!.await()
        protocol.receive(call("send_to_session", """{"session_id":"s","title":"复核","tags":["复核员"],"text":"核对附件"}""")).body!!.await()
        protocol.receive(call("send_to_session", """{"session_id":"s","tags":[],"text":"继续"}""")).body!!.await()
        val badOpen = protocol.receive(call("open_session", """{"agent":"pi","title":3}""")).body!!.await()
        val badSend = protocol.receive(call("send_to_session", """{"session_id":"s","text":"开始","title":"a\nb"}""")).body!!.await()
        assertEquals(-32602, badOpen.getAsJsonObject("error")["code"].asInt)
        assertEquals(-32602, badSend.getAsJsonObject("error")["code"].asInt)
        assertEquals(listOf("open:pi:开始吧:[校对员]:核对第三批", "send:s:核对附件:复核:[复核员]", "send:s:继续:null:[]"), backend.calls)
    }

    @Test fun `派活和自主改名默认保留标题，换批次或不确定时沿用原名`() {
        val tools = SessionMcpProtocol.tools().map { it.asJsonObject }.associateBy { it["name"].asString }
        for (name in listOf("send_to_session", "set_session_title")) {
            val description = tools.getValue(name)["description"].asString
            assertTrue(name, description.contains("different kind of task or an unrelated topic"))
            assertTrue(name, description.contains("Keep it for new batches, related assignments"))
            assertTrue(name, description.contains("If unsure, keep it"))
        }
        assertTrue(tools.getValue("send_to_session")["description"].asString.contains("omit title unless renaming"))
    }

    @Test fun `派活后等回信，只有用户明确要求看对话才读记录`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
        val tools = reply.getAsJsonObject("result").getAsJsonArray("tools").associate { it.asJsonObject["name"].asString to it.asJsonObject }
        fun description(name: String) = tools.getValue(name)["description"].asString
        val address = tools.getValue("send_to_session").getAsJsonObject("inputSchema")
            .getAsJsonObject("properties").getAsJsonObject("session_id")["description"].asString
        assertTrue(address, address.contains("final 「」") && address.contains("without the brackets"))
        for (name in listOf("open_session", "send_to_session")) {
            val text = description(name)
            assertTrue(name, text.contains("report completion or failure via send_to_session"))
            assertTrue(name, text.contains("do not poll status or read the recipient's messages or transcript"))
            assertTrue(name, text.contains("end your turn. Resume on the incoming report"))
        }
        val read = description("read_session_messages")
        assertTrue(read.contains("only when the user explicitly asks to see its conversation"))
        assertTrue(read.contains("direct file reads and other tools"))
        assertTrue(description("list_project_sessions").contains("For a progress request use status only"))
        val files = tools.getValue("list_project_sessions").getAsJsonObject("inputSchema")
            .getAsJsonObject("properties").getAsJsonObject("include_files")
        assertTrue(files["description"].asString.contains("only when the user explicitly asks"))
        assertTrue(description("close_session").contains("Do not read the other session to check completion"))
    }

    @Test fun `分工时默认用一个标签，允许主动替换过时的人工标签`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
        val descriptions = reply.getAsJsonObject("result").getAsJsonArray("tools")
            .associate { it.asJsonObject["name"].asString to it.asJsonObject["description"].asString }
        for (name in listOf("list_project_sessions", "set_session_tags", "open_session", "send_to_session")) {
            val text = descriptions.getValue(name)
            assertTrue(name, text.contains("proactively tag yourself and each collaborator by responsibility"))
            assertTrue(name, text.contains("even without a tagging request"))
            assertTrue(name, text.contains("Prefer one concise tag per session, at most 3"))
            assertTrue(name, text.contains("Keep suitable tags"))
            assertTrue(name, text.contains("Only replace outdated tags, including manual ones, when responsibilities change"))
            assertTrue(name, text.contains("Recipients keep assigned roles"))
            assertTrue(name, text.contains("Skip unclear roles"))
            assertTrue(name, text.contains("No automatic tagging for solo work"))
        }
        for (name in listOf("open_session", "send_to_session")) {
            val text = descriptions.getValue(name)
            assertTrue(name, text.contains("Set your own role first with set_session_tags"))
            assertTrue(name, text.contains("with the first assignment or role change"))
            assertTrue(name, text.contains("For ordinary messages, progress and replies omit tags and title"))
            assertTrue(name, text.contains("never pre-edit the recipient"))
            assertTrue(name, text.contains("ask the user"))
        }
        assertFalse(descriptions.getValue("read_session_messages").contains("proactively tag"))
    }

    @Test fun `开会话和替换标签时拒绝四个不同标签，允许三个`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        for ((tool, option) in listOf("open_session" to "\"agent\":\"pi\"", "set_session_tags" to "\"session_id\":\"s\"")) {
            val reply = protocol.receive(call(tool, """{$option,"tags":["a","b","c","d"]}""")).body!!.await()
            assertEquals(tool, -32602, reply.getAsJsonObject("error")["code"].asInt)
            protocol.receive(call(tool, """{$option,"tags":["a","b","c"]}""")).body!!.await()
        }
        assertEquals(listOf("open:pi:null:[a, b, c]", "update:s:null:[a, b, c]"), backend.calls)
    }

    @Test fun `默认改自己，指定编号改对方，标签可用于新建和筛选`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("set_session_tags", """{"tags":[" 指挥官 ","指挥官"]}""")).body!!.await()
        protocol.receive(call("set_session_tags", """{"tags":[],"session_id":"s"}""")).body!!.await()
        protocol.receive(call("open_session", """{"agent":"pi","tags":["员工","前端"]}""")).body!!.await()
        protocol.receive(call("list_project_sessions", """{"tags":["前端"],"agent":"pi","state":"idle","include_files":true}""")).body!!.await()
        assertEquals(listOf("update:null:null:[指挥官]", "update:s:null:[]", "open:pi:null:[员工, 前端]", "list:[前端]:pi:IDLE:true"), backend.calls)
    }

    @Test fun `错误的目标或标签不能误清空自己`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        for (args in listOf("""{"tags":[],"session_id":false}""", "{}", """{"tags":null}""",
            """{"tags":[1]}""", """{"operation":"add","tags":["x"]}""", """{"tags":["a\nb"]}""")) {
            val reply = protocol.receive(call("set_session_tags", args)).body!!.await()
            assertEquals(args, -32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun `关闭明确指定目标并可附带交接编号，坏参数不进后端`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(call("close_session", """{"session_id":"a"}""")).body!!.await()
        protocol.receive(call("close_session", """{"session_id":"b","handoff_to":"c"}""")).body!!.await()
        for (args in listOf("{}", """{"session_id":" "}""", """{"session_id":1}""",
            """{"session_id":"a","handoff_to":null}""", """{"session_id":"a","handoff_to":" "}""",
            """{"session_id":"a","handoff_to":"a"}""", """{"session_id":"a","handoff_to":1}""",
            """{"session_id":"a","user_request":"after_completion"}""", """{"session_id":"a","delete":true}""")) {
            val reply = protocol.receive(call("close_session", args)).body!!.await()
            assertEquals(args, -32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        assertEquals(listOf("close:a:null", "close:b:c"), backend.calls)
    }

    @Test fun `收件端传回上次结果，非法取信请求终止且不调用会话工具`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        val ack = json("""{"id":"a","status":"accepted"}""")
        assertEquals(ack, protocol.receive(json("""{"imux_inbox":$ack}""")).body!!.await()["received"])
        assertTrue(protocol.receive(json("""{"imux_inbox":true}""")).body!!.await()["stop"].asBoolean)
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun `关闭工具声明免确认并标记为破坏性操作`() {
        val tool = SessionMcpProtocol.tools().map { it.asJsonObject }.single { it["name"].asString == "close_session" }
        assertEquals("session_id", tool.getAsJsonObject("inputSchema").getAsJsonArray("required").single().asString)
        val hints = tool.getAsJsonObject("annotations")
        assertTrue(hints["destructiveHint"].asBoolean)
        assertFalse(hints["readOnlyHint"].asBoolean)
        assertFalse(hints["idempotentHint"].asBoolean)
        val text = tool["description"].asString
        assertTrue(text.contains("without a confirmation dialog"))
        assertTrue(text.contains("overall intent across turns"))
        assertTrue(text.contains("arrangements relayed by other sessions"))
        assertTrue(text.contains("verify the result or final report"))
        assertTrue(text.contains("Idle alone is insufficient"))
        assertTrue(text.contains("Close yourself last"))
    }

    @Test fun `开新会话的说明写明只在用户要求时用、没说清用现有的还是新开时先问；标为会改变状态且不可重复`() {
        val tool = SessionMcpProtocol.tools().map { it.asJsonObject }.single { it["name"].asString == "open_session" }
        val text = tool["description"].asString
        assertTrue(text.contains("only when the user asks"))
        // 「再审一下」就是刚才那个，不反复问；问的时候说清对方忙不忙；没开成时告诉用户怎么办
        assertTrue(text.contains("title and whether it is busy"))
        assertTrue(text.contains("tell the user in plain words what happened and what they can do"))
        for (reason in listOf("tab_closed", "ide_busy")) assertTrue(reason, text.contains("$reason means"))
        assertTrue(text.contains("close_session"))
        // 说了新开就开，指明了现有的就用；只说「让 codex 会话审一下」时先问，只开着一个、一个都没开也要问
        assertTrue(text.contains("if they ask for a new one"))
        assertTrue(text.contains("If they point to an open one, or go on with one already used in this conversation that is still open"))
        assertTrue(text.contains("give it the work with send_to_session without asking"))
        assertTrue(text.contains("do not choose for them: check list_project_sessions, then ask"))
        assertTrue(text.contains("even when just one or none is open, and wait for the answer"))
        // 之前那个会话被用户关了，模型还照着记住的编号发：也要先问，不自己另开
        val send = SessionMcpProtocol.tools().map { it.asJsonObject }.single { it["name"].asString == "send_to_session" }["description"].asString
        assertTrue(send.contains("not_open means its tab has been closed, usually by the user: say so and ask whether to open a new one"))
        val hints = tool.getAsJsonObject("annotations")
        assertFalse(hints["readOnlyHint"].asBoolean)
        assertFalse(hints["idempotentHint"].asBoolean)
    }

    @Test fun `会话之间的工具坏参数不进后端：缺会话编号、条数越界或非整数、缺正文、多余字段`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        fun rejected(name: String, args: String) = runBlocking {
            val reply = protocol.receive(call(name, args)).body!!.await().asJsonObject
            assertEquals("$name $args", -32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        rejected("read_session_messages", "{}")
        rejected("read_session_messages", """{"session_id":"s1","limit":0}""")
        rejected("read_session_messages", """{"session_id":"s1","limit":51}""")
        rejected("read_session_messages", """{"session_id":"s1","limit":2.5}""")
        rejected("send_to_session", """{"session_id":"s1"}""")
        rejected("send_to_session", """{"text":"hi"}""")
        rejected("list_project_sessions", """{"x":1}""")
        rejected("list_project_sessions", """{"agent":"nope"}""")
        rejected("list_project_sessions", """{"state":"busy"}""")
        rejected("list_project_sessions", """{"include_files":"false"}""")
        rejected("send_to_session", """{"session_id":"s","text":"开始","tags":["a","b","c","d"]}""")
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun `标签编辑与可改任务名的工具标明可能覆盖数据，查询不带此标记`() {
        val tools = SessionMcpProtocol.tools().map { it.asJsonObject }.associateBy { it["name"].asString }
        fun destructive(name: String) = tools.getValue(name).getAsJsonObject("annotations")["destructiveHint"].asBoolean
        assertTrue(destructive("set_session_tags"))
        assertFalse(destructive("list_project_sessions"))
        assertTrue(destructive("send_to_session"))
        assertTrue(destructive("set_session_title"))
    }

    @Test fun `发给对方标为会改变状态且不可重复，看和读标为只读`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
        val tools = reply.getAsJsonObject("result").getAsJsonArray("tools").map { it.asJsonObject }.associateBy { it["name"].asString }
        fun hint(name: String, key: String) = tools.getValue(name).getAsJsonObject("annotations")[key].asBoolean
        assertTrue(hint("list_project_sessions", "readOnlyHint"))
        assertTrue(hint("read_session_messages", "readOnlyHint"))
        assertFalse(hint("send_to_session", "readOnlyHint"))
        assertFalse(hint("send_to_session", "idempotentHint"))
    }

    @Test fun `朗读的三个工具各自分派到对应动作且不收参数`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        for ((name, action) in listOf(
            "get_read_aloud_status" to "STATUS",
            "enable_read_aloud" to "ENABLE",
            "disable_read_aloud" to "DISABLE",
        )) {
            val reply = protocol.receive(call(name)).body!!.await()
            val text = reply.getAsJsonObject("result").getAsJsonArray("content")[0].asJsonObject["text"].asString
            assertTrue("$name 应分派到 $action：$text", text.contains("speech:$action"))
            val rejected = protocol.receive(call(name, """{"agent":"claude"}""")).body!!.await()
            assertEquals("$name 不接受参数", -32602, rejected.getAsJsonObject("error")["code"].asInt)
        }
        assertEquals(listOf("speech:STATUS", "speech:ENABLE", "speech:DISABLE"), backend.calls)
    }

    @Test fun 对话切换持续听写后更新发送停止判据且保留自动发送设置() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        for ((enabled, stop) in listOf(true to false, false to true)) {
            val reply = protocol.receive(call("continuous_dictation", """{"enabled":$enabled}""")).body!!.await()
            val result = json(reply.getAsJsonObject("result").getAsJsonArray("content")[0].asJsonObject["text"].asString)
            assertEquals(enabled, result["continuous_dictation"].asBoolean)
            assertEquals(stop, com.github.izerui.imux.voice.shouldStopAfterSend(
                backend.voiceSettings.state, com.github.izerui.imux.voice.VoiceState.RECORDING,
            ))
            assertTrue("切换持续听写不改变自动发送", backend.voiceSettings.state.autoSubmit)
        }
    }

    @Test fun `查询持续听写不改配置且不把偏好冒充麦克风状态`() = runBlocking {
        val backend = Backend()
        backend.voiceSettings.update { it.copy(stopAfterSend = false, autoSubmit = false) }
        val before = backend.voiceSettings.state
        val reply = SessionMcpProtocol(backend, this).receive(call("continuous_dictation")).body!!.await()
        val result = json(reply.getAsJsonObject("result").getAsJsonArray("content")[0].asJsonObject["text"].asString)
        assertEquals(before, backend.voiceSettings.state)
        assertTrue(result["continuous_dictation"].asBoolean)
        assertFalse(result["auto_submit"].asBoolean)
        assertEquals("application", result["scope"].asString)
        assertFalse(result.has("recording"))
    }

    @Test fun `持续听写拒绝非布尔参数和额外字段且不改设置`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        val before = backend.voiceSettings.state
        for (args in listOf("""{"enabled":"true"}""", """{"enabled":null}""", """{"enabled":1}""",
            """{"enabled":[]}""", """{"enabled":true,"session":"other"}""")) {
            val reply = protocol.receive(call("continuous_dictation", args)).body!!.await()
            assertEquals(args, -32602, reply.getAsJsonObject("error")["code"].asInt)
            assertEquals(args, before, backend.voiceSettings.state)
        }
    }

    @Test fun `上报缺少字段不能当成获取上下文`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this).receive(call("report_progress")).body!!.await()
        assertEquals(-32602, reply.getAsJsonObject("error")["code"].asInt)
        assertTrue(backend.calls.isEmpty())
    }

    @Test fun `只传百分比和说明即可分派上报`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this).receive(call("report_progress", """{"percent":60,"message":"正在测试"}""")).body!!.await()
        assertNotNull(reply.getAsJsonObject("result"))
        assertEquals(listOf("progress"), backend.calls)
    }

    @Test fun `初始化报告会话服务名`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")).body!!.await()
        assertEquals("imux_session", reply.getAsJsonObject("result").getAsJsonObject("serverInfo")["name"].asString)
    }

    @Test fun `参数分派到后端，失败结果标为 isError`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        val enable = protocol.receive(call("enable_pair_programming", """{"agent":"codex"}""")).body!!.await().getAsJsonObject("result")
        assertFalse(enable["isError"].asBoolean)
        assertEquals("enable:codex", enable.getAsJsonObject("structuredContent")["call"].asString)
        protocol.receive(call("enable_pair_programming")).body!!.await()
        protocol.receive(call("review_once", """{"agent":"pi","instruction":"看并发"}""")).body!!.await()
        protocol.receive(call("review_once")).body!!.await()
        val disable = protocol.receive(call("disable_pair_programming")).body!!.await().getAsJsonObject("result")
        assertTrue(disable["isError"].asBoolean)
        assertEquals(listOf("enable:codex", "enable:null", "review:pi:看并发", "review:null:null", "disable"), backend.calls)
    }

    @Test fun `多余参数、非字符串伙伴和未知工具被拒绝且不调用后端`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        listOf(
            call("disable_pair_programming", """{"agent":"codex"}"""),
            call("enable_pair_programming", """{"session":"other"}"""),
            call("enable_pair_programming", """{"agent":1}"""),
            call("enable_pair_programming", """{"instruction":"看并发"}"""),
            call("review_once", """{"instruction":1}"""),
            call("review_once", """{"session":"other"}"""),
            call("send_image"),
            call("get_progress_context"),
            call("report_progress", """{"percent":60,"message":"测试","progressId":"old"}"""),
        ).forEach {
            val reply = protocol.receive(it).body!!.await()
            assertEquals(-32602, reply.getAsJsonObject("error")["code"].asInt)
        }
        assertTrue(backend.calls.isEmpty())
    }

    private fun hook(text: String) = readProgressHook(text.reader())

    @Test fun `主会话工具完成且后端要提醒时以附加上下文回复`() = runBlocking {
        val backend = Backend().apply { nudge = "X" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Read","tool_input":{"file_path":"/a"}}""")).body!!.await()
        assertEquals(json("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"X"}}"""), reply)
        assertEquals(listOf("tool:Read:false"), backend.calls)
    }

    @Test fun `后端不提醒时工具完成钩子回空对象`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Bash","tool_input":{"command":"ls","description":"列文件"}}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals(listOf("tool:Bash:false"), backend.calls)
    }

    @Test fun `子代理的工具完成钩子不调用后端`() = runBlocking {
        val backend = Backend().apply { nudge = "进度" }
        val protocol = SessionMcpProtocol(backend, this)
        for (event in listOf("PostToolUse", "PostToolUseFailure")) {
            val reply = protocol.receive(hook("""{"hook_event_name":"$event","session_id":"main","agent_id":"child","tool_name":"Read"}""")).body!!.await()
            assertEquals(event, JsonObject(), reply)
            assertTrue("$event 不调用后端", backend.calls.isEmpty())
        }
    }

    @Test fun `进度生命周期出错时钩子回空对象`() = runBlocking {
        val backend = Backend().apply { lifecycleError = true }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"Stop","session_id":"main"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals("生命周期确实被调用并抛错", listOf("Stop:main"), backend.calls)
    }

    @Test fun `旧客户端身份和定位参数被跳过且进度提醒照常返回`() = runBlocking {
        val input = JsonObject().apply {
            addProperty("hook_event_name", "PostToolUse")
            addProperty("tool_name", "Write")
            addProperty("imux_client", "pi")
            add("tool_input", JsonObject().apply {
                addProperty("file", "src/A.kt")
                addProperty("file_path", "src/A.kt")
                addProperty("line", 3)
                addProperty("symbol", "A")
                addProperty("content", "x".repeat(200_000))
                addProperty("path", "p".repeat(5000))
                add("column", JsonObject())
            })
        }
        val metadata = readProgressHook(input.toString().reader())
        assertEquals(json("""{"hook_event_name":"PostToolUse","tool_name":"Write"}"""), metadata)
        val backend = Backend().apply { nudge = "进度" }
        val reply = SessionMcpProtocol(backend, this).receive(metadata).body!!.await()
        assertEquals(json("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"进度"}}"""), reply)
        assertEquals(listOf("tool:Write:false"), backend.calls)
    }

    @Test fun `工具出错钩子以出错身份计数且回空对象`() = runBlocking {
        val backend = Backend().apply { nudge = "X" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUseFailure","session_id":"main","tool_name":"Bash"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals(listOf("tool:Bash:true"), backend.calls)
    }

    @Test fun `子任务结束钩子记为后台返回`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"SubagentStop","session_id":"main","agent_id":"a1"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals(listOf("background"), backend.calls)
    }

    @Test fun `后端抛错时钩子回空对象`() = runBlocking {
        val backend = Backend().apply { nudgeError = true }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Read"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
    }

    @Test fun `工具完成钩子只读出工具名`() {
        val input = JsonObject().apply {
            addProperty("hook_event_name", "PostToolUse")
            addProperty("session_id", "main")
            addProperty("tool_name", "Write")
            add("tool_input", JsonObject().apply {
                addProperty("content", "x".repeat(200_000))
                addProperty("description", "写" .repeat(100))
            })
            add("tool_response", JsonObject().apply { addProperty("content", "y".repeat(200_000)) })
        }
        val metadata = readProgressHook(input.toString().reader())
        assertEquals(setOf("hook_event_name", "session_id", "tool_name"), metadata.keySet())
        assertEquals("Write", metadata["tool_name"].asString)
    }

    @Test fun `工具名超长或参数不是对象时只丢该字段`() {
        val metadata = hook("""{"hook_event_name":"PostToolUse","tool_name":"${"t".repeat(300)}","tool_input":{"description":{"x":1}}}""")
        assertEquals(setOf("hook_event_name"), metadata.keySet())
        val notObject = hook("""{"hook_event_name":"PostToolUse","tool_name":"Read","tool_input":"raw"}""")
        assertEquals(setOf("hook_event_name", "tool_name"), notObject.keySet())
    }

    @Test fun `上报工具开始前的钩子只对上报工具注册`() {
        val hooks = json(progressHookSettings("http://127.0.0.1:123/imux/session-mcp")).getAsJsonObject("hooks")
        val group = hooks.getAsJsonArray("PreToolUse")[0].asJsonObject
        assertEquals("mcp__imux_session__report_progress", group["matcher"].asString)
        assertFalse("其余事件不加匹配条件", hooks.getAsJsonArray("PostToolUse")[0].asJsonObject.has("matcher"))
    }

    @Test fun `主会话开始上报时记下正在上报且不返回审批决定`() = runBlocking {
        val backend = Backend()
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PreToolUse","session_id":"main","tool_name":"mcp__imux_session__report_progress"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals(listOf("reportStarting"), backend.calls)
        SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PreToolUse","session_id":"main","agent_id":"c","tool_name":"mcp__imux_session__report_progress"}""")).body!!.await()
        assertEquals("子代理不算", 1, backend.calls.size)
    }

    /** 「预约了能取消」也要能说出来：用户说「算了别审了」时，模型得知道调哪个工具。 */
    @Test
    fun `审查一次的说明指明怎么取消，关闭结对的说明写明会撤销尚未开始的预约`() {
        val tools = SessionMcpProtocol.tools()
        fun description(name: String) = tools.map { it.asJsonObject }.single { it["name"].asString == name }["description"].asString
        assertTrue(description("review_once").contains("call disable_pair_programming to cancel the scheduled review"))
        assertTrue("审查一次不会打开持续结对", description("review_once").contains("It does not turn on continuous pair programming"))
        assertTrue(description("disable_pair_programming").contains("one-time review scheduled with review_once that has not started yet"))
    }
}
