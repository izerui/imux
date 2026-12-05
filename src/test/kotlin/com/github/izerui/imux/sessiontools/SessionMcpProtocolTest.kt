package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.mcp.McpToolResult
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
        override suspend fun lifecycle(event: String, sessionId: String) {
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
        /** 设计提醒的调用单独记，免得打乱上面只关心进度的断言。 */
        val designCalls = mutableListOf<String>()
        val designInputs = mutableListOf<JsonObject?>()
        var designNudge: String? = null
        override suspend fun designToolCompleted(agent: String, tool: String, input: JsonObject?, failed: Boolean): String? {
            designCalls += "design:$agent:$tool:$failed"
            designInputs += input
            return designNudge
        }
        override suspend fun agentEnded(agent: String) { designCalls += "agentEnded:$agent" }
        override suspend fun turnEnded() { designCalls += "turnEnded" }
        override suspend fun reportStarting() { calls += "reportStarting" }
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
        protocol.receive(json("""{"hook_event_name":"Stop","session_id":"main","agent_id":"child"}""")).body!!.await()
        assertEquals("子代理结束不能关闭主会话进度", 3, backend.calls.size)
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

    @Test fun `工具列表是会话工具包含单个进度入口且不暴露内部身份`() = runBlocking {
        val reply = SessionMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
        val tools = reply.getAsJsonObject("result").getAsJsonArray("tools").map { it.asJsonObject }
        assertEquals(
            listOf(
                "get_pair_status", "enable_pair_programming", "review_once", "report_progress", "disable_pair_programming",
                "get_read_aloud_status", "enable_read_aloud", "disable_read_aloud",
                "continuous_dictation",
            ),
            tools.map { it["name"].asString },
        )
        val properties = tools.map { it.getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet() }
        assertEquals(
            listOf(emptySet(), setOf("agent"), setOf("agent", "instruction"), setOf("percent", "message"), emptySet(), emptySet(), emptySet(), emptySet(), setOf("enabled")),
            properties,
        )
        assertTrue(tools[2]["description"].asString.contains("starts when your current turn ends"))
        val progressDescription = tools[3]["description"].asString
        assertTrue(progressDescription.contains("directly", true))
        assertFalse(progressDescription.contains("stale", true))
        assertFalse(progressDescription.contains("observed foreground turn", true))
        assertTrue(tools[4]["description"].asString.contains("explicitly asks"))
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

    @Test fun `子代理的工具完成只取设计提醒不取进度提醒`() = runBlocking {
        val backend = Backend().apply { nudge = "进度"; designNudge = "设计" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","agent_id":"child","tool_name":"Read"}""")).body!!.await()
        assertEquals(json("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"设计"}}"""), reply)
        assertTrue("进度提醒未被调用", backend.calls.isEmpty())
        assertEquals(listOf("design:child:Read:false"), backend.designCalls)
    }

    @Test fun `钩子把代理和工具参数交给设计提醒`() = runBlocking {
        val backend = Backend()
        SessionMcpProtocol(backend, this).receive(hook(
            """{"hook_event_name":"PostToolUse","session_id":"main","agent_id":"a7","tool_name":"Edit","tool_input":{"file_path":"/p/A.kt","old_string":"x","new_string":"y"}}"""
        )).body!!.await()
        assertEquals(listOf("design:a7:Edit:false"), backend.designCalls)
        assertEquals(json("""{"file_path":"/p/A.kt"}"""), backend.designInputs.single())
        SessionMcpProtocol(backend, this).receive(hook(
            """{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Read"}"""
        )).body!!.await()
        assertEquals("主会话记为空代理名", "design::Read:false", backend.designCalls.last())
        assertNull("没有参数时传 null", backend.designInputs.last())
    }

    @Test fun `进度提醒和设计提醒同时有时拼成一段`() = runBlocking {
        val backend = Backend().apply { nudge = "进度"; designNudge = "设计" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Read"}""")).body!!.await()
        assertEquals("进度\n\n设计", reply.getAsJsonObject("hookSpecificOutput")["additionalContext"].asString)
    }

    @Test fun `Pi 的请求把设计提醒放进单独字段而进度提醒仍在附加上下文`() = runBlocking {
        val backend = Backend().apply { nudge = "进度"; designNudge = "设计" }
        val both = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","tool_name":"Read","imux_client":"pi"}""")).body!!.await()
        assertEquals(json("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"进度"},"imuxDesignNudge":"设计"}"""), both)
        backend.nudge = null
        val designOnly = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","tool_name":"Read","imux_client":"pi"}""")).body!!.await()
        assertEquals(json("""{"imuxDesignNudge":"设计"}"""), designOnly)
        backend.designNudge = null
        val none = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","tool_name":"Read","imux_client":"pi"}""")).body!!.await()
        assertEquals(JsonObject(), none)
    }

    @Test fun `不是 Pi 的请求不出现单独的设计提醒字段`() = runBlocking {
        val backend = Backend().apply { designNudge = "设计" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","tool_name":"Read","imux_client":"other"}""")).body!!.await()
        assertEquals(json("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"设计"}}"""), reply)
    }

    @Test fun `进度提醒出错时设计提醒照常送出`() = runBlocking {
        val backend = Backend().apply { nudgeError = true; designNudge = "设计" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUse","session_id":"main","tool_name":"Read"}""")).body!!.await()
        assertEquals("设计", reply.getAsJsonObject("hookSpecificOutput")["additionalContext"].asString)
    }

    @Test fun `工具出错时两种提醒都不回`() = runBlocking {
        val backend = Backend().apply { nudge = "进度"; designNudge = "设计" }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"PostToolUseFailure","session_id":"main","tool_name":"Edit"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals("进度照常计数", listOf("tool:Edit:true"), backend.calls)
        assertEquals("设计照常收到", listOf("design::Edit:true"), backend.designCalls)
    }

    @Test fun `子代理结束时通知设计提醒清理`() = runBlocking {
        val backend = Backend()
        SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"SubagentStop","session_id":"main","agent_id":"a1"}""")).body!!.await()
        assertEquals(listOf("agentEnded:a1"), backend.designCalls)
    }

    @Test fun `主会话轮次结束通知设计提醒而子代理与开始不通知`() = runBlocking {
        val backend = Backend()
        val protocol = SessionMcpProtocol(backend, this)
        protocol.receive(hook("""{"hook_event_name":"Stop","session_id":"main"}""")).body!!.await()
        assertEquals(listOf("turnEnded"), backend.designCalls)
        protocol.receive(hook("""{"hook_event_name":"StopFailure"}""")).body!!.await()
        assertEquals("没有会话号也通知", listOf("turnEnded", "turnEnded"), backend.designCalls)
        protocol.receive(hook("""{"hook_event_name":"Stop","session_id":"main","agent_id":"c"}""")).body!!.await()
        protocol.receive(hook("""{"hook_event_name":"UserPromptSubmit","session_id":"main"}""")).body!!.await()
        assertEquals("子代理与开始不算", 2, backend.designCalls.size)
    }

    @Test fun `进度生命周期出错时设计提醒照常随轮次结束作废`() = runBlocking {
        val backend = Backend().apply { lifecycleError = true }
        val reply = SessionMcpProtocol(backend, this)
            .receive(hook("""{"hook_event_name":"Stop","session_id":"main"}""")).body!!.await()
        assertEquals(JsonObject(), reply)
        assertEquals("生命周期确实被调用并抛错", listOf("Stop:main"), backend.calls)
        assertEquals(listOf("turnEnded"), backend.designCalls)
    }

    @Test fun `工具参数只保留定位字段`() {
        val input = JsonObject().apply {
            addProperty("hook_event_name", "PostToolUse")
            addProperty("tool_name", "mcp__imux_code__design_brief")
            add("tool_input", JsonObject().apply {
                addProperty("file", "src/A.kt")
                addProperty("line", 3)
                addProperty("symbol", "A")
                addProperty("content", "x".repeat(200_000))
                addProperty("path", "p".repeat(5000))
                add("column", JsonObject())
            })
        }
        val metadata = readProgressHook(input.toString().reader())
        assertEquals(json("""{"file":"src/A.kt","line":3,"symbol":"A"}"""), metadata.getAsJsonObject("tool_input"))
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
        assertTrue(description("disable_pair_programming").contains("one-time review scheduled with review_once that has not started yet"))
    }
}
