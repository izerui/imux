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
    private val JsonObject.events: JsonArray get() = getAsJsonArray("kinds")
    private fun strings(array: JsonArray): List<String> = array.map { it.asString }

    @Test
    fun `打开会话报一份状态：会话、接口续不续得了、还没有请求；换会话再报一份，编号接着往下`() {
        assertEquals(
            """[["state",1,"s1",true,false,null,0,null,null,null,null],["state",2,"s2",false,false,null,0,null,null,null,null]]""",
            timeline().getAsJsonArray("sessions").toString(),
        )
    }

    @Test
    fun `一次请求做完、一轮结束各报一份状态；按回复的时刻来问，说续就重放并报结果，再按回复排下一次`() {
        val warm = timeline().getAsJsonObject("warm")
        assertEquals("续的结果报在下一份状态里", listOf("state", "state", "state", "ask", "state:warmed"), strings(warm.events))
        assertEquals(
            "请求做完：一轮进行中、这次请求的发出时刻和前缀；一轮结束：不在进行、带上结束的时刻",
            """[["state",2,"s",true,true,null,0,null,900000,100,null],["state",3,"s",true,false,1000000,0,null,900000,100,null]]""",
            warm.getAsJsonArray("states").toString(),
        )
        assertEquals("按回复的 wakeAt 排", 170.0, warm.get("firstDelay").asDouble, 0.0)
        assertEquals("续了一次", 1, warm.get("refreshed").asInt)
        assertEquals("结果报的是续的发出时刻", 1_170_000L, warm.get("resultAt").asLong)
        assertEquals("按结果的回复排下一次", listOf(270.0), warm.getAsJsonArray("next").map { it.asDouble })
    }

    @Test
    fun `后台线程排着队时换了会话、发了新请求：每份报告仍是挂点上那一刻的状态，旧会话的不会带上新会话的请求`() {
        assertEquals(
            """[[1,"A",null],[2,"A",120000],[3,"A",120000],[4,"B",null],[5,"B",3000]]""",
            timeline().getAsJsonArray("queued").toString(),
        )
    }

    @Test
    fun `到点时模型正在生成：来问带上生成中那次请求的发出时刻、不续；回的时刻已到不空转，请求做完报一份后按回复再问`() {
        val busy = timeline().getAsJsonObject("busy")
        assertEquals("生成中不续", 0, busy.get("refreshedDuring").asInt)
        assertEquals("报的是进行中请求的发出时刻", 1_000_000L, busy.get("busyAt").asLong)
        assertEquals("回的时刻已到时不排定时", 0, busy.get("liveDuring").asInt)
        assertEquals(listOf("state", "state", "state", "ask", "state", "ask", "state:warmed"), strings(busy.getAsJsonArray("after")))
        assertEquals("请求做完后续上", 1, busy.get("refreshedAfter").asInt)
    }

    @Test
    fun `续的请求失败（网关报错等）：如实报 failed、按回复再排，不当成接口不支持`() {
        val failed = timeline().getAsJsonObject("failed")
        assertEquals(listOf("state", "state", "state", "ask", "state:failed"), strings(failed.events))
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
        assertEquals(listOf("state", "state", "state", "ask", "state:lost"), strings(timeline().getAsJsonArray("lost")))
    }

    @Test
    fun `换了模型：两轮之间来问前发现、下一次请求前发现，都报缓存作废（换模型）、没有请求，不拿旧请求续`() {
        val idle = timeline().getAsJsonObject("modelIdle")
        assertEquals(listOf("state", "state", "state", "state"), strings(idle.events))
        assertEquals("""["state",4,"s",true,false,1000000,1,"model",null,null,null]""", idle.get("last").toString())
        assertEquals(0, idle.get("refreshed").asInt)
        assertEquals("""["state",3,"s",true,true,null,1,"model",null,null,1000000]""", timeline().get("modelRequest").toString())
    }

    @Test
    fun `联系不上 imux：5 秒后再报一份当时的状态（编号新），连续 1 小时后不再报`() {
        val unreachable = timeline().getAsJsonObject("unreachable")
        assertEquals("头几次每 5 秒补报", listOf(5.0), unreachable.getAsJsonArray("retry").map { it.asDouble })
        assertEquals("再报的是新编号的状态", listOf(1, 2), unreachable.getAsJsonArray("seqs").map { it.asInt })
        assertEquals(0, unreachable.getAsJsonArray("afterLimit").size())
    }

    @Test
    fun `自带保温续了一次、压缩、一轮结束、换接口、退出：各报一份当时的状态`() {
        val events = timeline().getAsJsonObject("events")
        assertEquals(
            listOf(
                """["state",3,"s",true,true,null,0,null,900000,100,null]""",
                """["state",4,"s",true,true,null,1,"compact",null,null,null]""",
                """["state",5,"s",true,false,1000000,1,"compact",null,null,null]""",
                """["state",6,"s",false,false,1000000,2,"model",null,null,null]""",
                """["state",7,null,false,false,null,2,"model",null,null,null]""",
            ),
            events.getAsJsonArray("briefs").map { it.toString() },
        )
        assertEquals("自带保温的结果照它续的时刻记进状态", """{"at":950000,"outcome":"warmed","lostStreak":0}""", events.get("builtin").toString())
        assertEquals("压缩后续的结果清掉", JsonNull.INSTANCE, events.get("afterCompact"))
        assertEquals("退出直接报、最多等一秒", 1.0, events.getAsJsonObject("exit").get("timeout").asDouble, 0.0)
    }

    @Test
    fun `回复解析与结果判断与 Claude 的 mod 相同`() {
        val parse = timeline().getAsJsonArray("parse")
        assertEquals("""{"seq":3,"wakeAt":5,"warm":true,"compact":false}""", parse[0].toString())
        assertEquals("""{"seq":null,"wakeAt":null,"warm":false,"compact":false}""", parse[1].toString())
        listOf(2, 3, 4, 5).forEach { assertEquals("第 $it 条读不出", JsonNull.INSTANCE, parse[it]) }
        assertEquals("说续又说压缩才压缩", """{"seq":4,"wakeAt":null,"warm":true,"compact":true}""", parse[6].toString())
        assertEquals("不续时说压缩按不压缩", """{"seq":4,"wakeAt":null,"warm":false,"compact":false}""", parse[7].toString())
        assertEquals(listOf("warmed", "lost", "failed"), strings(timeline().getAsJsonArray("outcome")))
    }

    // ---- 端到端：经过包装的挂点

    @Test
    fun `打开会话、一次请求、一轮结束各报一份状态，到点续的是带缓存标记的那份请求`() {
        val e2e = endToEnd()
        assertEquals(listOf("state", "state", "state"), strings(e2e.getAsJsonArray("afterTurn")))
        assertEquals("续的结果报在下一份状态里", listOf("state:", "state:", "state:", "ask:", "state:warmed"), strings(e2e.getAsJsonArray("afterWake")))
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
    fun `保温到期 imux 说压缩：调压缩、不续，压缩生效后报到期压缩、不再来问`() {
        val r = timeline().getAsJsonObject("endCompact")
        assertEquals("压缩一次", 1, r.get("compacts").asInt)
        assertEquals("不续", 0, r.get("refreshed").asInt)
        assertEquals("""["state",5,"s",true,false,1000000,1,"endCompact",null,null,null]""", r.getAsJsonArray("last").toString())
        assertEquals("压缩后没有可续的缓存，不再排定时", 0, r.getAsJsonArray("next").size())
    }

    @Test
    fun `imux 说压缩但一轮在进行、或没装压缩：都不压也不续`() {
        val inTurn = timeline().getAsJsonObject("endCompactInTurn")
        assertEquals("一轮进行中不压", 0, inTurn.get("compacts").asInt)
        assertEquals("一轮进行中也不续", 0, inTurn.get("refreshed").asInt)
        val missing = timeline().getAsJsonObject("endCompactMissing")
        assertEquals("没装压缩不续", 0, missing.get("refreshed").asInt)
        assertEquals("只来问、没有续的结果", listOf("state", "state", "state", "ask"), strings(missing.getAsJsonArray("kinds")))
    }

    @Test
    fun `到期压缩走 freehand 的会话锁：拿到锁先清取消标记再强制压缩并报给 imux；会话被占着时不压`() {
        val e2e = endToEnd()
        val done = e2e.getAsJsonObject("endCompact")
        assertTrue("压缩生效", done.get("result").asBoolean)
        assertEquals("强制压缩（不看阈值）", "[true]", done.getAsJsonArray("forced").toString())
        assertEquals("拿了会话锁", 1, done.get("locked").asInt)
        assertEquals("清了取消标记", 1, done.get("reset").asInt)
        assertTrue("经包装报给 imux", done.get("reported").asBoolean)
        val busy = e2e.getAsJsonObject("endCompactBusy")
        assertFalse("会话被占着时返回没压", busy.get("result").asBoolean)
        assertEquals("没调压缩", "[]", busy.getAsJsonArray("forced").toString())
        assertEquals("锁没拿到", 1, busy.get("locked").asInt)
    }

    @Test
    fun `写摘要的替身对象发的请求读不到主对话的缓存，不交给续问器、不报状态`() {
        val e2e = endToEnd()
        assertEquals(0, e2e.getAsJsonArray("summaryPosted").size())
    }

    @Test
    fun `经过包装的自带保温、压缩、换接口、换会话、退出都报给 imux`() {
        val e2e = endToEnd()
        assertEquals("自带保温续上了，记进状态", "warmed", e2e.getAsJsonObject("builtin").getAsJsonObject("warm").get("outcome").asString)
        assertEquals("compact", e2e.getAsJsonObject("compact").get("epochReason").asString)
        val switch = e2e.getAsJsonObject("switch")
        assertEquals("model", switch.get("epochReason").asString)
        assertFalse("换成 Chat 接口后续不了", switch.get("warmable").asBoolean)
        assertEquals("20261217-2", e2e.getAsJsonObject("reopen").get("sessionId").asString)
        assertEquals(JsonNull.INSTANCE, e2e.getAsJsonObject("reopen").get("last"))
        assertEquals("退出报会话结束", JsonNull.INSTANCE, e2e.getAsJsonObject("exit").get("sessionId"))
    }

    @Test
    fun `真发请求：带通行证和入口要求的两种类型，正文顶层是 imux_keepalive，不走用户设的代理；连不上为 null`() {
        val http = endToEnd().getAsJsonObject("http")
        assertEquals("""{"seq":1,"wakeAt":42,"warm":true,"compact":false}""", http.get("reply").toString())
        val headers = http.getAsJsonObject("seen").getAsJsonObject("headers")
        assertEquals("Bearer secret", headers.get("Authorization").asString)
        assertEquals("application/json, text/event-stream", headers.get("Accept").asString)
        assertEquals("""{"seq":1,"kind":"state"}""", http.getAsJsonObject("seen").getAsJsonObject("body").get("imux_keepalive").toString())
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
        r = self.reply(event)
        return None if r is None else dict({"seq": event["seq"]}, **r)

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

    def warmer(self, refresh=None, model=None, run=None):
        return k.Warmer(self.post, refresh or self.refresh, model=model or (lambda: self.model),
                        now_ms=lambda: self.now, schedule=self.schedule, run=run or (lambda fn: fn()), instance="i")

def anchor(at=900_000, prompt=100, model="m"):
    return {"at": at, "promptTokens": prompt, "wire": "{}", "model": model}

def kinds(h):
    # 报告的种类；带着新的续的结果（和上一份比续的时刻变了）时后面写上结果
    out, before = [], None
    for e in h.posted:
        warm = e.get("warm")
        out.append(e["kind"] + (":" + warm["outcome"] if warm and (before is None or warm["at"] != before["at"]) else ""))
        before = warm
    return out

def brief(e):
    last = e.get("last")
    return [e["kind"], e["seq"], e["sessionId"], e["warmable"], e["inTurn"], e["turnEndAt"], e["epoch"], e["epochReason"],
            last["at"] if last else None, last["promptTokens"] if last else None, e["busyAt"]]

# 像 imux 那样回：有请求就排到它之后 4 分 30 秒；来问说续；续的结果排到续之后 4 分 30 秒
def imux(event):
    if event["kind"] == "ask" and event["busyAt"] is None: return {"wakeAt": None, "warm": True}
    last, warm = event.get("last"), event.get("warm")
    return {"wakeAt": max(last["at"], warm["at"] if warm else 0) + 270_000 if last else None, "warm": False}

def one_turn(w, at=900_000):
    w.opened("s", True); w.turn_started()
    t = w.request_started("m"); w.request_finished(t, anchor(at=at)); w.turn_ended()

out = {}

# 打开会话、换会话
h = Harness(); w = h.warmer()
w.opened("s1", True); w.opened("s2", False)
out["sessions"] = [brief(e) for e in h.posted]

# 一次请求、一轮结束 → 到点来问 → 续 → 报结果 → 按回复再排
h = Harness(reply=imux); w = h.warmer()
one_turn(w)
first = h.fire()
out["warm"] = {"kinds": kinds(h), "states": [brief(e) for e in h.posted[1:3]], "firstDelay": first, "refreshed": len(h.refreshed),
               "resultAt": h.posted[-1]["warm"]["at"], "next": h.live()}

# 后台线程排着队时换了会话、发了新请求
h = Harness(); queued = []
w = h.warmer(run=queued.append)
w.opened("A", True); w.turn_started()
t = w.request_started("m"); w.request_finished(t, anchor(at=900_000, prompt=120_000)); w.turn_ended()
w.opened("B", True)
t = w.request_started("m"); w.request_finished(t, anchor(at=950_000, prompt=3_000))
for fn in queued: fn()
out["queued"] = [[e["seq"], e["sessionId"], (e.get("last") or {}).get("promptTokens")] for e in h.posted]

# 到点时正在生成：来问带 busyAt；回的时刻已到 → 不排定时；请求做完报一份 → 按回复再问 → 续
def busy_reply(event):
    if event["kind"] == "ask" and event["busyAt"] is not None: return {"wakeAt": h.now - 1, "warm": False}
    return imux(event)
h = Harness(reply=busy_reply); w = h.warmer()
one_turn(w)
running = w.request_started("m")
h.fire()
busy_at = h.posted[-1]["busyAt"]; refreshed_during = len(h.refreshed); live_during = len(h.live())
w.request_finished(running, None)
h.fire()
out["busy"] = {"busyAt": busy_at, "refreshedDuring": refreshed_during, "liveDuring": live_during,
               "after": kinds(h), "refreshedAfter": len(h.refreshed)}

# 续的请求失败（网关报错）
class Rejected(Exception):
    status_code = 400
def reject(anchor_):
    raise Rejected()
h = Harness(reply=imux, refresh=reject); w = h.warmer()
one_turn(w); h.fire()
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
h = Harness(reply=imux, refresh=lambda a: {"input_tokens": 100, "input_tokens_details": {"cached_tokens": 10}}); w = h.warmer()
one_turn(w); h.fire()
out["lost"] = kinds(h)

# 两轮之间换了模型（同一接口）：来问前发现，报缓存作废，不问不续
h = Harness(reply=imux); w = h.warmer()
one_turn(w)
h.model = "m2"; h.fire()
out["modelIdle"] = {"kinds": kinds(h), "last": brief(h.posted[-1]), "refreshed": len(h.refreshed)}
# 下一次请求时发现
h = Harness(); w = h.warmer()
w.opened("s", True); w.turn_started()
t = w.request_started("m"); w.request_finished(t, anchor())
t = w.request_started("m2")
out["modelRequest"] = brief(h.posted[-1])

# 联系不上 imux：5 秒后再报一份当时的状态（头 3 次，之后每 30 秒），连续 1 小时后不再报
h = Harness(reply=lambda e: None); w = h.warmer()
w.opened("s", True)
retry = h.live()
h.fire()
seqs = [e["seq"] for e in h.posted]
h.now += 3_600_000
h.fire()
out["unreachable"] = {"retry": retry, "seqs": seqs, "afterLimit": h.live()}

# 压缩、一轮结束、换接口、自带保温、退出
h = Harness(); w = h.warmer()
w.opened("s", True); w.turn_started()
t = w.request_started("m"); w.request_finished(t, anchor())
w.builtin_refreshed(950_000, "warmed")
w.compacted()
w.turn_ended()
w.switched(False)
w.exiting()
out["events"] = {"briefs": [brief(e) for e in h.posted[2:]], "builtin": h.posted[2]["warm"], "afterCompact": h.posted[3]["warm"],
                 "exit": h.posted[-1]}

# 回复解析与结果判断（与 Claude 的 decide.js 一致）
out["parse"] = [k.parse_reply(x) for x in ['{"seq": 3, "wakeAt": 5, "warm": true}', '{"wakeAt": null}', '{"warm": true}', '{"wakeAt": "x"}', 'nope', None,
                                           '{"seq": 4, "wakeAt": null, "warm": true, "compact": true}', '{"seq": 4, "wakeAt": null, "warm": false, "compact": true}']]
out["outcome"] = [k.outcome_of(50, 100, True), k.outcome_of(49, 100, True), k.outcome_of(100, 100, False)]

# 保温到期、imux 说压缩：调压缩、不续，压缩生效报 endCompact；一轮进行中不压也不续；没装压缩时也不续
def at_end(event):
    if event["kind"] == "ask": return {"wakeAt": None, "warm": True, "compact": True}
    return imux(event)
h = Harness(reply=at_end); w = h.warmer(); compacts = []
def compactor():
    compacts.append(h.now); w.compacted(); return True
w.compactor = compactor
one_turn(w); h.fire()
out["endCompact"] = {"compacts": len(compacts), "refreshed": len(h.refreshed), "last": brief(h.posted[-1]), "next": h.live()}
h = Harness(reply=at_end); w = h.warmer(); in_turn = []
w.compactor = lambda: in_turn.append(1) or True
one_turn(w); w.turn_started(); h.fire()
out["endCompactInTurn"] = {"compacts": len(in_turn), "refreshed": len(h.refreshed)}
h = Harness(reply=at_end); w = h.warmer()
one_turn(w); h.fire()
out["endCompactMissing"] = {"refreshed": len(h.refreshed), "kinds": kinds(h)}

print(json.dumps(out))
"""

        val END_TO_END = """
import contextlib, json, os, threading, types, http.server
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
    busy = False
    def compact_context(self, force=False):
        calls["forced"].append(force)
        return True
    @contextlib.contextmanager
    def _session_lock(self):
        if self.busy:
            raise RuntimeError("session busy")
        calls["locked"] += 1
        yield
    def reset_cancel(self):
        calls["reset"] += 1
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

calls = {"keepalive": [], "account": [], "saved": 0, "forced": [], "locked": 0, "reset": 0}
providers = types.SimpleNamespace(ANTHROPIC="anthropic", PROVIDERS={"anthropic": FakeAnthropic, "openai-chat": FakeChat},
                                  mark_cache_points=lambda msgs, pts: [dict(m, marked=True) for m in msgs],
                                  _SocketTracker=lambda agent: types.SimpleNamespace(agent=agent),
                                  anthropic_client=lambda token, base, timeout=300, google=False: FakeClient(token, base, timeout, google),
                                  _hook_httpx_sockets=hook, response_timeout=lambda agent: 300.0)
posted, timers, exits = [], [], []
clock = [1_000_000]
def reply(event):
    if event["kind"] == "state" and event["turnEndAt"] and event["last"] and not event["warm"]: return {"wakeAt": clock[0], "warm": False}
    if event["kind"] == "ask": return {"wakeAt": None, "warm": True}
    return {"wakeAt": None, "warm": False}
def make_warmer(refresh, model):
    def post(event, timeout=None):
        posted.append(event); return dict({"seq": event["seq"]}, **reply(event))
    def schedule(delay, fn):
        t = types.SimpleNamespace(fn=fn, cancel=lambda: None); timers.append(t); return t
    return k.Warmer(post, refresh, model=model, now_ms=lambda: clock[0], schedule=schedule, run=lambda fn: fn())

env = {"IMUX_SESSION_URL": "http://x", "IMUX_SESSION_TOKEN": "t"}
installed = k.install(types.SimpleNamespace(Agent=FakeAgent), providers, types.SimpleNamespace(Interactive=Interactive), environ=env,
          make_warmer=make_warmer, register_exit=exits.append)
out = {}
ui = Interactive()
ui.open("/home/u/.freehand/sessions/20261217-1")
agent = ui.agent
agent.submit("hi")
out["afterTurn"] = [e["kind"] for e in posted]
timers[-1].fn()
out["afterWake"] = [e["kind"] + ":" + (e["warm"]["outcome"] if e.get("warm") else "") for e in posted]
out["keepalive"] = [{**{k_: v for k_, v in c.items() if k_ != "tracker"},
                     "trackerAgentIsSession": c["tracker"].agent is agent,
                     "trackerHasAbortSetter": hasattr(c["tracker"].agent, "_set_abort")} for c in calls["keepalive"]]
out["accountBeforeNextTurn"] = list(calls["account"])
agent._last_wire = {"builtin": True}; agent._last_cache_tokens = 7
agent.submit("again")
out["accountAtNextTurn"] = calls["account"]
out["restored"] = {"lastWire": agent._last_wire, "lastCacheTokens": agent._last_cache_tokens}
# 写摘要的替身对象发的请求：不交给续问器
before = posted[:]
ui_warmer_anchor = None
proxy = types.SimpleNamespace(cfg={"model": "claude"}, sending=agent.sending)
FakeAnthropic().send(proxy, "tok", "api")
out["summaryPosted"] = posted[len(before):]
agent._refresh_cache(None, 0)
out["builtin"] = posted[-1]
agent.compact_context()
out["compact"] = posted[-1]
# 到期压缩：拿会话锁、清掉取消标记、强制压缩，经包装报给 imux；会话被占着（一轮在进行）时不压
forced_before, posted_before = len(calls["forced"]), len(posted)
done = installed.compactor()
out["endCompact"] = {"result": done, "forced": calls["forced"][forced_before:], "locked": calls["locked"], "reset": calls["reset"],
                     "reported": len(posted) > posted_before}
agent.busy = True
out["endCompactBusy"] = {"result": installed.compactor(), "forced": calls["forced"][forced_before + 1:], "locked": calls["locked"]}
agent.busy = False
agent.switch_api("gpt", "openai-chat")
out["switch"] = posted[-1]
ui.open("/home/u/.freehand/sessions/20261217-2")
out["reopen"] = posted[-1]
exits[0]()
out["exit"] = posted[-1]
out["sessionIds"] = sorted({e.get("sessionId") for e in posted if e.get("sessionId")})

# 真发一次：本地服务记下请求头和正文；设个连不上的代理，确认不走代理
seen = {}
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        seen["headers"] = {k_: self.headers[k_] for k_ in ("Authorization", "Content-Type", "Accept")}
        seen["body"] = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        body = b'{"seq": 1, "wakeAt": 42, "warm": true}'
        self.send_response(200); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self, *a): pass
server = http.server.HTTPServer(("127.0.0.1", 0), H)
threading.Thread(target=server.serve_forever, daemon=True).start()
os.environ["http_proxy"] = os.environ["HTTP_PROXY"] = "http://127.0.0.1:9"
post = k.http_post("http://127.0.0.1:%d/mcp" % server.server_port, "secret")
out["http"] = {"reply": post({"seq": 1, "kind": "state"}), "seen": seen}
server.shutdown()
out["httpDown"] = k.http_post("http://127.0.0.1:9/mcp", "secret")({"seq": 1, "kind": "state"}, timeout=1)
print(json.dumps(out))
"""
    }
}
