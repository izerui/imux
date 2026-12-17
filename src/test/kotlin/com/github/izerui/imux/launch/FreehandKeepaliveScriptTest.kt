package com.github.izerui.imux.launch

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Freehand 的保温续问器（`src/main/freehand/imux_keepalive.py`）：与 Claude 的 mod 同一套报文、同一套动作。
 * 两段 Python 探针各跑一次：时序探针把报告记下来、定时同步执行，逐种情形看它报了什么、续没续；端到端探针用假的 freehand 模块走一遍
 * 真实挂点（打开会话、一轮、续、写摘要的请求、换接口、压缩、自带保温、退出），再向本机的假入口真发一次请求。
 * 不连 IDE、不调模型。本机没有 Python 时跳过。
 */
class FreehandKeepaliveScriptTest {
    private fun kinds(events: JsonArray): List<String> = events.map { it.asJsonObject }.map { e ->
        e.get("event").asString + (e.get("reason")?.let { ":" + it.asString } ?: "") + (e.get("outcome")?.let { ":" + it.asString } ?: "")
    }

    private val JsonObject.events: JsonArray get() = getAsJsonArray("kinds")
    private fun strings(array: JsonArray): List<String> = array.map { it.asString }

    @Test
    fun `会话出现报到并说接口续不续得了；换会话先报旧会话结束再报新会话`() {
        val sessions = timeline().getAsJsonArray("sessions")
        assertEquals(listOf("hello", "ended:resume", "hello"), kinds(sessions))
        val (first, ended, second) = sessions.map { it.asJsonObject }
        assertEquals("s1", first.get("sessionId").asString)
        assertTrue(first.get("warmable").asBoolean)
        assertEquals("结束报的是旧会话", "s1", ended.get("sessionId").asString)
        assertEquals("s2", second.get("sessionId").asString)
        assertFalse(second.get("warmable").asBoolean)
    }

    @Test
    fun `一轮结束报最后一次请求，按回复的时刻来问，说续就重放并报结果，再按回复排下一次`() {
        val warm = timeline().getAsJsonObject("warm")
        assertEquals(listOf("hello", "turn", "ask", "result:warmed"), strings(warm.events))
        val turn = warm.getAsJsonArray("posted")[1].asJsonObject
        assertEquals("报的是最后一次请求的发出时刻", 900_000L, turn.get("at").asLong)
        assertEquals(100L, turn.get("promptTokens").asLong)
        assertEquals("按回复的 wakeAt 排", 270.0, warm.get("firstDelay").asDouble, 0.0)
        assertEquals("续了一次", 1, warm.get("refreshed").asInt)
        assertEquals("结果报的是续的发出时刻", 1_270_000L, warm.getAsJsonArray("posted")[3].asJsonObject.get("at").asLong)
        assertEquals("按结果的回复排下一次", listOf(270.0), warm.getAsJsonArray("next").map { it.asDouble })
    }

    @Test
    fun `到点时模型正在生成：不续，只报进行中请求的发出时刻；回的时刻已到就等这次请求结束马上再问`() {
        val busy = timeline().getAsJsonObject("busy")
        assertEquals("生成中只报 busy", 0, busy.get("refreshedDuring").asInt)
        val ask = busy.getAsJsonArray("busyAsk")[0].asJsonObject
        assertEquals("报的是进行中请求的发出时刻", 1_000_000L, ask.get("at").asLong)
        assertEquals(listOf("hello", "turn", "ask", "ask", "result:warmed"), strings(busy.getAsJsonArray("after")))
        assertEquals("请求结束后续上", 1, busy.get("refreshedAfter").asInt)
    }

    @Test
    fun `续的请求失败（网关报错等）：如实报 failed、按回复再排，不当成接口不支持`() {
        val failed = timeline().getAsJsonObject("failed")
        assertEquals("报完结果不再报到", listOf("hello", "turn", "ask", "result:failed"), strings(failed.events))
        assertEquals("按结果的回复排下一次", listOf(270.0), failed.getAsJsonArray("next").map { it.asDouble })
    }

    /** 用户看到的：续的那次请求与主对话的前缀一模一样（否则缓存作废、白续），只多一句「只回 ok」、输出上限很小。 */
    @Test
    fun `续的请求：前缀原样不动，末尾加一句只回 ok，输出上限换成 32；不改原请求`() {
        val built = timeline().getAsJsonObject("replyRequest")
        val prompt = built.get("prompt").asString
        val text = built.getAsJsonObject("text")
        assertEquals("文字内容换成块再接上那句", """[{"type":"text","text":"hi"},{"type":"text","text":"$prompt"}]""",
            text.getAsJsonArray("messages")[1].asJsonObject.getAsJsonArray("content").toString())
        assertEquals(32, text.get("max_tokens").asInt)
        assertEquals("思考设置原样", """{"type":"adaptive"}""", text.get("thinking").toString())
        assertEquals("前面的消息原样", """{"role":"user","content":"a","cache_control":"x"}""", text.getAsJsonArray("messages")[0].toString())
        val tool = built.getAsJsonObject("toolResult").getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content")
        assertEquals("工具结果在前、带缓存标记的块原样，那句接在最后", listOf("tool_result", "text"), tool.map { it.asJsonObject.get("type").asString })
        assertEquals("y", tool[0].asJsonObject.get("cache_control").asString)
        val assistant = built.getAsJsonObject("assistantLast").getAsJsonArray("messages")
        assertEquals("最后一条是助手消息时另起一条用户消息", listOf("user", "assistant", "user"), assistant.map { it.asJsonObject.get("role").asString })
        assertTrue("原请求没被改", built.get("untouched").asBoolean)
    }

    @Test
    fun `续上了但读到的缓存不足一半：报 lost`() {
        assertEquals(listOf("hello", "turn", "ask", "result:lost"), strings(timeline().getAsJsonArray("lost")))
    }

    @Test
    fun `换了模型：两轮之间来问前发现、下一次请求前发现，都报 ended(model)，不拿旧请求续`() {
        val idle = timeline().getAsJsonObject("modelIdle")
        assertEquals(listOf("hello", "turn", "ended:model"), strings(idle.events))
        assertEquals(0, idle.get("refreshed").asInt)
        assertEquals(JsonNull.INSTANCE, idle.get("anchor"))
        assertEquals(listOf("hello", "ended:model"), strings(timeline().getAsJsonArray("modelRequest")))
    }

    @Test
    fun `联系不上 imux：30 秒后重发同一份报告，最后一次请求后 1 小时就不再重发`() {
        val unreachable = timeline().getAsJsonObject("unreachable")
        assertEquals(listOf(30.0), unreachable.getAsJsonArray("retry").map { it.asDouble })
        assertEquals(listOf("hello", "turn", "turn"), strings(unreachable.getAsJsonArray("resent")))
        assertEquals(0, unreachable.getAsJsonArray("afterLimit").size())
    }

    @Test
    fun `压缩、换接口、自带保温续了一次、退出：各报各的`() {
        val events = timeline().getAsJsonObject("events")
        assertEquals(listOf("hello", "ended:compact", "ended:model", "hello", "result:warmed", "ended:exit"), strings(events.events))
        assertEquals("压缩后丢掉旧请求，一轮结束也不报", JsonNull.INSTANCE, events.get("anchorAfterCompact"))
        assertFalse("换接口后报到说续不了", events.getAsJsonObject("switchedHello").get("warmable").asBoolean)
        assertEquals("自带保温的结果照它续的时刻报", 123L, events.getAsJsonObject("builtin").get("at").asLong)
        assertEquals("退出最多等一秒", 1.0, events.getAsJsonObject("exit").get("timeout").asDouble, 0.0)
    }

    @Test
    fun `回复解析与结果判断与 Claude 的 mod 相同`() {
        val parse = timeline().getAsJsonArray("parse")
        assertEquals("""{"wakeAt":5,"warm":true}""", parse[0].toString())
        assertEquals("""{"wakeAt":null,"warm":false}""", parse[1].toString())
        listOf(2, 3, 4, 5).forEach { assertEquals("第 $it 条读不出", JsonNull.INSTANCE, parse[it]) }
        assertEquals(listOf("warmed", "lost", "failed"), strings(timeline().getAsJsonArray("outcome")))
    }

    // ---- 端到端：经过包装的挂点

    @Test
    fun `打开会话报到，一轮之后报最后一次请求，到点续的是带缓存标记的那份请求`() {
        val e2e = endToEnd()
        assertEquals(listOf("hello", "turn"), strings(e2e.getAsJsonArray("afterTurn")))
        assertEquals(listOf("hello:", "turn:", "ask:", "result:warmed"), strings(e2e.getAsJsonArray("afterWake")))
        val call = e2e.getAsJsonArray("keepalive")[0].asJsonObject
        val request = call.getAsJsonObject("request")
        val last = request.getAsJsonArray("messages")[0].asJsonObject
        assertTrue("重放的请求带着缓存标记", last.get("marked").asBoolean)
        assertEquals("末尾加了那句只回 ok", "[imux-keepalive]", last.getAsJsonArray("content").last().asJsonObject.get("text").asString.substringBefore(" "))
        assertEquals("输出上限很小", 32, request.get("max_tokens").asInt)
        assertEquals("思考设置原样（一变缓存就作废）", """{"type":"adaptive"}""", request.get("thinking").toString())
        assertEquals("用这个会话的密钥和默认地址，与主对话同一种客户端", "tok", call.get("token").asString)
        assertEquals("https://default", call.get("base").asString)
        assertEquals("最多等 60 秒", 60.0, call.get("timeout").asDouble, 0.0)
        assertTrue("用完关掉客户端", call.get("closed").asBoolean)
        assertFalse("跟踪器不连正式会话，不换掉一轮的取消", call.get("trackerAgentIsSession").asBoolean)
        assertFalse(call.get("trackerHasAbortSetter").asBoolean)
        assertEquals(listOf("20261217-1", "20261217-2"), strings(e2e.getAsJsonArray("sessionIds")))
    }

    @Test
    fun `续的费用不在后台线程记，下一轮开始时由 freehand 的线程记，记完恢复它自带保温的状态`() {
        val e2e = endToEnd()
        assertEquals("续的当时不记", 0, e2e.getAsJsonArray("accountBeforeNextTurn").size())
        val account = e2e.getAsJsonArray("accountAtNextTurn")[0].asJsonObject
        assertTrue(account.get("keepalive").asBoolean)
        assertEquals("按这次续的前缀判断续没续上", 100, account.get("lastCacheTokens").asInt)
        val restored = e2e.getAsJsonObject("restored")
        assertEquals("自带保温留的请求原样留着", """{"builtin":true}""", restored.get("lastWire").toString())
        assertEquals(7, restored.get("lastCacheTokens").asInt)
    }

    @Test
    fun `写摘要的替身对象发的请求不当成主对话的最后一次请求，什么都不报`() {
        assertEquals(0, endToEnd().getAsJsonArray("summaryPosted").size())
    }

    @Test
    fun `经过包装的自带保温、压缩、换接口、换会话、退出都报给 imux`() {
        val e2e = endToEnd()
        assertEquals("result:warmed", kinds(JsonArray().apply { add(e2e.get("builtin")) }).single())
        assertEquals("compact", e2e.getAsJsonObject("compact").get("reason").asString)
        assertEquals(listOf("ended:model", "hello"), kinds(e2e.getAsJsonArray("switch")))
        assertFalse("换成 Chat 接口后续不了", e2e.getAsJsonArray("switch")[1].asJsonObject.get("warmable").asBoolean)
        assertEquals(listOf("ended:resume", "hello"), kinds(e2e.getAsJsonArray("reopen")))
        assertEquals("exit", e2e.getAsJsonObject("exit").get("reason").asString)
    }

    @Test
    fun `真发请求：带通行证和入口要求的两种类型，正文顶层是 imux_keepalive，不走用户设的代理；连不上为 null`() {
        val http = endToEnd().getAsJsonObject("http")
        assertEquals("""{"wakeAt":42,"warm":true}""", http.get("reply").toString())
        val headers = http.getAsJsonObject("seen").getAsJsonObject("headers")
        assertEquals("Bearer secret", headers.get("Authorization").asString)
        assertEquals("application/json, text/event-stream", headers.get("Accept").asString)
        assertEquals("""{"event":"hello"}""", http.getAsJsonObject("seen").getAsJsonObject("body").get("imux_keepalive").toString())
        assertEquals(JsonNull.INSTANCE, endToEnd().get("httpDown"))
    }

    @Test
    fun `imux 给的开关变量名与续问器读的一致`() {
        val script = Files.readString(Path.of("src/main/freehand/imux_keepalive.py"))
        val format = Files.readString(Path.of("src/main/kotlin/com/github/izerui/imux/keepalive/KeepaliveFormat.kt"))
        assertTrue(script.contains("ENABLE_ENV = \"IMUX_FREEHAND_KEEPALIVE\""))
        assertTrue(format.contains("ENABLE_ENV = \"IMUX_FREEHAND_KEEPALIVE\""))
    }

    // ---- 本机这份 freehand：真实挂点（与注入脚本的其他项分开测，互不牵连）

    /**
     * 标签要了保温时，续问器挂到本机这份 freehand 的真实挂点上（Agent 的一轮、请求记录点、换接口、压缩、自带保温，界面打开会话，
     * 各接口的发送），注入状态里这一项为生效。挂点名字变了这一项就记为没生效，这条也会失败。没要求时不装，也不记这一项。
     */
    @Test
    fun `本机的 freehand 要了保温时续问器挂到真实挂点上，开关变量读完就拿掉；没要求时不装也不记`() {
        val freehandPython = Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3")
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(freehandPython))
        val status = Files.createTempDirectory("imux-keepalive-status")
        val probe = """
import json, os
from freehand import ui
from freehand.runtime import agent, providers
wrapped = lambda f: callable(getattr(f, "__wrapped__", None))   # imux_wrap.around 保留原函数的名字，靠 __wrapped__ 认
print(json.dumps({
    "agent": [wrapped(getattr(agent.Agent, n)) for n in ("submit", "sending", "switch_api", "compact_context", "_refresh_cache")],
    "open": wrapped(ui.Interactive.open),
    "send": sorted(n for n, c in providers.PROVIDERS.items() if wrapped(c.send)),
    "flagLeft": "IMUX_FREEHAND_KEEPALIVE" in os.environ,
}))
"""
        fun launch(tab: String, requested: Boolean): JsonObject {
            val process = ProcessBuilder(freehandPython.toString(), "-c", probe).apply {
                environment().apply {
                    put("PYTHONPATH", Path.of("src/main/freehand").toAbsolutePath().toString())
                    put("IMUX_TAB", tab)
                    put("IMUX_FREEHAND_STATUS_DIR", status.toString())
                    if (requested) {
                        put("IMUX_FREEHAND_KEEPALIVE", "1")
                        put("IMUX_SESSION_URL", "http://127.0.0.1:1/mcp")
                        put("IMUX_SESSION_TOKEN", "secret")
                    }
                }
                redirectErrorStream(true)
            }.start()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.exitValue())
            return JsonParser.parseString(output.trim().lines().last()).asJsonObject
        }

        val result = launch("with-keepalive", requested = true)
        val written = JsonParser.parseString(Files.readString(status.resolve("with-keepalive.json"))).asJsonObject
        assertTrue("保温这一项生效", written.get("keepalive")?.asBoolean == true)
        assertEquals("Agent 的五处都包上了", List(5) { true }, result.getAsJsonArray("agent").map { it.asBoolean })
        assertTrue("界面打开会话包上了", result.get("open").asBoolean)
        assertEquals("四种接口的发送都包上了", listOf("anthropic", "copilot", "openai-chat", "openai-responses"), result.getAsJsonArray("send").map { it.asString })
        assertFalse("开关变量读完就拿掉，子进程不会再装", result.get("flagLeft").asBoolean)

        val plain = launch("without-keepalive", requested = false)
        val plainWritten = JsonParser.parseString(Files.readString(status.resolve("without-keepalive.json"))).asJsonObject
        assertFalse("没要求保温（后台调用）时不记这一项", plainWritten.has("keepalive"))
        assertEquals("也一处都不包", List(5) { false }, plain.getAsJsonArray("agent").map { it.asBoolean })
    }

    private companion object {
        private val pythons = listOf(
            Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3").toString(), "python3",
        )

        private val python: String? by lazy {
            pythons.firstOrNull { candidate ->
                runCatching { ProcessBuilder(candidate, "--version").start().waitFor(10, TimeUnit.SECONDS) }.getOrDefault(false)
            }
        }

        private fun run(probe: String): JsonObject {
            val exe = python
            assumeTrue("本机没有 Python，跳过", exe != null)
            val process = ProcessBuilder(exe, "-c", probe).apply {
                environment()["PYTHONPATH"] = Path.of("src/main/freehand").toAbsolutePath().toString()
                redirectErrorStream(true)
            }.start()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(output, 0, process.exitValue())
            return JsonParser.parseString(output.trim().lines().last()).asJsonObject
        }

        private val timelineResult by lazy { run(TIMELINE) }
        private val endToEndResult by lazy { run(END_TO_END) }
        fun timeline(): JsonObject = timelineResult
        fun endToEnd(): JsonObject = endToEndResult
        val TIMELINE = """
import json, sys, types
import imux_keepalive as k

class Harness:
    def __init__(self, reply=None, refresh=None, model="m"):
        self.now = 1_000_000
        self.posted = []
        self.timers = []
        self.reply = reply or (lambda event: {"wakeAt": None, "warm": False})
        self.model = model
        self.refreshed = []
        self._refresh = refresh or (lambda anchor: {"input_tokens": 100, "input_tokens_details": {"cached_tokens": 100}})

    def post(self, event, timeout=None):
        self.posted.append(dict(event, **({"timeout": timeout} if timeout is not None else {})))
        return self.reply(event)

    def refresh(self, anchor):
        self.refreshed.append(anchor)
        return self._refresh(anchor)

    def schedule(self, delay, fn):
        timer = types.SimpleNamespace(delay=delay, fn=fn, cancelled=False)
        timer.cancel = lambda: setattr(timer, "cancelled", True)
        self.timers.append(timer)
        return timer

    def fire(self):
        live = [t for t in self.timers if not t.cancelled]
        timer = live[-1]
        timer.cancelled = True
        self.now += int(timer.delay * 1000)
        timer.fn()
        return timer.delay

    def live(self):
        return [t.delay for t in self.timers if not t.cancelled]

    def warmer(self, refresh=None, model=None):
        return k.Warmer(self.post, refresh or self.refresh, model=model or (lambda: self.model),
                        now_ms=lambda: self.now, schedule=self.schedule, run=lambda fn: fn())

def anchor(at=900_000, prompt=100, model="m"):
    return {"at": at, "promptTokens": prompt, "wire": "{}", "model": model}

def kinds(h):
    return [e["event"] + (":" + e["reason"] if e["event"] == "ended" else "") + (":" + e["outcome"] if e["event"] == "result" else "")
            for e in h.posted]

out = {}

# 会话出现、换会话
h = Harness(); w = h.warmer()
w.opened("s1", True); w.opened("s2", False)
out["sessions"] = h.posted

# 一轮结束 → 到点来问 → 续 → 报结果 → 按回复再排
def turn_reply(event):
    if event["event"] == "turn": return {"wakeAt": h.now + 270_000, "warm": False}
    if event["event"] == "ask": return {"wakeAt": None, "warm": True}
    if event["event"] == "result": return {"wakeAt": h.now + 270_000, "warm": False}
    return {"wakeAt": None, "warm": False}
h = Harness(reply=lambda e: turn_reply(e)); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor()); w.turn_ended()
first = h.fire()
out["warm"] = {"kinds": kinds(h), "posted": h.posted, "firstDelay": first, "refreshed": len(h.refreshed), "next": h.live()}

# 到点时正在生成：报 busy，回的时刻已到 → 等请求结束马上再问
def busy_reply(event):
    if event["event"] == "turn": return {"wakeAt": h.now + 270_000, "warm": False}
    if event["event"] == "ask" and event.get("busy"): return {"wakeAt": h.now - 1, "warm": False}
    if event["event"] == "ask": return {"wakeAt": None, "warm": True}
    return {"wakeAt": None, "warm": False}
h = Harness(reply=lambda e: busy_reply(e)); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor()); w.turn_ended()
running = w.request_started("m")
h.fire()
during = kinds(h); refreshed_during = len(h.refreshed)
w.request_finished(running, None)
out["busy"] = {"during": during, "busyAsk": [e for e in h.posted if e.get("busy")], "refreshedDuring": refreshed_during,
               "after": kinds(h), "refreshedAfter": len(h.refreshed)}

# 续的请求失败（网关报错）
class Rejected(Exception):
    status_code = 400
def reject(anchor_):
    raise Rejected()
h = Harness(reply=lambda e: turn_reply(e), refresh=reject); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor()); w.turn_ended(); h.fire()
out["failed"] = {"kinds": kinds(h), "next": h.live()}

# 续的请求怎么拼
import copy
plain = {"model": "m", "thinking": {"type": "adaptive"}, "max_tokens": 64000,
         "messages": [{"role": "user", "content": "a", "cache_control": "x"}, {"role": "user", "content": "hi"}]}
before = copy.deepcopy(plain)
built = k.reply_request(plain)
tool = {"messages": [{"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t", "content": "r", "cache_control": "y"}]}]}
last_assistant = {"messages": [{"role": "user", "content": "q"}, {"role": "assistant", "content": "a"}]}
out["replyRequest"] = {"prompt": k.PROMPT, "text": built, "toolResult": k.reply_request(tool),
                       "assistantLast": k.reply_request(last_assistant), "untouched": plain == before}

# 续上了但读到的缓存不足一半
h = Harness(reply=lambda e: turn_reply(e), refresh=lambda a: {"input_tokens": 100, "input_tokens_details": {"cached_tokens": 10}}); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor()); w.turn_ended(); h.fire()
out["lost"] = kinds(h)

# 两轮之间换了模型（同一接口）：来问前发现，报 ended(model)，不问不续
h = Harness(reply=lambda e: turn_reply(e)); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor()); w.turn_ended()
h.model = "m2"; h.fire()
out["modelIdle"] = {"kinds": kinds(h), "refreshed": len(h.refreshed), "anchor": w.anchor}
# 下一次请求时发现
h = Harness(); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor())
t = w.request_started("m2")
out["modelRequest"] = kinds(h)

# 联系不上 imux：30 秒后重发同一份报告，直到最后一次请求后 1 小时
h = Harness(reply=lambda e: None); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor(at=h.now)); w.turn_ended()
retry = h.live()
h.fire()
resent = kinds(h)
h.now += 3_600_000
h.fire()
out["unreachable"] = {"retry": retry, "resent": resent, "afterLimit": h.live()}

# 压缩、换接口、自带保温、退出
h = Harness(); w = h.warmer()
w.opened("s", True)
t = w.request_started("m"); w.request_finished(t, anchor())
w.compacted()
compacted_anchor = w.anchor
w.turn_ended()
w.switched(False)
w.builtin_refreshed(123, "warmed")
w.exiting()
out["events"] = {"kinds": kinds(h), "anchorAfterCompact": compacted_anchor, "switchedHello": h.posted[3], "builtin": h.posted[4], "exit": h.posted[-1]}

# 回复解析与结果判断（与 Claude 的 decide.js 一致）
out["parse"] = [k.parse_reply(x) for x in ['{"wakeAt": 5, "warm": true}', '{"wakeAt": null}', '{"warm": true}', '{"wakeAt": "x"}', 'nope', None]]
out["outcome"] = [k.outcome_of(50, 100, True), k.outcome_of(49, 100, True), k.outcome_of(100, 100, False)]

print(json.dumps(out))
"""

        val END_TO_END = """
import json, os, threading, types, http.server
import imux_keepalive as k

class FakeAnthropic:
    name = "anthropic"
    api_base = "https://default"
    def send(self, agent, token, kind):
        agent.sending({"model": "claude", "thinking": {"type": "adaptive"}, "messages": [{"role": "user", "content": "hi"}]}, "messages", [0])
        return {"usage": {"input_tokens": 100}}
    @staticmethod
    def usage(data):
        u = data["usage"]
        return {"input_tokens": u["input_tokens"] + u["cache_read_input_tokens"],
                "input_tokens_details": {"cached_tokens": u["cache_read_input_tokens"], "cache_write_tokens": 0}}

class FakeStream:
    def __init__(self, request): self.request = request
    def __enter__(self): return self
    def __exit__(self, *a): return False
    def __iter__(self): return iter([1, 2])
    def get_final_message(self):
        return types.SimpleNamespace(to_dict=lambda: {"usage": {"input_tokens": 5, "cache_read_input_tokens": 100}})

class FakeClient:
    def __init__(self, token, base, timeout, google):
        self.call = {"token": token, "base": base, "timeout": timeout, "google": google, "closed": False}
        calls["keepalive"].append(self.call)
        self.beta = types.SimpleNamespace(messages=types.SimpleNamespace(stream=self.stream))
    def stream(self, **request):
        self.call["request"] = request
        return FakeStream(request)
    def close(self):
        self.call["closed"] = True

def hook(client, tracker):
    client.call["tracker"] = tracker

class FakeChat:
    name = "openai-chat"
    def send(self, agent, token, kind):
        return {"usage": {"input_tokens": 50}}

class FakeAgent:
    def __init__(self, h):
        self.h = h; self.cfg = {"model": "claude"}; self.provider = FakeAnthropic()
        self.meta = {"cache_keepalives": 0}; self._last_wire = None; self._last_cache_tokens = 7
    def submit(self, text):
        return self.provider.send(self, "tok", "api")
    def sending(self, body, key, cache_points=None):
        pass
    def switch_api(self, model, provider):
        self.provider = FakeChat()
    def compact_context(self, force=False):
        return True
    def _refresh_cache(self, p, deadline):
        self.meta["cache_keepalives"] += 1
        self._last_wire = {"kept": True}
    def credentials(self, force_refresh=False):
        return "tok", "api"
    def account(self, resp, keepalive=False):
        calls["account"].append({"keepalive": keepalive, "lastCacheTokens": self._last_cache_tokens, "usage": resp["usage"]})
        self._last_wire = None
    def save_meta(self):
        calls["saved"] += 1

class Interactive:
    def open(self, session_dir):
        self.agent = FakeAgent(session_dir)

calls = {"keepalive": [], "account": [], "saved": 0}
providers = types.SimpleNamespace(ANTHROPIC="anthropic", PROVIDERS={"anthropic": FakeAnthropic, "openai-chat": FakeChat},
                                  mark_cache_points=lambda msgs, pts: [dict(m, marked=True) for m in msgs],
                                  _SocketTracker=lambda agent: types.SimpleNamespace(agent=agent),
                                  anthropic_client=lambda token, base, timeout=300, google=False: FakeClient(token, base, timeout, google),
                                  _hook_httpx_sockets=hook, response_timeout=lambda agent: 300.0)
posted, timers, exits = [], [], []
clock = [1_000_000]
def reply(event):
    if event["event"] == "turn": return {"wakeAt": clock[0], "warm": False}
    if event["event"] == "ask": return {"wakeAt": None, "warm": True}
    return {"wakeAt": None, "warm": False}
def make_warmer(refresh, model):
    def post(event, timeout=None):
        posted.append(event); return reply(event)
    def schedule(delay, fn):
        t = types.SimpleNamespace(fn=fn, cancel=lambda: None); timers.append(t); return t
    return k.Warmer(post, refresh, model=model, now_ms=lambda: clock[0], schedule=schedule, run=lambda fn: fn())

env = {"IMUX_SESSION_URL": "http://x", "IMUX_SESSION_TOKEN": "t"}
k.install(types.SimpleNamespace(Agent=FakeAgent), providers, types.SimpleNamespace(Interactive=Interactive), environ=env,
          make_warmer=make_warmer, register_exit=exits.append)
out = {}
ui = Interactive()
ui.open("/home/u/.freehand/sessions/20261217-1")
agent = ui.agent
agent.submit("hi")
out["afterTurn"] = [e["event"] for e in posted]
timers[-1].fn()
out["afterWake"] = [e["event"] + ":" + e.get("outcome", "") for e in posted]
out["keepalive"] = [{**{k_: v for k_, v in c.items() if k_ != "tracker"},
                     "trackerAgentIsSession": c["tracker"].agent is agent,
                     "trackerHasAbortSetter": hasattr(c["tracker"].agent, "_set_abort")} for c in calls["keepalive"]]
out["accountBeforeNextTurn"] = list(calls["account"])
agent._last_wire = {"builtin": True}; agent._last_cache_tokens = 7
agent.submit("again")
out["accountAtNextTurn"] = calls["account"]
out["restored"] = {"lastWire": agent._last_wire, "lastCacheTokens": agent._last_cache_tokens}
# 写摘要的替身对象发的请求：不当成主对话的最后一次请求
before = posted[:]
ui_warmer_anchor = None
proxy = types.SimpleNamespace(cfg={"model": "claude"}, sending=agent.sending)
FakeAnthropic().send(proxy, "tok", "api")
out["summaryPosted"] = posted[len(before):]
agent._refresh_cache(None, 0)
out["builtin"] = posted[-1]
agent.compact_context()
out["compact"] = posted[-1]
agent.switch_api("gpt", "openai-chat")
out["switch"] = posted[-2:]
ui.open("/home/u/.freehand/sessions/20261217-2")
out["reopen"] = posted[-2:]
exits[0]()
out["exit"] = posted[-1]
out["sessionIds"] = sorted({e.get("sessionId") for e in posted})

# 真发一次：本地服务记下请求头和正文；设个连不上的代理，确认不走代理
seen = {}
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        seen["headers"] = {k_: self.headers[k_] for k_ in ("Authorization", "Content-Type", "Accept")}
        seen["body"] = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        body = b'{"wakeAt": 42, "warm": true}'
        self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
server = http.server.HTTPServer(("127.0.0.1", 0), H)
threading.Thread(target=server.serve_forever, daemon=True).start()
os.environ["http_proxy"] = os.environ["HTTP_PROXY"] = "http://127.0.0.1:9"
post = k.http_post("http://127.0.0.1:%d/mcp" % server.server_port, "secret")
out["http"] = {"reply": post({"event": "hello"}), "seen": seen}
server.shutdown()
out["httpDown"] = k.http_post("http://127.0.0.1:9/mcp", "secret")({"event": "hello"}, timeout=1)
print(json.dumps(out))
"""
    }
}
