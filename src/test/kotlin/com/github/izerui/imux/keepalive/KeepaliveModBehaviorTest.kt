package com.github.izerui.imux.keepalive

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 在 Node 里把随插件打包的保温 mod（register.ts + decide.js）整个跑起来：用一个假的 Claude Code（`$`、钩子、时钟、HTTP、fork），
 * 按方案第 3 节与 4.6 节验证它报什么、什么时候问、什么时候续。每条测试打印 mod 发给 imux 的报告和 fork 的时刻。
 */
class KeepaliveModBehaviorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `报到时带上会话 id；回复没有几点再来问就不排定时`() {
        assertEquals(
            """[{"event":"hello","sessionId":"s1"}]
[]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false });
                await start();
                await advance(600000);
                report(posts); report(forks);
                """,
            ),
        )
    }

    @Test
    fun `一轮结束报最后一次主对话请求的发出时刻和前缀；按回复的时刻来问，问时带上最后一次请求`() {
        assertEquals(
            """2
[{"event":"hello","sessionId":"s1"},{"event":"turn","at":1000,"promptTokens":300,"sessionId":"s1"},{"event":"ask","at":1000,"promptTokens":300,"sessionId":"s1"}]
[271000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : { wakeAt: null, warm: false };
                await start();
                now = 1000; const s = await step(); now = 3000; await s.finish(usage(300));
                await complete();
                await advanceTo(270999); report(posts.length);
                await advanceTo(271000);
                report(posts); report(asks);
                """,
            ),
        )
    }

    @Test
    fun `imux 说续就 fork，读到的缓存够一半报续上，带 fork 发出的时刻；按结果的回复再排`() {
        assertEquals(
            """[{"event":"result","outcome":"warmed","at":271000,"sessionId":"s1"}]
[271000,541000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false }
                  : ev.event === "ask" ? { wakeAt: null, warm: true }
                  : ev.event === "result" ? { wakeAt: ev.at + 270000, warm: false } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 200 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(541000);
                report(posts.filter(p => p.event === "result").slice(0, 1)); report(forks);
                """,
            ),
        )
    }

    @Test
    fun `续的过程中这一轮刚好结束：结果照常报回，之后按这一轮的回复排`() {
        assertEquals(
            """["ask","turn","result"]
[{"event":"result","outcome":"warmed","at":271000,"sessionId":"s1"}]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                let releaseFork; const forkGate = new Promise((r) => { releaseFork = r; });
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                const original = forkResult;
                globalThis.forkHook = forkGate;
                await advanceTo(271000);
                await complete();
                releaseFork(); await flush();
                report(posts.slice(2).map(p => p.event)); report(posts.filter(p => p.event === "result"));
                """,
            ),
        )
    }

    @Test
    fun `fork 读到的缓存不足一半报缓存已丢失，没有回答报失败`() {
        assertEquals(
            """["lost","failed"]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 100 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                await advance(270000);
                forkResult = { isAnswered: false, reason: "api-error" };
                s = await step(); await s.finish(usage(300)); await complete();
                await advance(270000);
                report(posts.filter(p => p.event === "result").map(p => p.outcome));
                """,
            ),
        )
    }

    @Test
    fun `模型正在生成时到点不续，只告诉 imux 正在生成和这次请求的发出时刻，按回复再排`() {
        assertEquals(
            """[{"event":"ask","at":200000,"promptTokens":300,"busy":true,"sessionId":"s1"}]
[]
[470000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false }
                  : ev.event === "ask" && ev.busy ? { wakeAt: 470000, warm: true }
                  : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 200000; s = await step();
                await advanceTo(271000);
                report(posts.filter(p => p.event === "ask")); report(forks);
                await advanceTo(300000); await s.finish(usage(300));
                await advanceTo(470000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `生成超过该续的时刻：回的时刻已过时不空转，等这次请求结束再问`() {
        assertEquals(
            """2
[[2000,true],[2000,true],[2000,false]]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false }
                  : ev.event === "ask" && ev.busy ? { wakeAt: ev.at + 270000, warm: false }
                  : { wakeAt: null, warm: false };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 2000; s = await step();
                await advanceTo(290000);
                report(posts.filter(p => p.event === "ask").length);
                now = 291000; await s.finish(usage(300));
                report(posts.filter(p => p.event === "ask").map(p => [p.at, p.busy === true]));
                """,
            ),
        )
    }

    @Test
    fun `一轮结束时没有请求在进行：被打断的请求即使没收尾，之后到点也照常续`() {
        assertEquals(
            """[271000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                now = 100000; const dropped = await step();
                await complete();
                await advanceTo(271000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `续的回复回来时又开始生成了：这次不续，等这次请求结束再问`() {
        assertEquals(
            """[]
[300000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                let release; globalThis.askGate = new Promise((r) => { release = r; });
                await advanceTo(271000);
                s = await step();
                globalThis.askGate = null; release(); await flush();
                report(forks);
                now = 300000; await s.finish(usage(300));
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `清空对话和到点赶在同一刻：不拿旧请求去问新会话`() {
        assertEquals(
            """[]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : { wakeAt: null, warm: true };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                let release; globalThis.sessionGate = new Promise((r) => { release = r; });
                await advanceTo(271000);
                await end("clear", "s1");
                globalThis.sessionGate = null; release(); await flush();
                report(posts.filter(p => p.event === "ask"));
                """,
            ),
        )
    }

    @Test
    fun `主对话在等工具或子代理（子代理请求进行中）时到点照常续`() {
        assertEquals(
            """[271000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : ev.event === "ask" ? { wakeAt: null, warm: true } : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 100000; s = await step(); await s.finish(usage(300));
                const sub = await step("agent-1");
                await advance(171000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `子代理的请求不改最后一次请求的时刻`() {
        assertEquals(
            """[1000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : { wakeAt: null, warm: false };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300));
                now = 5000; const sub = await step("agent-1"); await sub.finish(usage(999));
                await complete();
                report(posts.filter(p => p.event === "turn").map(p => p.at));
                """,
            ),
        )
    }

    @Test
    fun `联系不上 imux（回复坏掉、请求出错、非 2xx）时每 30 秒重发，最长到最后一次请求后 1 小时`() {
        assertEquals(
            """[[120,1000,3571000],[120,1000,3571000],[120,1000,3571000]]""",
            run(
                """
                const seen = [];
                for (const bad of ["not json", new Error("connection refused"), { status: 500 }]) {
                  const times = [];
                  reply = (ev) => { if (ev.event === "turn") { times.push(now); return bad; } return { wakeAt: null, warm: false }; };
                  now = 0;
                  await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                  await advance(2 * 3600000);
                  seen.push([times.length, times[0], times[times.length - 1]]);
                  await end("prompt_input_exit", "s1");
                }
                report(seen);
                """,
            ),
        )
    }

    @Test
    fun `问的时候联系不上：30 秒后再问，联系上了照常续`() {
        assertEquals(
            """[271000,301000]
[301000]""",
            run(
                """
                let fail = true;
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false }
                  : ev.event === "ask" ? (fail ? (fail = false, new Error("busy ide")) : { wakeAt: null, warm: true })
                  : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(400000);
                report(asks); report(forks);
                """,
            ),
        )
    }

    @Test
    fun `报结果时联系不上：30 秒后重报这次结果，不再多续一次`() {
        assertEquals(
            """[271000]
[[271000,"warmed"],[271000,"warmed"]]""",
            run(
                """
                let fail = true;
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false }
                  : ev.event === "ask" ? { wakeAt: null, warm: true }
                  : ev.event === "result" ? (fail ? (fail = false, { status: 503 }) : { wakeAt: null, warm: false })
                  : { wakeAt: null, warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(400000);
                report(forks); report(posts.filter(p => p.event === "result").map(p => [p.at, p.outcome]));
                """,
            ),
        )
    }

    @Test
    fun `清空、切换会话、退出时报结束并带上结束的会话 id，之后不再问`() {
        assertEquals(
            """[{"event":"ended","reason":"clear","sessionId":"old"},{"event":"ended","reason":"resume","sessionId":"s1"},{"event":"ended","reason":"exit","sessionId":"s1"},{"event":"ended","reason":"exit","sessionId":"s1"}]
[]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : { wakeAt: null, warm: false };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await end("clear", "old"); await end("resume", "s1"); await end("prompt_input_exit", "s1"); await end("other", "s1");
                await advance(600000);
                report(posts.filter(p => p.event === "ended")); report(posts.filter(p => p.event === "ask"));
                """,
            ),
        )
    }

    @Test
    fun `会话结束后旧定时作废：新会话发了请求，到旧时刻也不来问`() {
        assertEquals(
            """[]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: 271000, warm: false } : { wakeAt: null, warm: false };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                await end("clear", "s1");
                now = 2000; s = await step(); await s.finish(usage(300));
                await advanceTo(300000);
                report(asks);
                """,
            ),
        )
    }

    @Test
    fun `真正压缩时报压缩；后台预算摘要、被否决的、子代理的压缩不算`() {
        assertEquals(
            """[{"event":"ended","reason":"compact","sessionId":"s1"}]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false });
                await start();
                await compact({ trigger: "precompute" }, {});
                await compact({ trigger: "auto" }, { skip: "vetoed" });
                await compact({ trigger: "manual", agentId: "a" }, {});
                await compact({ trigger: "manual" }, {});
                report(posts.filter(p => p.event === "ended"));
                """,
            ),
        )
    }

    @Test
    fun `换了模型时报换模型，没换不算`() {
        assertEquals(
            """[{"event":"ended","reason":"model","sessionId":"s1"}]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false });
                await start();
                await modelSwitch("claude-opus-5-5", "claude-opus-5-5");
                await modelSwitch("claude-opus-5-5", "claude-sonnet-5-5");
                report(posts.filter(p => p.event === "ended"));
                """,
            ),
        )
    }

    @Test
    fun `这个进程还没有请求过时一轮结束不报`() {
        assertEquals(
            """[]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false });
                await start(); await complete();
                report(posts.filter(p => p.event === "turn"));
                """,
            ),
        )
    }

    @Test
    fun `新的回复改了时刻时旧定时作废，不会多问`() {
        assertEquals(
            """[300000]""",
            run(
                """
                reply = (ev) => ev.event === "turn" ? { wakeAt: ev.at < 50000 ? 271000 : 300000, warm: false } : { wakeAt: null, warm: false };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 60000; s = await step(); await s.finish(usage(300)); await complete();
                await advance(300000);
                report(asks);
                """,
            ),
        )
    }

    private fun run(body: String): String {
        val dir = tmp.newFolder()
        File(MOD, "hooks/decide.js").copyTo(File(dir, "decide.js"))
        File(MOD, "hooks/register.ts").copyTo(File(dir, "register.mjs"))
        val harness = File(dir, "run.mjs").apply { writeText(HARNESS + "\n(async () => {\n" + body.trimIndent() + "\n})().catch(e => { console.log('ERR ' + e.stack); process.exit(1); });\n") }
        val process = ProcessBuilder(node(), harness.absolutePath).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "keepalive-mod-test-output", isDaemon = true) {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
        }
        val finished = process.waitFor(15, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        val text = output.toString().trim()
        assertEquals("node 没有在 15 秒内结束：$text", true, finished)
        assertEquals("node 退出码非 0：$text", 0, process.exitValue())
        return text
    }

    private fun node(): String = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"

    private companion object {
        const val MOD = "src/main/claude-mods/imux-cache-keepalive"

        /** 假的 Claude Code：钩子注册、`$` 的几样能力、可拨动的时钟。 */
        val HARNESS = """
            import { register } from "./register.mjs";
            globalThis.now = 0;
            globalThis.posts = [];
            globalThis.forks = [];
            globalThis.asks = [];
            globalThis.reply = () => ({ wakeAt: null, warm: false });
            globalThis.forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 0 } };
            const timers = [];
            const handlers = {};
            const ${'$'} = {
              env: { get: async (k) => ({ IMUX_SESSION_URL: "http://127.0.0.1:1/mcp", IMUX_SESSION_TOKEN: "t" })[k] },
              session: { id: async () => { if (globalThis.sessionGate) await globalThis.sessionGate; return "s1"; } },
              clock: {
                now: async () => now,
                after: (ms, fn) => { const t = { at: now + ms, fn, cancelled: false, fired: false }; timers.push(t); return { cancel() { t.cancelled = true; } }; },
              },
              http: {
                fetch: async (url, o) => {
                  const ev = JSON.parse(o.body).imux_keepalive;
                  if (ev.event === "ask" && globalThis.askGate) await globalThis.askGate;
                  posts.push(ev);
                  if (ev.event === "ask") asks.push(now);
                  const r = reply(ev);
                  if (r instanceof Error) throw r;
                  if (r && typeof r.status === "number") return { ok: r.status >= 200 && r.status < 300, status: r.status, text: "" };
                  return { ok: true, status: 200, text: typeof r === "string" ? r : JSON.stringify(r) };
                },
              },
              model: { fork: async () => { forks.push(now); if (globalThis.forkHook) await globalThis.forkHook; return forkResult; } },
            };
            register((name, h) => { handlers[name] = h; });
            globalThis.report = (v) => console.log(JSON.stringify(v));
            globalThis.flush = async () => { for (let i = 0; i < 50; i++) await new Promise((r) => setImmediate(r)); };
            globalThis.advance = async (ms) => {
              const target = now + ms;
              for (;;) {
                const due = timers.filter((t) => !t.cancelled && !t.fired && t.at <= target).sort((a, b) => a.at - b.at)[0];
                if (!due) break;
                now = Math.max(now, due.at); due.fired = true; due.fn(); await flush();
              }
              now = target; await flush();
            };
            globalThis.usage = (n) => ({ usage: { input_tokens: n, cache_read_input_tokens: 0, cache_creation_input_tokens: 0, output_tokens: 5, model: "m" } });
            globalThis.start = async () => { await handlers["session.start"](${'$'}, { cwd: "/w" }, async () => ({ cwd: "/w" })); await flush(); };
            globalThis.step = async (agentId) => {
              let resolve; const gate = new Promise((r) => { resolve = r; });
              async function* next() { return await gate; }
              const it = handlers["turn.step"](${'$'}, { agentId }, next);
              const p = it.next();
              await flush();
              return { finish: async (result) => { resolve(result); await p; await flush(); } };
            };
            globalThis.advanceTo = (t) => advance(t - now);
            globalThis.complete = async () => { await handlers["turn.complete"](${'$'}, { reason: "answer" }, async () => ({ text: "" })); await flush(); };
            globalThis.end = async (reason, sessionId) => { await handlers["session.end"](${'$'}, { reason, sessionId }, async () => ({})); await flush(); };
            globalThis.compact = async (e, result) => { await handlers["session.compact"](${'$'}, e, async () => result); await flush(); };
            globalThis.modelSwitch = async (from, to) => { await handlers["classic.PostModelSwitch"](${'$'}, { from_model: from, to_model: to, source: "command" }, async () => ({})); await flush(); };
        """.trimIndent()
    }
}
