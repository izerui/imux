package com.github.izerui.imux.terminal

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

class PiPluginMcpBehaviorTest {
    @Test fun `实际扩展注册手机工具且重载后仍有同一凭证`() {
        val result = run("""
            extension(api);
            extension(api);
            console.log(JSON.stringify({registrations, remaining: process.env.IMUX_MOBILE_TOKEN, hooks}));
        """)
        val registrations = result.getAsJsonArray("registrations")
        assertEquals(2, registrations.size())
        assertEquals(registrations[0], registrations[1])
        val registration = registrations[0].asJsonObject
        assertEquals("imux_mobile", registration["name"].asString)
        val config = registration.getAsJsonObject("config")
        assertEquals(180, config["timeout"].asInt)
        assertEquals("direct", config["exposure"].asString)
        assertEquals("Bearer test-token", config.getAsJsonObject("headers")["Authorization"].asString)
        assertFalse(result.has("remaining"))
        assertEquals(0, result["hooks"].asInt)
    }

    @Test fun `注册出错时扩展提示降级而不中断执行`() {
        val result = run("""
            extension({...api, registerMcpServer(){throw new Error("failure")}});
            console.log(JSON.stringify({continued:true, registrations}));
        """)
        assertTrue(result["continued"].asBoolean)
        assertEquals(0, result.getAsJsonArray("registrations").size())
    }

    @Test fun `会话服务与手机服务各用自己的凭证注册且只设一个时只注册一个`() {
        val both = run("""
            process.env.IMUX_SESSION_URL = "http://127.0.0.1:63342/imux/session-mcp";
            process.env.IMUX_SESSION_TOKEN = "session-token";
            extension(api);
            console.log(JSON.stringify({registrations, remaining: process.env.IMUX_SESSION_TOKEN}));
        """)
        val registrations = both.getAsJsonArray("registrations").map { it.asJsonObject }
        assertEquals(listOf("imux_mobile", "imux_session"), registrations.map { it["name"].asString })
        assertEquals("Bearer session-token", registrations[1].getAsJsonObject("config").getAsJsonObject("headers")["Authorization"].asString)
        assertFalse(both.has("remaining"))

        val sessionOnly = run("""
            process.env.IMUX_SESSION_URL = "http://127.0.0.1:63342/imux/session-mcp";
            process.env.IMUX_SESSION_TOKEN = "session-token";
            extension(api);
            console.log(JSON.stringify({registrations}));
        """, mobile = false)
        assertEquals(listOf("imux_session"), sessionOnly.getAsJsonArray("registrations").map { it.asJsonObject["name"].asString })
    }

    @Test fun `代码导航服务用自己的凭证注册且凭证读出后从环境里删除`() {
        val result = run("""
            process.env.IMUX_CODE_URL = "http://127.0.0.1:63342/imux/code-mcp";
            process.env.IMUX_CODE_TOKEN = "code-token";
            extension(api);
            console.log(JSON.stringify({registrations, remaining: process.env.IMUX_CODE_TOKEN}));
        """, mobile = false)
        val registrations = result.getAsJsonArray("registrations").map { it.asJsonObject }
        assertEquals(listOf("imux_code"), registrations.map { it["name"].asString })
        val config = registrations[0].getAsJsonObject("config")
        assertEquals("http://127.0.0.1:63342/imux/code-mcp", config["url"].asString)
        assertEquals("Bearer code-token", config.getAsJsonObject("headers")["Authorization"].asString)
        assertFalse(result.has("remaining"))
    }

    @Test fun `引导词由插件内置 MCP 扩展写进与 IDEA MCP 扩展同一段系统提示，重载后仍在且不留给子进程`() {
        val result = run("""
            process.env.IMUX_CODE_URL = "http://127.0.0.1:63342/imux/code-mcp";
            process.env.IMUX_CODE_TOKEN = "code-token";
            process.env.IMUX_MCP_GUIDANCE = "map the chain first";
            extension(api);
            extension(api);
            const sections = handlers.map(({handler}) => {
              const event = {systemPromptOptions: {sections: {}}};
              handler(event);
              return event.systemPromptOptions.sections.imux_idea_mcp;
            });
            console.log(JSON.stringify({sections, remaining: process.env.IMUX_MCP_GUIDANCE}));
        """, mobile = false)
        assertEquals(listOf("map the chain first", "map the chain first"), result.getAsJsonArray("sections").map { it.asString })
        assertFalse(result.has("remaining"))
    }

    @Test fun `没有引导词时插件内置 MCP 扩展不注册系统提示钩子`() {
        val result = run("""
            extension(api);
            console.log(JSON.stringify({hooks}));
        """)
        assertEquals(0, result["hooks"].asInt)
    }

    /** 带会话服务凭证、假 fetch 的进度提醒场景；[reply] 是假插件返回的 JSON（null 表示请求失败）。 */
    private fun nudgeScenario(reply: String?, body: String) = run("""
        process.env.IMUX_SESSION_URL = "http://127.0.0.1:63342/imux/session-mcp";
        process.env.IMUX_SESSION_TOKEN = "session-token";
        const requests = [];
        globalThis.fetch = async (url, init) => {
          requests.push({url, headers: init.headers, body: JSON.parse(init.body)});
          ${if (reply == null) "throw new Error(\"unreachable\");" else "return {ok: true, json: async () => ($reply)};"}
        };
        extension(api);
        const on = (name) => handlers.filter((h) => h.event === name).map((h) => h.handler);
        const settle = () => new Promise((resolve) => setTimeout(resolve, 20));
        $body
    """, mobile = false)

    @Test fun `工具完成的询问带上该次工具的参数`() {
        val result = nudgeScenario("{}", """
            on("tool_execution_start")[0]?.({toolCallId: "1", toolName: "edit", args: {path: "a.kt"}});
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "edit", isError: false});
            console.log(JSON.stringify({requests}));
        """)
        val body = result.getAsJsonArray("requests").single().asJsonObject.getAsJsonObject("body")
        assertTrue(body.has("tool_input"))
        assertEquals("a.kt", body.getAsJsonObject("tool_input")["path"].asString)
    }

    @Test fun `参数用完即删不在内存里累积`() {
        val result = nudgeScenario("{}", """
            on("tool_execution_start")[0]?.({toolCallId: "1", toolName: "edit", args: {path: "a.kt"}});
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "edit", isError: false});
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "edit", isError: false});
            console.log(JSON.stringify({requests}));
        """)
        val requests = result.getAsJsonArray("requests")
        assertTrue(requests[0].asJsonObject.getAsJsonObject("body").has("tool_input"))
        assertFalse(requests[1].asJsonObject.getAsJsonObject("body").has("tool_input"))
    }

    @Test fun `一轮结束时通知插件`() {
        val result = nudgeScenario("{}", """
            const timeouts = [];
            AbortSignal.timeout = (ms) => { timeouts.push(ms); return new AbortController().signal; };
            const returned = on("agent_end")[0]({});
            await settle();
            console.log(JSON.stringify({requests, timeouts, nonblocking: returned === undefined}));
        """)
        val request = result.getAsJsonArray("requests").single().asJsonObject
        assertEquals("http://127.0.0.1:63342/imux/session-mcp?progress-hook", request["url"].asString)
        assertEquals("Bearer session-token", request.getAsJsonObject("headers")["Authorization"].asString)
        assertEquals(JsonParser.parseString("""{"hook_event_name":"Stop"}"""), request["body"])
        assertEquals(listOf(300), result.getAsJsonArray("timeouts").map { it.asInt })
        assertTrue(result["nonblocking"].asBoolean)
    }

    @Test fun `写入正文不进入请求且交底定位字段保留`() {
        val result = nudgeScenario("{}", """
            const start = on("tool_execution_start")[0];
            start?.({toolCallId: "1", toolName: "write", args: {path: "a.kt", content: "secret".repeat(1000000)}});
            start?.({toolCallId: "2", toolName: "imux_code_design_brief", args: {file: "b.kt", line: 12, column: 3, symbol: "run", extra: "secret"}});
            await on("tool_execution_end")[0]({toolCallId: "2", toolName: "imux_code_design_brief"});
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "write"});
            console.log(JSON.stringify({requests}));
        """)
        val requests = result.getAsJsonArray("requests")
        assertEquals(JsonParser.parseString("""{"file":"b.kt","line":12,"column":3,"symbol":"run"}"""), requests[0].asJsonObject.getAsJsonObject("body")["tool_input"])
        assertEquals(JsonParser.parseString("""{"path":"a.kt"}"""), requests[1].asJsonObject.getAsJsonObject("body")["tool_input"])
    }

    @Test fun `轮次结束清除未完成调用参数且通知失败不抛错`() {
        val result = nudgeScenario(null, """
            on("tool_execution_start")[0]?.({toolCallId: "1", toolName: "edit", args: {path: "a.kt"}});
            const returned = on("agent_end")[0]({});
            await settle();
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "edit"});
            console.log(JSON.stringify({requests, nonblocking: returned === undefined}));
        """)
        val requests = result.getAsJsonArray("requests")
        assertEquals(2, requests.size())
        assertEquals("Stop", requests[0].asJsonObject.getAsJsonObject("body")["hook_event_name"].asString)
        assertFalse(requests[1].asJsonObject.getAsJsonObject("body").has("tool_input"))
        assertTrue(result["nonblocking"].asBoolean)
    }

    @Test fun `主会话工具结束后下一次请求临时附加提醒且只附加一次`() {
        val result = nudgeScenario("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"N"}}""", """
            // 不额外等待：Pi 会 await 扩展处理函数，下一次请求前提醒必须已经就位
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "read", isError: false}, {});
            const messages = [{role: "user", content: [{type: "text", text: "hi"}]}];
            const first = await on("context")[0]({messages}, {});
            const second = await on("context")[0]({messages}, {});
            console.log(JSON.stringify({requests, first, second: second ?? null, original: messages.length}));
        """)
        val request = result.getAsJsonArray("requests").single().asJsonObject
        assertTrue(request["url"].asString.endsWith("/imux/session-mcp?progress-hook"))
        assertEquals("Bearer session-token", request.getAsJsonObject("headers")["Authorization"].asString)
        assertEquals("PostToolUse", request.getAsJsonObject("body")["hook_event_name"].asString)
        assertEquals("read", request.getAsJsonObject("body")["tool_name"].asString)
        val appended = result.getAsJsonObject("first").getAsJsonArray("messages")
        assertEquals(2, appended.size())
        assertEquals("N", appended[1].asJsonObject.getAsJsonArray("content")[0].asJsonObject["text"].asString)
        assertTrue("第二次请求不再带旧提醒", result["second"].isJsonNull)
        assertEquals("原消息列表不被改动", 1, result["original"].asInt)
    }

    @Test fun `一轮结束时丢掉还没送出的提醒`() {
        val result = nudgeScenario("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"N"}}""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "read", isError: false}, {});
            for (const h of on("agent_end")) await h({}, {});
            const out = await on("context")[0]({messages: []}, {});
            console.log(JSON.stringify({out: out ?? null}));
        """)
        assertTrue("上一轮的提醒不能带进下一轮的第一句话", result["out"].isJsonNull)
    }

    @Test fun `同批有工具出错时作废已拿到的提醒`() {
        val result = nudgeScenario("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"N"}}""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "read", isError: false}, {});
            globalThis.fetch = async () => ({ok: true, json: async () => ({})});
            for (const h of on("tool_execution_end")) await h({toolCallId: "2", toolName: "bash", isError: true}, {});
            const out = await on("context")[0]({messages: []}, {});
            console.log(JSON.stringify({out: out ?? null}));
        """)
        assertTrue("AI 正要处理失败结果时不能被催", result["out"].isJsonNull)
    }

    @Test fun `出错之后才返回的提醒同样作废`() {
        val result = nudgeScenario("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"N"}}""", """
            const late = on("tool_execution_end").map((h) => h({toolCallId: "1", toolName: "read", isError: false}, {}));
            for (const h of on("tool_execution_end")) h({toolCallId: "2", toolName: "bash", isError: true}, {});
            await Promise.all(late);
            await settle();
            const out = await on("context")[0]({messages: []}, {});
            console.log(JSON.stringify({out: out ?? null}));
        """)
        assertTrue(result["out"].isJsonNull)
    }

    @Test fun `同批里已经上报过进度时作废已拿到的提醒`() {
        val result = nudgeScenario("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"N"}}""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "read", isError: false}, {});
            for (const h of on("tool_execution_end")) await h({toolCallId: "2", toolName: "imux_session_report_progress", isError: false}, {});
            const out = await on("context")[0]({messages: []}, {});
            console.log(JSON.stringify({out: out ?? null}));
        """)
        assertTrue("刚报过就不用再催", result["out"].isJsonNull)
    }

    /** 按请求的工具名回不同提醒的假插件：[replies] 是 工具名 → 回复 JSON 的 JS 对象字面量。 */
    private fun perToolScenario(replies: String, body: String) = nudgeScenario("{}", """
        const replies = $replies;
        globalThis.fetch = async (url, init) => {
          const request = JSON.parse(init.body);
          requests.push({url, headers: init.headers, body: request});
          return {ok: true, json: async () => (replies[request.tool_name] ?? {})};
        };
        const text = (out) => out?.messages?.at(-1)?.content?.[0]?.text ?? null;
        $body
    """)

    @Test fun `工具完成的询问报上 Pi 身份而轮次结束不带`() {
        val result = nudgeScenario("{}", """
            await on("tool_execution_end")[0]({toolCallId: "1", toolName: "read", isError: false});
            on("agent_end")[0]({});
            await settle();
            console.log(JSON.stringify({requests}));
        """)
        val requests = result.getAsJsonArray("requests")
        assertEquals("pi", requests[0].asJsonObject.getAsJsonObject("body")["imux_client"].asString)
        assertFalse(requests[1].asJsonObject.getAsJsonObject("body").has("imux_client"))
    }

    @Test fun `同批两条提醒都送达而不是后到的覆盖先到的`() {
        val result = perToolScenario("""{
            edit: {imuxDesignNudge: "D1"},
            write: {imuxDesignNudge: "D2"},
            read: {hookSpecificOutput: {hookEventName: "PostToolUse", additionalContext: "P"}},
        }""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "edit", isError: false}, {});
            for (const h of on("tool_execution_end")) await h({toolCallId: "2", toolName: "write", isError: false}, {});
            for (const h of on("tool_execution_end")) await h({toolCallId: "3", toolName: "read", isError: false}, {});
            const first = text(await on("context")[0]({messages: []}, {}));
            const second = text(await on("context")[0]({messages: []}, {}));
            console.log(JSON.stringify({first, second}));
        """)
        val first = result["first"].asString
        assertTrue(first, first.contains("D1"))
        assertTrue(first, first.contains("D2"))
        assertTrue(first, first.contains("P"))
        assertTrue("送出后清空", result["second"].isJsonNull)
    }

    @Test fun `同批上报过进度时只作废进度提醒而设计提醒照常送达`() {
        val result = perToolScenario("""{
            edit: {hookSpecificOutput: {hookEventName: "PostToolUse", additionalContext: "P"}, imuxDesignNudge: "D"},
        }""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "edit", isError: false}, {});
            for (const h of on("tool_execution_end")) await h({toolCallId: "2", toolName: "imux_session_report_progress", isError: false}, {});
            const out = text(await on("context")[0]({messages: []}, {}));
            console.log(JSON.stringify({out}));
        """)
        assertEquals("D", result["out"].asString)
    }

    @Test fun `出错批次不附提醒而设计提醒留到下一次请求送达`() {
        val result = perToolScenario("""{
            edit: {hookSpecificOutput: {hookEventName: "PostToolUse", additionalContext: "P"}, imuxDesignNudge: "D"},
        }""", """
            for (const h of on("tool_execution_end")) await h({toolCallId: "1", toolName: "edit", isError: false}, {});
            for (const h of on("tool_execution_end")) await h({toolCallId: "2", toolName: "bash", isError: true}, {});
            const blocked = text(await on("context")[0]({messages: []}, {}));
            const next = text(await on("context")[0]({messages: []}, {}));
            const after = text(await on("context")[0]({messages: []}, {}));
            console.log(JSON.stringify({blocked, next, after}));
        """)
        assertTrue("出错的那批不附任何提醒", result["blocked"].isJsonNull)
        assertEquals("进度提醒作废，设计提醒下一次送达", "D", result["next"].asString)
        assertTrue("只送一次", result["after"].isJsonNull)
    }

    @Test fun `出错的工具以出错事件上报`() {
        val result = nudgeScenario("{}", """
            for (const h of on("tool_execution_end")) h({toolCallId: "1", toolName: "bash", isError: true}, {});
            await settle();
            console.log(JSON.stringify({requests}));
        """)
        val body = result.getAsJsonArray("requests").single().asJsonObject.getAsJsonObject("body")
        assertEquals("PostToolUseFailure", body["hook_event_name"].asString)
    }

    @Test fun `嵌套工具调用不上报`() {
        val result = nudgeScenario("{}", """
            for (const h of on("tool_execution_end")) h({toolCallId: "2", toolName: "read", isError: false, parentToolCallId: "1"}, {});
            await settle();
            console.log(JSON.stringify({requests}));
        """)
        assertEquals(0, result.getAsJsonArray("requests").size())
    }

    @Test fun `插件不可达时不抛错也不附加`() {
        val result = nudgeScenario(null, """
            for (const h of on("tool_execution_end")) h({toolCallId: "1", toolName: "read", isError: false}, {});
            await settle();
            const out = await on("context")[0]({messages: []}, {});
            console.log(JSON.stringify({out: out ?? null}));
        """)
        assertTrue(result["out"].isJsonNull)
    }

    @Test fun `没有会话服务凭证时不注册进度钩子`() {
        val result = run("""
            extension(api);
            console.log(JSON.stringify({events: handlers.map((h) => h.event)}));
        """)
        val events = result.getAsJsonArray("events").map { it.asString }
        assertFalse(events.contains("tool_execution_end"))
        assertFalse(events.contains("context"))
    }

    private fun run(body: String, mobile: Boolean = true): com.google.gson.JsonObject {
        val module = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of("src/main/js/pi-imux-mcp.js")))
        val mobileEnv = if (mobile) {
            """
            process.env.IMUX_MOBILE_URL = "http://127.0.0.1:63342/imux/mobile-mcp";
            process.env.IMUX_MOBILE_TOKEN = "test-token";
            """
        } else ""
        val script = """
            import extension from "data:text/javascript;base64,$module";
            $mobileEnv
            const registrations = [];
            const handlers = [];
            let hooks = 0;
            const api = {
              registerMcpServer(name,config){registrations.push({name,config})},
              on(event,handler){hooks++; handlers.push({event,handler})}
            };
            $body
        """.trimIndent()
        val process = ProcessBuilder("node", "--input-type=module", "-e", script).apply {
            // 测试场景自己注入配置，不继承启动终端里的真实 MCP 服务。
            listOf("IMUX_MOBILE_URL", "IMUX_MOBILE_TOKEN", "IMUX_SESSION_URL", "IMUX_SESSION_TOKEN", "IMUX_CODE_URL", "IMUX_CODE_TOKEN", "IMUX_MCP_GUIDANCE")
                .forEach { environment().remove(it) }
        }.start()
        assertTrue("Node extension harness timed out", process.waitFor(10, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        val error = process.errorStream.bufferedReader().readText()
        assertEquals(error, 0, process.exitValue())
        return JsonParser.parseString(output).asJsonObject
    }
}
