package com.github.izerui.imux.launch

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Freehand 的收件（`src/main/freehand/imux_inbox.py`）：向 imux 取信，照 freehand 处理一次回车的流程（Interactive.handle）交给它。
 * 失败时用户看到的是：消息在 freehand 界面没在等输入时被交进去、和用户按回车撞在一起，或者取走了却没交给 freehand。
 */
class FreehandInboxScriptTest {
    @Test
    fun `界面在等输入时排到界面线程上调 handle；界面没在跑时先等着，跑起来再交`() {
        val result = run(HAND_OVER)
        assertEquals("界面没在跑时一次都没调", 0, result.get("callsBeforeRunning").asInt)
        assertTrue("界面跑起来后交进去了", result.get("delivered").asBoolean)
        assertEquals("交的就是这句话，只交一次", listOf("你好"), result.getAsJsonArray("handled").map { it.asString })
        assertTrue("在界面线程上调的", result.get("onLoopThread").asBoolean)
    }

    @Test
    fun `装的时候包住 Interactive run，界面起来开始取信、结束停下；开关变量读完就拿掉`() {
        val result = run(INSTALL)
        assertTrue("run 开始时开了取信", result.get("started").asBoolean)
        assertTrue("run 结束后取信停下", result.get("stoppedAfterRun").asBoolean)
        assertEquals("run 照常返回原来的结果", 7, result.get("runResult").asInt)
        assertTrue("要了收件", result.get("requested").asBoolean)
        assertFalse("开关变量读完就拿掉", result.get("flagLeft").asBoolean)
        assertTrue("没有会话地址时装不上（照旧粘贴）", result.get("noEndpointRefused").asBoolean)
        assertTrue("freehand 没有 handle 时装不上（照旧粘贴）", result.get("noHandleRefused").asBoolean)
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

        val HAND_OVER = """
import asyncio, json, threading, time
import imux_inbox as inbox

handled, threads = [], []
class App:
    is_running = False
    loop = None
class Prompt:
    app = App()
class Interactive:
    prompt = Prompt()
    def handle(self, text):
        handled.append(text)
        threads.append(threading.get_ident())

ui = Interactive()
loop = asyncio.new_event_loop()
loop_thread = threading.Thread(target=loop.run_forever, daemon=True)
loop_thread.start()
result = {}
def deliver():
    result["delivered"] = inbox.hand_over(ui, "你好", sleep=lambda s: time.sleep(0.01))
worker = threading.Thread(target=deliver)
worker.start()
time.sleep(0.2)
result["callsBeforeRunning"] = len(handled)
Prompt.app.loop = loop
Prompt.app.is_running = True
worker.join(5)
loop.call_soon_threadsafe(loop.stop)
result["handled"] = handled
result["onLoopThread"] = bool(threads) and threads[0] == loop_thread.ident
print(json.dumps(result))
""".trimIndent()

        val INSTALL = """
import json, os, threading, types
import imux_inbox as inbox

class Interactive:
    def run(self):
        return 7
    def handle(self, text):
        pass

stops = []
def start(target):
    started["yes"] = True
started = {}
env = {"IMUX_SESSION_URL": "http://127.0.0.1:1/x", "IMUX_SESSION_TOKEN": "t", inbox.ENABLE_ENV: "1"}
result = {"requested": inbox.requested(env), "flagLeft": inbox.ENABLE_ENV in env}
ui = types.SimpleNamespace(Interactive=Interactive)
original = threading.Event
events = []
class Recording(original):
    def __init__(self):
        super().__init__(); events.append(self)
threading.Event = Recording
inbox.install(ui, environ=env, start=start)
result["runResult"] = Interactive().run()
threading.Event = original
result["started"] = started.get("yes", False)
result["stoppedAfterRun"] = bool(events) and events[-1].is_set()
try:
    inbox.install(types.SimpleNamespace(Interactive=Interactive), environ={}, start=start)
    result["noEndpointRefused"] = False
except Exception:
    result["noEndpointRefused"] = True
class NoHandle:
    def run(self):
        return 1
try:
    inbox.install(types.SimpleNamespace(Interactive=NoHandle), environ=env, start=start)
    result["noHandleRefused"] = False
except Exception:
    result["noHandleRefused"] = True
print(json.dumps(result))
""".trimIndent()
    }
}
