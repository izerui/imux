package com.github.izerui.imux.terminal

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 在 Node 里把随插件打包的 Claude Code 收件 mod（`claude-mods/imux-inbox/hooks/register.ts`）跑起来：用一个假的 Claude Code
 * （`$`、钩子）和一个假的 imux（按顺序回取信结果），看它取到的信是不是一条条交给了 `$.prompt.submit`，什么时候不取信。
 * 失败时用户看到的是：消息被 mod 取走了却没进会话，或者旧版本里 mod 取走消息交不出去。
 */
class InboxModBehaviorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun `Pi 以 steer 提交，收到对应用户消息才确认成功`() {
        val script = File(tmp.root, "pi.mjs")
        File("src/main/js/pi-imux-mcp.js").copyTo(script)
        val process = ProcessBuilder(node(), "--input-type=module", "-e", """
            import setup from "./pi.mjs";
            const calls = [];
            const handlers = {};
            const results = [];
            globalThis.fetch = async (url, options) => {
              const request = JSON.parse(options.body).imux_inbox;
              if (request.id) results.push(request.status);
              if (results.length === 2) {
                console.log(JSON.stringify([calls,results]));
                return {ok:true,json:async()=>({stop:true})};
              }
              return {ok:true,json:async()=>({id:String(results.length+1),text:results.length?"busy":"review"})};
            };
            setup({registerMcpServer(){},on(name,fn){handlers[name]=fn;},sendUserMessage(text, opts){
              calls.push([text,opts.deliverAs]);
              const emit = value => handlers.message_start?.({message:{role:"user",content:[{type:"text",text:value}]}});
              // Pi 的 void 接口在压缩期间也正常返回，但不会产生对应的用户消息。
              queueMicrotask(() => emit(text === "review" ? text : "unrelated"));
            }});
        """.trimIndent()).directory(tmp.root).redirectErrorStream(true).apply {
            environment()["IMUX_SESSION_TOKEN"] = "test"
            environment()["IMUX_SESSION_URL"] = "http://127.0.0.1:1/test"
        }.start()
        assertEquals(true, process.waitFor(15, TimeUnit.SECONDS))
        assertEquals("""[[["review","steer"],["busy","steer"]],["accepted","unknown"]]""", process.inputStream.bufferedReader().readText().trim())
    }

    @Test
    fun `取到的信按先后一条条作为独立消息提交，不加外框、正忙时并入这一轮；imux 叫停就不再来`() {
        assertEquals(
            """[{"text":"一","asUser":true,"wait":false},{"text":"二","asUser":true,"wait":false},{"text":"三","asUser":true,"wait":false}]
5
{"imux_inbox":{}}
{"imux_inbox":{"id":"1","status":"accepted"}}
Bearer t""",
            run(
                """
                replies = [{ id:"1",text:"一" }, { id:"2",text:"二" }, {}, { id:"3",text:"三" }, { stop: true }];
                await start(); await settle();
                report(submits); report(polls.length); report(polls[0].body); report(polls[1].body); report(polls[0].auth);
                """,
            ),
        )
    }

    @Test
    fun `低于实测版本的 Claude Code 不取信`() {
        assertEquals(
            "0\n0",
            run(
                """
                version = "2.1.351"; replies = [{ messages: ["一"] }, { stop: true }];
                await start(); await settle();
                report(polls.length); report(submits.length);
                """,
            ),
        )
    }

    @Test
    fun `联系不上时过一会儿再来，连上后照常提交`() {
        assertEquals(
            "[3000]\n[\"一\"]",
            run(
                """
                replies = [new Error("down"), { id:"1",text:"一" }, { stop: true }];
                await start(); await settle();
                report(sleeps); report(submits.map((s) => s.text));
                """,
            ),
        )
    }

    @Test
    fun `换会话时 session start 再来也只开一个取信循环`() {
        assertEquals(
            "3",
            run(
                """
                replies = [{}, {}, { stop: true }];
                await start(); await start(); await settle();
                report(polls.length);
                """,
            ),
        )
    }

    private fun run(body: String): String {
        val dir = tmp.newFolder()
        File(MOD, "hooks/register.ts").copyTo(File(dir, "register.mjs"))
        val harness = File(dir, "run.mjs").apply {
            writeText(HARNESS + "\n(async () => {\n" + body.trimIndent() + "\n})().catch(e => { console.log('ERR ' + e.stack); process.exit(1); });\n")
        }
        val process = ProcessBuilder(node(), harness.absolutePath).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "inbox-mod-test-output", isDaemon = true) {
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

    private companion object {
        const val MOD = "src/main/claude-mods/imux-inbox"

        /** 假的 Claude Code 与假的 imux：取信按 `replies` 依次回，回完了一律叫停。 */
        val HARNESS = """
            import { register } from "./register.mjs";
            globalThis.version = "2.1.352";
            globalThis.replies = [];
            globalThis.polls = [];
            globalThis.submits = [];
            globalThis.sleeps = [];
            const handlers = {};
            const ${'$'} = {
              env: { get: async (k) => ({ IMUX_SESSION_URL: "http://127.0.0.1:1/mcp", IMUX_SESSION_TOKEN: "t" })[k] },
              session: { version: async () => ({ version }) },
              clock: { sleep: async (ms) => { sleeps.push(ms); } },
              prompt: { submit: async (args) => { submits.push(args); return { text: args.text }; } },
              http: {
                fetch: async (url, o) => {
                  polls.push({ body: o.body, auth: o.headers.Authorization });
                  const r = replies.length ? replies.shift() : { stop: true };
                  if (r instanceof Error) throw r;
                  return { ok: true, status: 200, text: JSON.stringify(r) };
                },
              },
            };
            register((event, fn) => { handlers[event] = fn; });
            globalThis.start = () => handlers["session.start"](${'$'}, {}, async () => ({}));
            globalThis.settle = async () => { for (let i = 0; i < 50; i++) await new Promise((r) => setTimeout(r, 1)); };
            globalThis.report = (v) => console.log(typeof v === "string" ? v : JSON.stringify(v));
        """.trimIndent()
    }
}
