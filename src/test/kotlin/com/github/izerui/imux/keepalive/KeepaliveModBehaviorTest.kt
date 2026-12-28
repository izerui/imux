package com.github.izerui.imux.keepalive

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 在 Node 里把随插件打包的保温 mod（register.ts + decide.js）整个跑起来：用一个假的 Claude Code（`$`、钩子、时钟、HTTP、fork）
 * 和一个假的 imux（按报告回复，回复自动带上报告的编号，和真的一样），验证它报什么状态、什么时候问、什么时候续。
 *
 * 报告用 `brief` 打印成 `[种类, 编号, 会话, 一轮进行中, 最近一轮结束时刻, 作废次数, 作废原因, 最后请求时刻, 前缀, 生成中请求时刻]`；
 * 续的结果每份报告都带，用 `results` 按续的时刻去重后取出。
 */
class KeepaliveModBehaviorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `启动报一份状态：编号从 1 起、当前会话、还没有请求；回复没有几点再来问就不排定时`() {
        assertEquals(
            """[["state",1,"s1",false,null,0,null,null,null,null]]
[]
true""",
            run(
                """
                await start();
                report(posts.map(brief)); report(pendingDelays());
                report(typeof posts[0].instance === "string" && posts[0].instance.length > 0);
                """,
            ),
        )
    }

    @Test
    fun `主对话每次请求做完报一份（一轮进行中、这次请求的发出时刻和前缀），一轮结束再报一份（带上一轮结束的时刻）；子代理的请求不报`() {
        assertEquals(
            """[["state",2,"s1",true,null,0,null,1000,300,null],["state",3,"s1",false,4000,0,null,1000,300,null]]
true""",
            run(
                """
                await start();
                now = 1000; const s = await step(); now = 3000; await s.finish(usage(300));
                now = 4000; const sub = await step("agent-1"); await sub.finish(usage(9000));
                await complete();
                report(posts.slice(1).map(brief));
                report(posts.every((p) => p.instance === posts[0].instance));
                """,
            ),
        )
    }

    @Test
    fun `按回复的时刻来问（带完整状态）；imux 说续就 fork，报续上和 fork 发出的时刻，按结果的回复再排`() {
        assertEquals(
            """[["ask",4,"s1",false,1000,0,null,1000,300,null]]
[["warmed",271000,0]]
[271000,541000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 200 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(271000);
                report(posts.filter((p) => p.kind === "ask").map(brief));
                report(results().map((w) => [w.outcome, w.at, w.lostStreak]));
                await advanceTo(541000);
                report(forks);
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
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 100 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(271000);
                forkResult = { isAnswered: false, reason: "api-error" };
                now = 280000; s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(550000);
                report(results().map((w) => w.outcome));
                """,
            ),
        )
    }

    @Test
    fun `一轮进行中续、模型回复是空的（想接着调工具被拒）：请求读到了缓存就算续上，出错才算失败`() {
        assertEquals(
            """["warmed","failed"]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: false, reason: "empty-reply", usage: { cache_read_input_tokens: 290 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300));
                await advanceTo(271000);
                forkResult = { isAnswered: false, reason: "api-error", status: 529, usage: { cache_read_input_tokens: 0 } };
                await advanceTo(541000);
                report(results().map((w) => w.outcome));
                """,
            ),
        )
    }

    @Test
    fun `模型正在生成时到点：来问带上生成中那次请求的发出时刻、不续；做完后按新报告的回复再续`() {
        assertEquals(
            """[["ask",4,"s1",true,1000,0,null,1000,300,200000]]
[]
[470000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" && ev.busyAt === null ? { wakeAt: null, warm: true }
                  : ev.kind === "ask" ? { wakeAt: ev.busyAt + 270000, warm: false }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 200000; s = await step();
                await advanceTo(271000);
                report(posts.filter((p) => p.kind === "ask").map(brief)); report(forks);
                await advanceTo(300000); await s.finish(usage(300));
                await advanceTo(470000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `生成超过该续的时刻：回的时刻已经到了时不空转，这次请求做完报一份后按回复来问`() {
        assertEquals(
            """2
[[true,2000],[true,2000],[false,null]]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" && ev.busyAt !== null ? { wakeAt: ev.busyAt + 270000, warm: false }
                  : ev.kind === "ask" ? { wakeAt: null, warm: false }
                  : { wakeAt: wakeFor(ev), warm: false };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 2000; s = await step();
                await advanceTo(290000);
                report(posts.filter((p) => p.kind === "ask").length);
                now = 291000; await s.finish(usage(300)); await advance(0);
                report(posts.filter((p) => p.kind === "ask").map((p) => [p.busyAt !== null, p.busyAt]));
                """,
            ),
        )
    }

    @Test
    fun `来问的回复回来时又开始生成了：这次不续；这次请求做完报一份，按它的发出时刻重新排`() {
        assertEquals(
            """[]
[]
[571000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                let release; globalThis.askGate = new Promise((r) => { release = r; });
                await advanceTo(271000);
                now = 301000; s = await step();
                globalThis.askGate = null; release(); await flush();
                report(forks);
                await s.finish(usage(300));
                report(forks);
                await advanceTo(571000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `一轮结束时还没收尾的请求一并收尾：不再算在生成，到点照常续，缓存按它发出的时刻算`() {
        assertEquals(
            """[null,100000]
[370000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300));
                now = 100000; const dropped = await step();
                await complete();
                report([posts[posts.length - 1].busyAt, posts[posts.length - 1].last.at]);
                await advanceTo(271000);
                await advanceTo(370000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `弹出确认时报开始等人的时刻；批准的 Bash 开始执行、别的工具做完、下一次请求、一轮结束清掉，并行的别的工具做完不算；确认原样交下去`() {
        assertEquals(
            """[5000,"passed"]
[5000]
[null]
[7000]
[null]
[9000]
[null]
[11000]
[null]""",
            run(
                """
                const ask = (name, input) => handlers["classic.PermissionRequest"](${'$'}, { tool_name: name, tool_input: input }, async () => "passed");
                const done = (name, input) => handlers["classic.PostToolUse"](${'$'}, { tool_name: name, tool_input: input }, async () => ({}));
                await start(); now = 1000; let s = await step(); await s.finish(usage(300));
                now = 5000; const answer = await ask("Bash", { command: "make", description: "build" }); await flush();
                report([posts[posts.length - 1].askingAt, answer]);
                // 并行的读文件做完了：不是那次确认的工具，仍在等人（不报新的）
                now = 5500; await done("Read", { file_path: "a" }); await flush();
                report([posts[posts.length - 1].askingAt]);
                // 批准了，命令开始执行：这一刻就清掉（不等命令跑完）
                now = 5800; await handlers["tool.run"](${'$'}, { tool: "Bash", command: "make", description: "build", tool_use_id: "t1" }, async () => ({})); await flush();
                report([posts[posts.length - 1].askingAt]);
                // 改文件的确认：做完（参数键名顺序不同也认得出）时清掉
                now = 7000; await ask("Edit", { file_path: "a", old_string: "x", new_string: "y" }); await flush();
                report([posts[posts.length - 1].askingAt]);
                now = 7500; await done("Edit", { new_string: "y", old_string: "x", file_path: "a" }); await flush();
                report([posts[posts.length - 1].askingAt]);
                // 被拒绝的：下一次请求时清掉
                now = 9000; await ask("Bash", { command: "rm z" }); await flush();
                report([posts[posts.length - 1].askingAt]);
                now = 10000; s = await step(); await s.finish(usage(300));
                report([posts[posts.length - 1].askingAt]);
                // 一轮结束时清掉
                now = 11000; await ask("Bash", { command: "rm w" }); await flush();
                report([posts[posts.length - 1].askingAt]);
                await complete();
                report([posts[posts.length - 1].askingAt]);
                """,
            ),
        )
    }

    @Test
    fun `主对话在等工具或子代理（子代理请求进行中）时到点照常续`() {
        assertEquals(
            """[370000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                now = 100000; s = await step(); await s.finish(usage(300));
                const sub = await step("agent-1");
                await advanceTo(370000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `只认对最后一份报告的回复：一轮结束的报告没送到、排了 5 秒后再报，之前那份晚到的回复不覆盖它`() {
        assertEquals(
            """[5000]
[5000]
[[2,true,false],[3,false,true],[4,false,true]]""",
            run(
                """
                let releaseStep; const stepGate = new Promise((r) => { releaseStep = r; });
                reply = async (ev) => {
                  if (ev.seq === 2) { await stepGate; return { wakeAt: ev.last.at + 270000, warm: false }; }
                  if (ev.seq === 3) return "bad";
                  return { wakeAt: null, warm: false };
                };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300));
                await complete();
                report(pendingDelays());
                releaseStep(); await flush();
                report(pendingDelays());
                await advance(5000);
                report(posts.slice(1).map((p) => [p.seq, p.inTurn, p.turnEndAt !== null]));
                """,
            ),
        )
    }

    @Test
    fun `联系不上 imux（回复坏掉、请求出错、非 2xx）：头 3 次每 5 秒、之后每 30 秒报一份当时的状态，连续 1 小时后不再报`() {
        for (bad in listOf("\"bad\"", "new Error(\"down\")", "{ status: 500 }")) {
            assertEquals(
                bad,
                // 0 秒报到，5、10、15 秒快速补报，之后每 30 秒，到第 3585 秒为止：共 1 + 3 + 119 份
                """[5000,5000,5000,30000,30000]
123
[]
true""",
                run(
                    """
                    const at = [];
                    reply = () => { at.push(now); return $bad; };
                    await start();
                    await advance(90000);
                    report(at.slice(1, 6).map((t, i) => t - at[i]));
                    await advance(4000000);
                    report(posts.length); report(pendingDelays());
                    report(posts.every((p, i) => i === 0 || p.seq === posts[i - 1].seq + 1));
                    """,
                ),
            )
        }
    }

    @Test
    fun `联系不上时再报的是当时的状态：期间做完了请求，再报的就带上它；联系上之后照常来问、续`() {
        assertEquals(
            """[[1,null],[2,1000],[3,1000]]
[271000]""",
            run(
                """
                let down = true;
                reply = (ev) => down ? "bad" : ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start();
                now = 1000; const s = await step(); now = 5000; await s.finish(usage(300));
                down = false;
                await advanceTo(35000);
                report(posts.slice(0, 3).map((p) => [p.seq, p.last ? p.last.at : null]));
                await advanceTo(271000);
                report(forks);
                """,
            ),
        )
    }

    @Test
    fun `imux 说续又说压缩：两轮之间压缩、不 fork，报的作废原因是到期压缩；用户自己的压缩仍报压缩`() {
        assertEquals(
            """[271000]
[]
[["state",5,"s1",false,1000,1,"endCompact",null,null,null]]
[]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true, compact: true } : { wakeAt: wakeFor(ev), warm: false };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(271000);
                report(compacts); report(forks);
                report(posts.slice(4).map(brief));
                report(pendingDelays());
                """,
            ),
        )
        assertEquals(
            """[["state",4,"s1",false,1000,1,"compact",null,null,null]]""",
            run(
                """
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await compact({ trigger: "plugin" }, {});
                report(posts.slice(3).map(brief));
                """,
            ),
        )
    }

    @Test
    fun `imux 说压缩但压缩做不成（被否决、一轮进行中拒绝）：保温已到期，也不 fork；只说续不说压缩时照常 fork、不压缩`() {
        fun warmWith(setup: String) = run(
            """
            $setup
            forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
            await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
            await advanceTo(271000);
            report([compacts, forks, results().map((w) => w.outcome)]);
            """,
        )
        val askCompact = """reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true, compact: true } : { wakeAt: wakeFor(ev), warm: false };"""
        assertEquals("被否决", """[[271000],[],[]]""", warmWith("$askCompact compactResult = { skip: true };"))
        assertEquals("被拒绝", """[[271000],[],[]]""", warmWith("""$askCompact compactResult = new Error("turn running");"""))
        assertEquals(
            "只说续",
            """[[],[271000],["warmed"]]""",
            warmWith("""reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true } : { wakeAt: wakeFor(ev), warm: false };"""),
        )
    }

    @Test
    fun `压缩：作废次数加一、原因是压缩、没有请求了；后台预算摘要、被否决的、子代理的压缩不算`() {
        assertEquals(
            """[["state",3,"s1",true,null,1,"compact",null,null,null]]""",
            run(
                """
                await start(); now = 1000; const s = await step(); await s.finish(usage(300));
                await compact({ trigger: "precompute" }, {});
                await compact({ trigger: "auto" }, { skip: true });
                await compact({ trigger: "manual", agentId: "a" }, {});
                await compact({ trigger: "manual" }, {});
                report(posts.slice(2).map(brief));
                """,
            ),
        )
    }

    @Test
    fun `换了模型：作废次数加一、原因是换模型、没有请求了；没换不算`() {
        assertEquals(
            """[["state",3,"s1",true,null,1,"model",null,null,null]]""",
            run(
                """
                await start(); now = 1000; const s = await step(); await s.finish(usage(300));
                await modelSwitch("claude-opus-5-5", "claude-opus-5-5");
                await modelSwitch("claude-opus-5-5", "claude-sonnet-5-5");
                report(posts.slice(2).map(brief));
                """,
            ),
        )
    }

    @Test
    fun `会话结束（清空、切换、退出）：报一份没有会话、没有请求、不在一轮里的状态，之前排的来问作废`() {
        assertEquals(
            """[["state",4,null,false,null,0,null,null,null,null]]
[]
[]""",
            run(
                """
                reply = (ev) => ev.kind === "state" && ev.sessionId ? { wakeAt: wakeFor(ev), warm: false } : { wakeAt: null, warm: true };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await end("clear", "s1");
                report(posts.slice(3).map(brief));
                await advanceTo(271000);
                report(posts.filter((p) => p.kind === "ask")); report(forks);
                """,
            ),
        )
    }

    @Test
    fun `新会话在它的第一次请求时认出来；请求做完前又换了会话，这次请求仍算它发出时的会话`() {
        assertEquals(
            """["s2","s2"]""",
            run(
                """
                await start(); await end("clear", "s1");
                globalThis.currentSession = "s2";
                now = 1000; const s = await step();
                globalThis.currentSession = "s3";
                await s.finish(usage(300));
                report(posts.slice(2).map((p) => p.sessionId).concat([posts[posts.length - 1].sessionId]));
                """,
            ),
        )
    }

    @Test
    fun `没报会话结束就直接换了会话：和会话结束一样清掉旧会话的续的结果与轮次结束，换的时刻记为认出新会话那次请求的发出时刻`() {
        assertEquals(
            """[true,1000]
["s2",null,null,61000,[61000,300]]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true } : { wakeAt: wakeFor(ev), warm: false };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(271000);
                const before = posts[posts.length - 1];
                report([before.warm !== null, before.turnEndAt]);
                globalThis.currentSession = "s2";
                now = 61000 + 271000; s = await step(); await s.finish(usage(300));
                const after = posts[posts.length - 1];
                report([after.sessionId, after.warm, after.turnEndAt, after.sessionAt - 271000, [after.last.at - 271000, after.last.promptTokens]]);
                """,
            ),
        )
    }

    @Test
    fun `请求做完前会话结束了（清空、切换）：这次请求属于旧会话，不记成新会话的最后一次请求；续到一半压缩了，结果也不记`() {
        assertEquals(
            """[null,null]
[]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true } : { wakeAt: wakeFor(ev), warm: false };
                await start(); now = 1000; const s = await step();
                await end("clear", "s1"); globalThis.currentSession = "s2";
                await s.finish(usage(300));
                const after = posts[posts.length - 1];
                report([after.last, after.sessionId]);
                // 续到一半压缩：
                now = 5000; const t = await step(); await t.finish(usage(300)); await complete();
                let releaseFork; globalThis.forkHook = new Promise((r) => { releaseFork = r; });
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await advanceTo(275000);
                await compact({ trigger: "manual" }, {});
                releaseFork(); await flush();
                report(results());
                """,
            ),
        )
    }

    @Test
    fun `续的过程中这一轮刚好结束：一轮结束照常报，续的结果随后照常报，按最后那份的回复排`() {
        assertEquals(
            """["ask","state","state"]
["warmed"]
[270000]""",
            run(
                """
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: true }
                  : { wakeAt: wakeFor(ev), warm: false };
                let releaseFork; globalThis.forkHook = new Promise((r) => { releaseFork = r; });
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                await start(); now = 1000; const s = await step(); await s.finish(usage(300)); await complete();
                await advanceTo(271000);
                await complete();
                releaseFork(); await flush();
                report(posts.slice(3).map((p) => p.kind));
                report(results().map((w) => w.outcome));
                report(pendingDelays());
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
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        val text = output.toString().trim()
        assertEquals("node 没有在 30 秒内结束：$text", true, finished)
        assertEquals("node 退出码非 0：$text", 0, process.exitValue())
        return text
    }

    private fun node(): String = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"

    // ---- 子代理：只在它运行期间续它自己的缓存

    @Test
    fun `子代理卡在一步上：缓存快过期时续它自己的，一直续到它跑完；跑完后不再续`() {
        assertEquals(
            """[["a1",271000],["a1",541000]]
[]
true""",
            run(
                """
                reply = allowAgents; agentList = [running("a1")];
                await start(); now = 1000; const s = await step("a1"); now = 3000; await s.finish(usage(300));
                await advanceTo(600000);
                report(completes);
                agentList = [{ id: "a1", status: "completed" }]; await agentDone("a1");
                completes.length = 0; await advanceTo(4000000);
                report(completes); report(pendingDelays().length === 0);
                """,
            ),
        )
    }

    @Test
    fun `子代理又发了请求：从这次请求重新计时；正在生成时不续`() {
        assertEquals(
            """[]
[["a1",470000]]""",
            run(
                """
                reply = allowAgents; agentList = [running("a1")];
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                now = 200000; s = await step("a1");
                await advanceTo(280000); report(completes);
                await s.finish(usage(300));
                await advanceTo(480000); report(completes);
                """,
            ),
        )
    }

    @Test
    fun `子代理的缓存是 1 小时档：第 54 分钟才续`() {
        assertEquals(
            """[["a1",3241000]]""",
            run(
                """
                reply = allowAgents; agentList = [running("a1", "1h")];
                await start(); now = 1000; const s = await step("a1"); await s.finish(usage(300));
                await advanceTo(3300000); report(completes);
                """,
            ),
        )
    }

    @Test
    fun `几个子代理同时在跑：各按各的请求续，跑完一个只停那一个`() {
        assertEquals(
            """[["a1",271000],["a2",371000],["a2",641000]]""",
            run(
                """
                reply = allowAgents; agentList = [running("a1"), running("a2")];
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                now = 101000; s = await step("a2"); await s.finish(usage(300));
                await advanceTo(400000);
                agentList = [{ id: "a1", status: "completed" }, running("a2")]; await agentDone("a1");
                await advanceTo(700000); report(completes);
                """,
            ),
        )
    }

    @Test
    fun `imux 说不可以就不续；缓存过期前改成可以就续上，过期后不再续、等它下一次请求`() {
        assertEquals(
            """[["a1",281000]]
[["a1",281000]]
[["a1",281000],["a1",1170000]]""",
            run(
                """
                let allowed = false; reply = (ev) => ({ wakeAt: null, warm: false, agents: allowed }); agentList = [running("a1")];
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                await advanceTo(277000); allowed = true; await advanceTo(290000);
                report(completes);
                allowed = false; await advanceTo(600000); allowed = true; await advanceTo(900000);
                report(completes);
                s = await step("a1"); await s.finish(usage(300)); await advanceTo(1171000);
                report(completes);
                """,
            ),
        )
    }

    @Test
    fun `续失败了隔几秒再试，直到缓存过期；连续两次发现缓存已丢失就不再续，等它下一次请求`() {
        assertEquals(
            """[["a1",271000],["a1",276000],["a1",281000],["a1",286000],["a1",291000]]
[["a1",870000],["a1",1140000]]""",
            run(
                """
                reply = allowAgents; agentList = [running("a1")]; completeResult = new Error("no such agent");
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                await advanceTo(600000); report(completes);
                completes.length = 0; completeResult = { isAnswered: true, usage: { cache_read_input_tokens: 10 } };
                s = await step("a1"); await s.finish(usage(300)); await advanceTo(3000000);
                report(completes);
                """,
            ),
        )
    }

    @Test
    fun `有没有子代理在跑写进状态：第一个开始、最后一个跑完时各报一份，不改主对话的最后一次请求`() {
        assertEquals(
            """[[true,1000],[false,1000]]""",
            run(
                """
                agentList = [running("a1"), running("a2")];
                await start(); now = 1000; let s = await step(); await s.finish(usage(300)); await complete();
                posts.length = 0;
                now = 2000; s = await step("a1"); await s.finish(usage(9000)); s = await step("a2"); await s.finish(usage(9000));
                agentList = [running("a2")]; await agentDone("a1");
                agentList = []; await agentDone("a2");
                report(posts.map((p) => [p.agentsRunning, p.last.at]));
                """,
            ),
        )
    }

    @Test
    fun `子代理自己停下等它派出去的子代理：还算在跑，照常续`() {
        assertEquals(
            """[["a1",271000]]
true""",
            run(
                """
                reply = allowAgents; agentList = [running("a1")];
                await start(); now = 1000; const s = await step("a1"); await s.finish(usage(300));
                agentList = [{ ...running("a1"), status: "waiting" }]; await agentDone("a1");
                await advanceTo(272000); report(completes); report(posts.at(-1).agentsRunning);
                """,
            ),
        )
    }

    @Test
    fun `子代理被停掉、没报一轮结束：到点核对出来，不续，报一份没有子代理在跑`() {
        assertEquals(
            """[]
false""",
            run(
                """
                reply = allowAgents; agentList = [running("a1")];
                await start(); now = 1000; const s = await step("a1"); await s.finish(usage(300));
                agentList = [{ id: "a1", status: "killed" }];
                await advanceTo(600000); report(completes); report(posts.at(-1).agentsRunning);
                """,
            ),
        )
    }

    @Test
    fun `名单上没有的（Claude Code 自己的后台请求、工作流里的）、查不到名单时：不续，也不算有子代理在跑`() {
        assertEquals(
            """[]
[false]
[]
[false]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false, agents: true });
                await start(); now = 1000; let s = await step("fork"); await s.finish(usage(300));
                await advanceTo(600000); report(completes); report([...new Set(posts.map((p) => p.agentsRunning))]);
                agentList = new Error("unsupported");
                s = await step("a1"); await s.finish(usage(300));
                await advanceTo(1200000); report(completes); report([...new Set(posts.map((p) => p.agentsRunning))]);
                """,
            ),
        )
    }

    @Test
    fun `子代理弹出的确认：主对话往下走不清掉它；那个子代理往下走、跑完时清掉`() {
        assertEquals(
            """[5000,5000,null,7000,null]""",
            run(
                """
                agentList = [running("a1")]; const seen = [];
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                now = 5000; await askFor("make", "a1"); seen.push(posts.at(-1).askingAt);
                s = await step(); await s.finish(usage(300)); await complete(); seen.push(posts.at(-1).askingAt);
                now = 6000; s = await step("a1"); await s.finish(usage(300)); seen.push(posts.at(-1).askingAt);
                now = 7000; await askFor("make", "a1"); seen.push(posts.at(-1).askingAt);
                agentList = []; await agentDone("a1"); seen.push(posts.at(-1).askingAt);
                report(seen);
                """,
            ),
        )
    }

    @Test
    fun `主对话正在续、还没续完时，子代理来问可不可以：主对话不会再续第二次，续完照常排下一次`() {
        assertEquals(
            """[271000]
[["a1",273000]]
[271000,541000]""",
            run(
                """
                // 像 imux 那样：没收到续的结果时，回的时刻早已过了
                reply = (ev) => ev.kind === "ask" ? { wakeAt: null, warm: now >= wakeFor(ev), agents: ev.agentsRunning }
                  : { wakeAt: wakeFor(ev), warm: false, agents: ev.agentsRunning };
                forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
                agentList = [running("a1")];
                let releaseFork; globalThis.forkHook = new Promise((r) => { releaseFork = r; });
                await start(); now = 1000; let s = await step(); await s.finish(usage(300));
                now = 3000; s = await step("a1"); await s.finish(usage(300));
                await advanceTo(280000);
                report(forks); report(completes);
                releaseFork(); globalThis.forkHook = null; await flush();
                await advanceTo(541000); report(forks);
                """,
            ),
        )
    }

    @Test
    fun `两个子代理同时要确认同一条命令：答了一个，另一个还在等人`() {
        assertEquals(
            """[5000,6000,null]""",
            run(
                """
                agentList = [running("a1"), running("a2")]; const seen = [];
                const approve = async (agentId) => { await handlers["tool.run"](${'$'}, { tool: "Bash", command: "make", agentId }, async () => ({})); await flush(); seen.push(posts.at(-1).askingAt); };
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300)); s = await step("a2"); await s.finish(usage(300));
                now = 5000; await askFor("make", "a1"); now = 6000; await askFor("make", "a2"); seen.push(posts.at(-1).askingAt);
                now = 7000; await approve("a1"); await approve("a2");
                report(seen);
                """,
            ),
        )
    }

    @Test
    fun `没报会话结束就直接换了会话：旧会话的子代理和等人的确认不带过去，也不再续`() {
        assertEquals(
            """["s2",false,null]
[]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false, agents: true }); agentList = [running("a1")];
                await start(); now = 1000; let s = await step("a1"); await s.finish(usage(300));
                now = 2000; await askFor("make", "a1");
                now = 3000; globalThis.currentSession = "s2"; s = await step(); await s.finish(usage(300));
                const p = posts.at(-1); report([p.sessionId, p.agentsRunning, p.askingAt]);
                await advanceTo(600000); report(completes);
                """,
            ),
        )
    }

    @Test
    fun `换会话：旧会话的子代理不再续`() {
        assertEquals(
            """[]""",
            run(
                """
                reply = () => ({ wakeAt: null, warm: false, agents: true }); agentList = [running("a1")];
                await start(); now = 1000; const s = await step("a1"); await s.finish(usage(300));
                await end("clear", "s1"); await advanceTo(600000); report(completes);
                """,
            ),
        )
    }

    private companion object {
        const val MOD = "src/main/claude-mods/imux-cache-keepalive"

        /** 假的 Claude Code：钩子注册、`$` 的几样能力、可拨动的时钟；假的 imux：回复自动带上报告的编号。 */
        val HARNESS = """
            import { register } from "./register.mjs";
            globalThis.now = 0;
            globalThis.posts = [];
            globalThis.forks = [];
            globalThis.reply = () => ({ wakeAt: null, warm: false });
            globalThis.forkResult = { isAnswered: true, usage: { cache_read_input_tokens: 0 } };
            const timers = [];
            const handlers = {};
            const ${'$'} = {
              env: { get: async (k) => ({ IMUX_SESSION_URL: "http://127.0.0.1:1/mcp", IMUX_SESSION_TOKEN: "t" })[k] },
              session: { id: async () => { if (globalThis.sessionGate) await globalThis.sessionGate; return globalThis.currentSession ?? "s1"; } },
              clock: {
                now: async () => now,
                after: (ms, fn) => { const t = { at: now + ms, fn, cancelled: false, fired: false }; timers.push(t); return { cancel() { t.cancelled = true; } }; },
              },
              http: {
                fetch: async (url, o) => {
                  const ev = JSON.parse(o.body).imux_keepalive;
                  if (ev.kind === "ask" && globalThis.askGate) await globalThis.askGate;
                  posts.push(ev);
                  const r = await reply(ev);
                  if (r instanceof Error) throw r;
                  if (r && typeof r.status === "number") return { ok: r.status >= 200 && r.status < 300, status: r.status, text: "" };
                  return { ok: true, status: 200, text: typeof r === "string" ? r : JSON.stringify({ seq: ev.seq, ...r }) };
                },
              },
              model: {
                fork: async () => { forks.push(now); if (globalThis.forkHook) await globalThis.forkHook; return forkResult; },
                complete: async (request) => {
                  completes.push([request.from.agentId, now]);
                  if (globalThis.completeHook) await globalThis.completeHook;
                  if (completeResult instanceof Error) throw completeResult;
                  return completeResult;
                },
              },
              agent: { list: async () => { if (agentList instanceof Error) throw agentList; return agentList; } },
            };
            // 子代理：agentList 是 Claude Code 的名单，completes 记下续了哪个子代理、在几点。
            globalThis.agentList = [];
            globalThis.completes = [];
            globalThis.completeResult = { isAnswered: true, usage: { cache_read_input_tokens: 300 } };
            globalThis.running = (id, ttl) => ({ id, status: "running", lastRequest: { cacheTtl: ttl ?? "5m" } });
            globalThis.agentDone = async (id) => { await handlers["turn.complete"](${'$'}, { agentId: id, reason: "answer" }, async () => ({ text: "" })); await flush(); };
            globalThis.askFor = async (command, agentId) => { await handlers["classic.PermissionRequest"](${'$'}, { tool_name: "Bash", tool_input: { command }, agent_id: agentId }, async () => ({})); await flush(); };
            // 像 imux 那样回：有子代理在跑就可以续它。
            globalThis.allowAgents = (ev) => ({ wakeAt: null, warm: false, agents: ev.agentsRunning });
            // 和真的一样：压缩先过挂在 session.compact 上的钩子（mod 自己的那个也在内），一轮进行中拒绝。
            globalThis.compacts = [];
            globalThis.compactResult = {};
            ${'$'}.session.compact = async () => {
              compacts.push(now);
              if (compactResult instanceof Error) throw compactResult;
              return await handlers["session.compact"](${'$'}, { trigger: "plugin" }, async () => compactResult);
            };
            register((name, matcher, hook) => { handlers[name] = hook ?? matcher; });
            globalThis.report = (v) => console.log(JSON.stringify(v));
            globalThis.brief = (p) => [p.kind, p.seq, p.sessionId, p.inTurn, p.turnEndAt, p.epoch, p.epochReason, p.last ? p.last.at : null, p.last ? p.last.promptTokens : null, p.busyAt];
            // 像 imux 那样排下一次：最后一次请求或续，取晚的，加 4 分 30 秒；没有请求不用再问。
            globalThis.wakeFor = (ev) => ev.last ? Math.max(ev.last.at, ev.warm ? ev.warm.at : 0) + 270000 : null;
            // 续的结果：每份报告都带最近一次，按续的时刻去重。
            globalThis.results = () => { const seen = new Set(); return posts.filter((p) => p.warm && !seen.has(p.warm.at) && seen.add(p.warm.at)).map((p) => p.warm); };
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
            globalThis.pendingDelays = () => timers.filter((t) => !t.cancelled && !t.fired).map((t) => t.at - now);
            globalThis.end = async (reason, sessionId) => { await handlers["session.end"](${'$'}, { reason, sessionId }, async () => ({})); await flush(); };
            globalThis.compact = async (e, result) => { await handlers["session.compact"](${'$'}, e, async () => result); await flush(); };
            globalThis.modelSwitch = async (from, to) => { await handlers["classic.PostModelSwitch"](${'$'}, { from_model: from, to_model: to, source: "command" }, async () => ({})); await flush(); };
        """.trimIndent()
    }
}
