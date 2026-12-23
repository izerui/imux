package com.github.izerui.imux.fold

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 在 Node 里加载折叠 mod 的 `fold.js`：每次调用那一行写什么。
 * 钩子本身（读记录、换会话、插话、存断开点、版本、ctrl+o 交回原样）见 ToolFoldHooksTest；这里钉住文字和不碰状态的判断。
 */
class ToolFoldBehaviorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `折叠终端命令、读写改文件、搜索和 MCP 工具，子任务、提问、计划不折`() {
        assertEquals(
            "[true,true,true,true,true,true,true,true,false,false,false]",
            run("""report(["Bash","PowerShell","mcp__idea__search_symbol","Write","Edit","NotebookEdit","Read","Grep","Agent","AskUserQuestion","ExitPlanMode"].map(isFoldable))"""),
        )
    }

    @Test
    fun `成功的命令写命令、✓ 和用时`() {
        assertEquals(
            """{"state":"ok","label":"./gradlew test","mark":"✓","status":"12s"}""",
            run("""report(summarize({ tool: "Bash", input: { command: "./gradlew test" }, isRunning: false, isErrored: false, isInterrupted: false, output: { stdout: "a\nb" } }, 12000))"""),
        )
    }

    @Test
    fun `多行命令接成一行，行间用回车记号隔开，空行和缩进去掉`() {
        assertEquals("\"python3 -c \\\" ⏎ import json ⏎ print(1)\\\"\"", run("""report(labelOf("Bash", { command: "python3 -c \"\n    import json\n\n    print(1)\"" }))"""))
    }

    /**
     * 终端命令那一行写用途说明，命令跟在后面（实际跑了什么照样看得见）；没写说明（可选参数，偶尔缺）或只有空白时写命令本身，
     * 后面不再跟一遍。显示多长由终端宽度定（见 ToolFoldHooksTest），这里不按字数截：几百字的说明和命令都原样交出去，
     * 只有超过 500 个字（远超任何终端宽度）的才截，免得把整段 heredoc 塞进每一次重画。
     */
    @Test
    fun `终端命令有说明时写说明加命令，没有说明或说明为空白时只写命令，不按 80 个字截只按 500 个字兜底，Bash 和 PowerShell 各一组`() {
        val long = "x".repeat(300)
        val huge = "y".repeat(800)
        for (tool in listOf("Bash", "PowerShell")) {
            val line = { input: String -> run("""const l = summarize({ tool: "$tool", input: $input, output: {} }, 10); report([l.label, l.detail ?? null])""") }
            assertEquals(tool, "[\"Run full test suite\",\"./gradlew test -q 2>&1 | tail -15\"]", line("""{ command: "./gradlew test -q 2>&1 | tail -15", description: "  Run full\n test suite " }"""))
            assertEquals(tool, "[\"./gradlew test\",null]", line("""{ command: "./gradlew test" }"""))
            assertEquals(tool, "[\"./gradlew test\",null]", line("""{ command: "./gradlew test", description: "   " }"""))
            // 300 个字：原样交出去
            assertEquals(tool, "[\"$long\",null]", line("""{ command: "$long" }"""))
            assertEquals(tool, "[\"$long\",\"$long\"]", line("""{ command: "$long", description: "$long" }"""))
            // 800 个字：说明和命令各自截到 499 个字加「…」
            assertEquals(tool, "[\"" + "y".repeat(499) + "…\",null]", line("""{ command: "$huge" }"""))
            assertEquals(tool, "[\"" + "y".repeat(499) + "…\",\"" + "y".repeat(499) + "…\"]", line("""{ command: "$huge", description: "$huge" }"""))
        }
    }

    /**
     * Claude 常在命令前写 `cd /工程绝对路径 && `，占掉大半行却什么也没说：进工程目录本身的这一步去掉，进子目录的换成相对路径；
     * 进工程外的目录照原样（不藏命令实际在哪跑）。有说明时去在灰色的命令开头里，没说明时去在这一行本身。
     */
    @Test
    fun `命令开头进工程目录的 cd 去掉，进子目录写相对路径，进工程外照原样，有说明和没说明各一组`() {
        val shown = { cwd: String, command: String ->
            run(
                """
                const input = { command: ${jsString(command)} };
                const plain = summarize({ tool: "Bash", input, output: {} }, 10, undefined, ${jsString(cwd)});
                const noted = summarize({ tool: "Bash", input: { ...input, description: "Do it" }, output: {} }, 10, undefined, ${jsString(cwd)});
                report([plain.label, noted.detail]);
                """,
            )
        }
        val both = { text: String -> "[" + jsString(text) + "," + jsString(text) + "]" }
        assertEquals("&& 连着", both("git status"), shown("/work/app", "cd /work/app && git status"))
        assertEquals("; 连着", both("git status"), shown("/work/app", "cd /work/app; git status"))
        assertEquals("单独一行", both("git status"), shown("/work/app", "cd /work/app\ngit status"))
        assertEquals("带引号和末尾斜杠", both("ls"), shown("/work/my app", "cd \"/work/my app/\" && ls"))
        assertEquals("工程目录末尾带斜杠", both("ls"), shown("/work/app/", "cd /work/app && ls"))
        assertEquals("子目录", both("cd docs/api && ls"), shown("/work/app", "cd /work/app/docs/api && ls"))
        assertEquals("工程外", both("cd /tmp && rm -rf x"), shown("/work/app", "cd /tmp && rm -rf x"))
        assertEquals("同名开头的工程外目录", both("cd /work/app-old && ls"), shown("/work/app", "cd /work/app-old && ls"))
        assertEquals("只有 cd 没有后文", both("cd /work/app"), shown("/work/app", "cd /work/app"))
        assertEquals("不知道工程目录", both("cd /work/app && ls"), shown("", "cd /work/app && ls"))
        assertEquals("Windows 路径", both("git status"), shown("C:\\work\\app", "cd C:\\work\\app; git status"))
        assertEquals("cd 不在开头", both("ls && cd /work/app && ls"), shown("/work/app", "ls && cd /work/app && ls"))
    }

    /** 判断说明放不放得下按终端里的格数算：字母一格，汉字、全角符号、表情两格，组合附加符和零宽记号不占格。 */
    @Test
    fun `显示宽度字母一格，汉字全角表情各两格，零宽记号不占格`() {
        val width = { text: String -> run("""report(displayWidth("$text"))""") }
        assertEquals("字母", "4", width("ls -"))
        assertEquals("汉字", "4", width("清理"))
        assertEquals("全角符号", "2", width("，"))
        assertEquals("表情", "2", width("\uD83D\uDE80"))
        assertEquals("零宽记号", "1", width("e\u0301\u200d"))
    }

    /**
     * 表情在程序里占两个单元：按单元数截会切在它中间，剩下半个字画成乱码。按字数、按字切：
     * 只写命令时、说明加命令时、MCP 参数里，三处各一组；连成一个图形的表情切在中间时，不留连到空处的连接符。
     */
    @Test
    fun `截断按字切不切半个表情，只写命令、说明加命令、MCP 参数三处各一组，组合表情不留连接符`() {
        val emoji = "\uD83D\uDE80" // 🚀
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67" // 👨‍👩‍👧
        val line = { input: String -> run("""const l = summarize({ tool: "Bash", input: $input, output: {} }, 10); report([l.label, l.detail ?? null])""") }
        val rockets = { n: Int -> emoji.repeat(n) }
        // 每个字都是表情：超过 500 个字时截成 499 个表情加「…」，每个表情都完整
        assertEquals("只写命令", "[\"${rockets(499)}…\",null]", line("""{ command: "${rockets(600)}" }"""))
        assertEquals(
            "说明加命令",
            "[\"${rockets(499)}…\",\"${rockets(499)}…\"]",
            line("""{ command: "${rockets(600)}", description: "${rockets(600)}" }"""),
        )
        // MCP 参数每个最多 40 个字
        assertEquals(
            "MCP 参数",
            "\"idea · search q=\\\"${rockets(39)}…\\\"\"",
            run("""report(labelOf("mcp__idea__search", { q: "${rockets(60)}" }, ""))"""),
        )
        // 组合表情占 5 个字（👨、连接符、👩、连接符、👧）：497 个 x 之后，第 499 个字正好是 👨 后面的连接符，它要去掉
        assertEquals(
            "组合表情",
            "[\"${"x".repeat(497)}\uD83D\uDC68…\",null]",
            line("""{ command: "${"x".repeat(497)}$family$family" }"""),
        )
    }

    /** 模型先写命令、再写说明：命令还空着时说明不顶上来（那时整行不画，见「调用的三步」）。 */
    @Test
    fun `命令还空着时不拿说明当这一行`() {
        assertEquals("\"Bash\"", run("""report(labelOf("Bash", { command: "", description: "List files" }))"""))
    }

    @Test
    fun `MCP 工具写服务、工具名和前两个参数`() {
        assertEquals(
            "\"idea · search_symbol q=\\\"Foo\\\" limit=5\"",
            run("""report(labelOf("mcp__idea__search_symbol", { q: "Foo", limit: 5, paths: ["a"] }))"""),
        )
    }

    /** 截图里的 Write：一行写路径和新增几行，改动内容不再铺开。 */
    @Test
    fun `新建文件写相对路径和新增行数，改文件写增删行数，都不写用时`() {
        assertEquals(
            """{"state":"ok","label":"Write src/roman.ts","mark":"✓","status":"+3"}""",
            run("""report(summarize({ tool: "Write", input: { file_path: "/p/src/roman.ts" }, output: { type: "create", content: "a\nb\nc\n", structuredPatch: [] } }, 80, undefined, "/p"))"""),
        )
        assertEquals(
            """{"state":"ok","label":"Edit src/a.ts","mark":"✓","status":"+2 −1"}""",
            run("""report(summarize({ tool: "Edit", input: { file_path: "/p/src/a.ts" }, output: { structuredPatch: [{ lines: [" x", "-y", "+z", "+w"] }] } }, 80, undefined, "/p"))"""),
        )
    }

    @Test
    fun `改文件出错打 ✗ 写失败，出错原因不露出，工程目录外的路径照原样写`() {
        assertEquals(
            """{"state":"failed","label":"Edit /etc/hosts","mark":"✗","status":"failed"}""",
            run("""report(summarize({ tool: "Edit", input: { file_path: "/etc/hosts" }, isErrored: true, output: "String to replace not found in file." }, undefined, undefined, "/p"))"""),
        )
    }

    @Test
    fun `失败的命令打 ✗ 写退出码和用时，输出不露出`() {
        val output = "Error: Exit code 3\n" + (1..12).joinToString("\\n") { "line $it" } + "\\nboom\\n"
        assertEquals(
            """{"state":"failed","label":"make","mark":"✗","status":"exit 3 · 2.5s"}""",
            run("""report(summarize({ tool: "Bash", input: { command: "make" }, isRunning: false, isErrored: true, isInterrupted: false, output: "${output.replace("\n", "\\n")}" }, 2500))"""),
        )
    }

    @Test
    fun `被中断的只写已中断，不打 ✓ ✗`() {
        assertEquals("\"\"", run("""report(summarize({ tool: "Bash", input: { command: "x" }, isInterrupted: true }, 5000).mark)"""))
        assertEquals("\"interrupted\"", run("""report(summarize({ tool: "Bash", input: { command: "x" }, isInterrupted: true }, 5000).status)"""))
    }

    /** 转到后台的命令其实没跑完：不打 ✓、不写用时；跑到超时被转过去的写明超时。两种各断言一次，普通完成的作对照。 */
    @Test
    fun `转到后台和超时转到后台的命令各写各的，不打 ✓ 不写用时`() {
        assertEquals(
            """{"state":"background","label":"npm run dev","mark":"↗","status":"in background"}""",
            run("""report(summarize({ tool: "Bash", input: { command: "npm run dev" }, output: { stdout: "", stderr: "", interrupted: false, backgroundTaskId: "b1" } }, 900))"""),
        )
        assertEquals(
            """{"state":"background","label":"make","mark":"↗","status":"timed out, in background"}""",
            run("""report(summarize({ tool: "Bash", input: { command: "make" }, output: { stdout: "", stderr: "", interrupted: false, backgroundTaskId: "b2", timedOutAfterMs: 120000 } }, 120000))"""),
        )
        assertEquals("\"✓\"", run("""report(summarize({ tool: "Bash", input: { command: "ls" }, output: { stdout: "", stderr: "", interrupted: false } }, 50).mark)"""))
    }

    /** 审查复现过：工程目录只比前缀时，旁边同名开头的目录被写成工程里的（`/work/app-old/key` 显示成「-old/key」）。 */
    @Test
    fun `工程外同名开头的目录照原样写，工程里的写相对路径，Unix 和 Windows 路径各一组`() {
        assertEquals(
            """["Edit /work/app-old/key","Edit src/a.ts","Edit C:\\apple\\x","Edit x"]""",
            run(
                """report([["/work/app-old/key", "/work/app"], ["/work/app/src/a.ts", "/work/app/"], ["C:\\apple\\x", "C:\\app"], ["C:\\app\\x", "C:\\app"]]""" +
                    """.map(([path, cwd]) => summarize({ tool: "Edit", input: { file_path: path }, output: {} }, 1, undefined, cwd).label))""",
            ),
        )
    }

    /** 审查复现过：覆盖一个内容没变的文件显示「✓ +2」，新建空文件显示「+1」。 */
    @Test
    fun `覆盖写说不出改了几行时写用时，新建空文件不算行，新建两行文件写 +2`() {
        assertEquals(
            """["80ms","80ms","+2"]""",
            run(
                """report([{ type: "update", content: "a\nb\n", structuredPatch: [] }, { type: "create", content: "", structuredPatch: [] }, { type: "create", content: "a\nb\n", structuredPatch: [] }]""" +
                    """.map((output) => summarize({ tool: "Write", input: { file_path: "/p/a" }, output }, 80, undefined, "/p").status))""",
            ),
        )
    }

    /** 用户在一轮中途插的话不在记录里（实测），由插件记下；记了的那次调用另起一串，前后两段各自成串。 */
    @Test
    fun `插话后的那次调用另起一串，前面那段自成一串`() {
        val result = run(
            """
            const layout = createRunLayout();
            const call = (id) => ({ role: "assistant", content: [{ type: "tool_use", id, name: "Bash", input: {} }] });
            const back = { role: "user", content: [{ type: "tool_result", tool_use_id: "x" }] };
            const turn = [{ role: "user", content: [{ type: "text", text: "跑一下" }] }, call("a"), back, call("b"), back, call("c")];
            layout.breakBefore("b");
            layout.apply(turn);
            report(["a", "b", "c"].map((id) => layout.lead(id)));
            """.trimIndent(),
        )
        assertEquals("""["first","first","last"]""", result)
    }

    @Test
    fun `用时一律写：不到 1 秒写毫秒，10 秒内留一位小数，过分钟写分秒，没记到的为空`() {
        assertEquals("""["40ms","400ms","3.3s","12s","1m 5s",""]""", run("""report([40, 400, 3300, 12000, 65000, undefined].map(formatDuration))"""))
    }

    /**
     * 一次调用在哪一步：模型还在写参数（命令、路径还空着）、写好了没做完（在等、在跑）、做完了，三步各自断言。
     * 截图里那行只有工具名的「⏺ Bash ✓」就是把「还在写」当成了做完。
     */
    @Test
    fun `调用的三步：还在写、没做完、做完各自认得出`() {
        assertEquals("\"writing\"", run("""report(phaseOf({ tool: "Bash", input: {}, isRunning: false }))"""))
        assertEquals("\"pending\"", run("""report(phaseOf({ tool: "Bash", input: { command: "make" }, isRunning: false }))"""))
        assertEquals("\"pending\"", run("""report(phaseOf({ tool: "Bash", input: { command: "make" }, isRunning: true }))"""))
        assertEquals("\"done\"", run("""report(phaseOf({ tool: "Bash", input: { command: "make" }, isRunning: false, output: { stdout: "" } }))"""))
    }

    @Test
    fun `出错和被中断都算做完，MCP 工具参数为空不算还在写，读写文件没有路径算还在写`() {
        assertEquals("\"done\"", run("""report(phaseOf({ tool: "Bash", input: { command: "x" }, isErrored: true, output: "Error" }))"""))
        assertEquals("\"done\"", run("""report(phaseOf({ tool: "Bash", input: { command: "x" }, isRunning: true, isInterrupted: true }))"""))
        assertEquals("\"pending\"", run("""report(phaseOf({ tool: "mcp__idea__x", input: {}, isRunning: false }))"""))
        assertEquals("\"writing\"", run("""report(phaseOf({ tool: "Write", input: {}, isRunning: false }))"""))
        assertEquals("\"writing\"", run("""report(phaseOf({ tool: "Read", input: {}, isRunning: false }))"""))
        // 读文件已经开始跑、路径还没写完：也先不画（实测那一刻闪过一行只有「Read」的行）。
        assertEquals("\"writing\"", run("""report(phaseOf({ tool: "Read", input: {}, isRunning: true }))"""))
    }

    /** 审查发现：代码导航（LSP）的路径参数叫 filePath，原来认不出，在跑时整行被当成「还在写参数」藏起来，做完只剩「LSP ✓」。 */
    @Test
    fun `代码导航写操作、文件和行号，查符号写名字，在跑时照常显示`() {
        assertEquals(
            """["LSP findReferences src/a.ts:12","LSP workspaceSymbol \"Foo\""]""",
            run(
                """report([{ operation: "findReferences", filePath: "/p/src/a.ts", line: 12, character: 3 }, { operation: "workspaceSymbol", filePath: "/p/x", line: 1, character: 1, query: "Foo" }]""" +
                    """.map((input) => summarize({ tool: "LSP", input, output: {} }, 10, undefined, "/p").label))""",
            ),
        )
        assertEquals("\"pending\"", run("""report(phaseOf({ tool: "LSP", input: { operation: "goToDefinition", filePath: "/p/a.ts", line: 1, character: 1 }, isRunning: true }))"""))
        assertEquals("\"writing\"", run("""report(phaseOf({ tool: "LSP", input: {}, isRunning: false }))"""))
    }

    /** 不认识的工具认不出参数也照常画：只有认识的工具缺了必有的参数才算还在写，不能在跑的时候整行消失。 */
    @Test
    fun `不认识的工具参数写不出来也照常显示，不当成还在写`() {
        assertEquals("\"pending\"", run("""report(phaseOf({ tool: "SomeNewTool", input: { thing: 1 }, isRunning: true }))"""))
    }

    /** 没做完的那一行：行尾「…」，不写用时。 */
    @Test
    fun `没做完的调用行尾写省略号`() {
        assertEquals(
            """{"state":"pending","label":"make","mark":"…","status":""}""",
            run("""report(summarize({ tool: "Bash", input: { command: "make" }, isRunning: true }, undefined))"""),
        )
    }

    /** 截图里那组「Called imux_session」：拆开后每次调用各占一行，各自写什么。 */
    @Test
    fun `各次调用的写法：MCP 写服务和参数，读文件写相对路径，搜索写模式`() {
        assertEquals(
            """["imux_session · report_progress percent=50","Read src/a.ts","Grep \"x\""]""",
            run("""report([["mcp__imux_session__report_progress", { percent: 50 }], ["Read", { file_path: "/p/src/a.ts" }], ["Grep", { pattern: "x" }]].map(([tool, input]) => summarize({ tool, input, output: "ok" }, 10, undefined, "/p").label))"""),
        )
    }

    /**
     * 连线按会话记录算（仿照一次真实会话的记录结构）。每种断开的情形各有一次调用紧跟在它后面，断言那次调用另起一串（圆点开头）；
     * 不断开的两种情形（空的思考块、只回传工具结果的用户消息）断言前后仍在同一串里。
     */
    @Test
    fun `连线：一段话、思考、不折的调用、用户发的话各自断开，空思考和回传工具结果不断开`() {
        val result = run(
            """
            const layout = createRunLayout();
            const use = (id, name = "Bash") => ({ type: "tool_use", id, name, input: {} });
            const results = { role: "user", content: [{ type: "tool_result", tool_use_id: "x" }] };
            layout.apply([
              { role: "user", content: [{ type: "text", text: "<system-reminder>…</system-reminder>" }, { type: "text", text: "写个插件" }] },
              { role: "assistant", content: [{ type: "thinking", thinking: "" }, use("a")] },
              results,
              { role: "assistant", content: [use("b", "Read"), use("c")] },
              results,
              { role: "assistant", content: [{ type: "thinking", thinking: "" }, { type: "thinking", thinking: "换个写法" }, use("d")] },
              results,
              { role: "assistant", content: [{ type: "text", text: "接着补说明。" }, use("e")] },
              results,
              { role: "assistant", content: [use("f", "Agent")] },
              results,
              { role: "assistant", content: [use("g")] },
              { role: "user", content: [{ type: "text", text: "再来一个" }] },
              { role: "assistant", content: [use("h", "mcp__idea__x")] },
            ]);
            report(["a", "b", "c", "d", "e", "f", "g", "h"].map((id) => layout.lead(id) ?? null));
            """.trimIndent(),
        )
        assertEquals("""["first","middle","last","first","first",null,"first","first"]""", result)
    }

    /** 新的调用接上来：原来的最后一行改成中间、返回有变化；同一段记录再读一次没有变化，不再请 Claude Code 重画。 */
    @Test
    fun `新的调用接上来时原来的最后一行改成中间并报告有变化，重读同一段不报告`() {
        val result = run(
            """
            const layout = createRunLayout();
            const call = (id) => ({ role: "assistant", content: [{ type: "tool_use", id, name: "Bash", input: {} }] });
            const back = { role: "user", content: [{ type: "tool_result", tool_use_id: "x" }] };
            const two = [{ role: "user", content: [{ type: "text", text: "跑一下" }] }, call("a"), back, call("b")];
            const three = [...two, back, call("c")];
            const out = [layout.apply(two), layout.lead("b")];
            out.push(layout.apply(three), layout.lead("b"), layout.lead("c"), layout.apply(three));
            report(out);
            """.trimIndent(),
        )
        assertEquals("""[true,"last",true,"middle","last",false]""", result)
    }

    @Test
    fun `imux 给的译文按键替换缺省英文，不是 JSON 或值不是文字时退回英文`() {
        assertEquals("\"退出码 3\"", run("""const t = parseTexts('{"failed":"失败","exitCode":"退出码 {n}"}'); report(summarize({ tool: "Bash", input: { command: "x" }, isErrored: true, output: "Error: Exit code 3" }, undefined, t).status)"""))
        assertEquals("\"失败\"", run("""const t = parseTexts('{"failed":"失败"}'); report(summarize({ tool: "mcp__idea__x", input: {}, isErrored: true, output: "boom" }, undefined, t).status)"""))
        assertEquals("\"failed\"", run("""report(parseTexts("{").failed)"""))
        assertEquals("\"failed\"", run("""report(parseTexts('{"failed":3}').failed)"""))
    }

    private fun run(body: String): String {
        val module = tmp.newFile("fold.mjs").apply { writeText(File(FOLD).readText()) }
        val harness = tmp.newFile("run.mjs").apply {
            writeText(
                "import { createRunLayout, displayWidth, isFoldable, labelOf, phaseOf, summarize, formatDuration, parseTexts } from ${jsString(module.toURI().toString())};\n" +
                    "const report = (value) => console.log(JSON.stringify(value));\n" + body + "\n",
            )
        }
        val process = ProcessBuilder(node(), harness.absolutePath).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "tool-fold-test-output", isDaemon = true) {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
        }
        val finished = process.waitFor(10, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        val text = output.toString().trim()
        assertEquals("node 没有在 10 秒内结束：$text", true, finished)
        assertEquals("node 退出码非 0：$text", 0, process.exitValue())
        tmp.root.listFiles()?.forEach { it.delete() }
        return text
    }

    private fun node(): String = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"

    private fun jsString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    private companion object {
        const val FOLD = "src/main/claude-mods/imux-tool-fold/hooks/fold.js"
    }
}
