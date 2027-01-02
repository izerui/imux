package com.github.izerui.imux.launch

import com.github.izerui.imux.settings.ToolCallDisplay
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CodexToolDisplayTest {
    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
    private fun CodexToolDisplay.messages(text: String, thread: String = "t") =
        buildList<String> { forward(json(text), text, thread) { add(it) } }
    private fun CodexToolDisplay.receive(text: String, thread: String = "t") = messages(text, thread).lastOrNull()
    private fun connected(
        mode: ToolCallDisplay = ToolCallDisplay.HIDE, client: String = "0.180.0", server: String = "0.180.0",
        preference: () -> ToolCallDisplay = { mode },
    ) = CodexToolDisplay(preference).apply {
        request(json("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"codex-tui","version":"$client"}}}"""))
        receive("""{"id":1,"result":{"userAgent":"codex-tui/$server (test)"}}""")
    }

    private val start = """{"method":"turn/started","params":{"threadId":"t","turn":{"id":"r","items":[]}}}"""
    private val command = """{"type":"commandExecution","command":"echo one","id":"one","exitCode":0,"durationMs":71}"""
    private val failure = """{"type":"mcpToolCall","server":"idea","tool":"build","id":"two","status":"failed","durationMs":1330}"""
    private fun item(value: String, event: String = "started") =
        """{"method":"item/$event","params":{"threadId":"t","turnId":"r","item":$value}}"""

    @Test fun `恢复折叠记录时保留用时与中断状态，缺少用时不补零`() {
        val display = connected(ToolCallDisplay.FOLD)
        val items = """[$command,$failure,{"type":"commandExecution","id":"stop","command":"cancel","status":"interrupted"},{"type":"commandExecution","id":"ok","command":"test","status":"completed"}]"""
        val history = display.receive("""{"id":2,"result":{"thread":{"turns":[{"items":$items}]}}}""")!!
        assertTrue(history.contains("echo one  ✓ 71ms"))
        assertTrue(history.contains("idea.build  ✗ failed · 1.3s"))
        assertTrue(history.contains("cancel  interrupted"))
        assertTrue(history.contains("test  ✓ `"))
        assertEquals("1.3s", toolDuration(1250))
        assertEquals("13s", toolDuration(12500))
        assertEquals("1m 5s", toolDuration(65100))
    }

    @Test fun `旧客户端、旧服务、未知版本和原样模式保留工具事件`() {
        val call = item(command)
        assertEquals(call, connected(client = "0.179.9").receive(call))
        assertEquals(call, connected(server = "0.179.9").receive(call))
        assertEquals(call, connected(client = "unknown").receive(call))
        assertEquals(call, connected(ToolCallDisplay.ORIGINAL).receive(call))
        assertNull(connected(client = "0.181.0").receive(call))
    }

    @Test fun `普通视图折叠逐次保留摘要，切到隐藏后下一轮只留正在更新的行`() {
        var mode = ToolCallDisplay.FOLD
        val display = connected { mode }
        val config = """{"id":2,"result":{"config":{"tui":{"fullscreen_transcript":false,"collapse_turn_details":false,"theme":"my"}}}}"""
        display.request(json("""{"id":2,"method":"config/read"}"""))
        assertEquals(config, display.receive(config))
        display.receive(start)
        assertNull(display.receive(item(command)))
        assertEquals("echo one  …", display.line.value?.text)
        val row = display.receive(item(command, "completed"))!!
        assertTrue(row.contains("echo one  ✓ 71ms"))
        assertFalse(row.contains("commandExecution"))
        assertNull(display.line.value?.text)
        mode = ToolCallDisplay.HIDE
        assertNull(display.receive(item(failure)))
        assertTrue(display.receive(item(failure, "completed"))!!.contains("idea.build  ✗ failed · 1.3s"))
        display.receive(start.replace("started", "completed"))
        display.receive(start)
        for (tool in listOf(command, failure)) {
            assertNull(display.receive(item(tool)))
            assertNull(display.receive(item(tool, "completed")))
        }
        assertEquals("idea.build  ✗ failed · 1.3s", display.line.value?.text)
        display.receive(start.replace("started", "completed"))
        assertNull(display.line.value?.text)
        mode = ToolCallDisplay.ORIGINAL
        display.receive(start)
        assertEquals(item(command), display.receive(item(command)))
    }

    @Test fun `隐藏时进度说明和最终回答在转发前清行，中途仍能显示下一次调用`() {
        val display = connected()
        display.receive(start)
        assertNull(display.receive(item(command)))
        assertEquals("echo one  …", display.line.value?.text)
        display.receive(item(command, "completed"))
        assertEquals("echo one  ✓ 71ms", display.line.value?.text)
        display.receive(item(failure))
        assertEquals("idea.build  …", display.line.value?.text)
        display.receive(item(failure, "completed"))
        display.receive(item(command, "completed"))
        assertEquals("idea.build  ✗ failed · 1.3s", display.line.value?.text)
        fun reply(id: String, phase: String) {
            val message = item("""{"type":"agentMessage","id":"$id","phase":"$phase"}""")
            val sent = mutableListOf<String>()
            display.forward(json(message), message, "t") {
                assertNull(display.line.value)
                sent.add(it)
            }
            assertEquals(listOf(message), sent)
        }
        reply("note", "commentary")
        val progress = """{"method":"item/agentMessage/delta","params":{"threadId":"t","turnId":"r","itemId":"note","delta":"正在检查"}}"""
        assertEquals(progress, display.receive(progress))
        assertNull(display.line.value)
        display.receive(item(command))
        assertEquals("echo one  …", display.line.value?.text)
        reply("answer", "final_answer")
        val delta = """{"method":"item/agentMessage/delta","params":{"threadId":"t","delta":"answer"}}"""
        assertEquals(delta, display.receive(delta))
        display.receive(start.replace("started", "completed"))
        assertNull(display.line.value?.text)
        display.receive(item(command, "completed"))
        assertNull(display.line.value?.text)
    }

    @Test fun `文件变更显示操作和路径，隐藏行与折叠记录不会只剩第一个文件`() {
        val change = """{"type":"fileChange","id":"f","changes":[{"path":"/private/tmp/review.go","kind":{"type":"update"},"diff":"private content"},{"path":"new.go","kind":{"type":"add"}},{"path":"old.go","kind":{"type":"delete"}},{"path":"a.go","kind":{"type":"update","move_path":"b.go"}}],"durationMs":0}"""
        val expected = "Edit /private/tmp/review.go · Write new.go · Delete old.go · Move a.go → b.go"
        val hidden = connected()
        hidden.receive(start)
        hidden.receive(item(change))
        assertEquals("$expected  …", hidden.line.value?.text)
        hidden.receive(item(change, "completed"))
        assertEquals("$expected  ✓ 0ms", hidden.line.value?.text)
        val fold = connected(ToolCallDisplay.FOLD)
        fold.columns = 160
        fold.receive(start)
        fold.receive(item(change))
        val visible = fold.receive(item(change, "completed"))!!
        assertTrue(visible.contains("$expected  ✓ 0ms"))
        assertFalse(visible.contains("private content"))
        val history = fold.receive("""{"id":2,"result":{"thread":{"turns":[{"items":[$change]}]}}}""")!!
        assertTrue(history.contains("$expected  ✓ 0ms"))
    }

    @Test fun `命令保留引号内的空格，图片和搜索显示操作名`() {
        val display = connected()
        display.receive(start)
        display.receive(item(command.replace("echo one", "rg -n 'a  b' src")))
        assertEquals("rg -n 'a  b' src  …", display.line.value?.text)
        display.receive(item("""{"type":"imageView","id":"i","path":"a.png"}"""))
        assertEquals("ViewImage a.png  …", display.line.value?.text)
        display.receive(item("""{"type":"webSearch","id":"w","query":"Kotlin"}"""))
        assertEquals("WebSearch Kotlin  …", display.line.value?.text)
    }

    @Test fun `隐藏活动行和折叠记录显示工具目标，省略无关参数`() {
        val call = """{"type":"mcpToolCall","server":"imux_code","tool":"find_references","id":"a","arguments":{"file":"src/Main.kt","line":12,"symbol":"run","token":"secret"},"durationMs":71}"""
        val expected = """imux_code.find_references file="src/Main.kt" line=12 symbol="run""""
        val hidden = connected()
        hidden.receive(start)
        hidden.receive(item(call))
        assertEquals("$expected  …", hidden.line.value?.text)
        hidden.receive(item(call, "completed"))
        assertEquals("$expected  ✓ 71ms", hidden.line.value?.text)
        val fold = connected(ToolCallDisplay.FOLD)
        fold.columns = 140
        fold.receive(start)
        fold.receive(item(call))
        val row = fold.receive(item(call, "completed"))!!
        assertTrue(json(row)["params"].asJsonObject["item"].asJsonObject["text"].asString.contains("$expected  ✓ 71ms"))
        assertFalse(row.contains("secret"))
        val history = fold.receive("""{"id":4,"result":{"thread":{"turns":[{"items":[$call]}]}}}""")!!
        val turn = json(history)["result"].asJsonObject["thread"].asJsonObject["turns"].asJsonArray[0].asJsonObject
        assertTrue(turn["items"].asJsonArray[0].asJsonObject["text"].asString.contains("$expected  ✓ 71ms"))
        hidden.receive(item("""{"type":"dynamicToolCall","id":"b","tool":"search","arguments":{"q":"one\ntwo"}}"""))
        assertEquals("""search q="one\ntwo"  …""", hidden.line.value?.text)
    }

    @Test fun `进度上报替换后台命令后仍能看到百分比和说明，折叠记录保留同样内容`() {
        val progress = """{"type":"mcpToolCall","id":"p","server":"imux_session","tool":"report_progress","arguments":{"percent":50,"message":"后台命令已启动，等待子代理 Locke 回传统计结果"},"durationMs":8}"""
        val label = "imux_session.report_progress 50% 后台命令已启动，等待子代理 Locke 回传统计结果"
        val hidden = connected()
        hidden.receive(start)
        hidden.receive(item(command))
        hidden.receive(item(progress))
        assertEquals("$label  …", hidden.line.value?.text)
        hidden.receive(item(progress, "completed"))
        hidden.receive(item(command, "completed"))
        val graphics = java.awt.image.BufferedImage(1000, 32, java.awt.image.BufferedImage.TYPE_INT_RGB).createGraphics()
        try {
            assertEquals("$label  ✓ 8ms", hidden.line.value!!.fit(1000, graphics.fontMetrics::stringWidth))
        } finally {
            graphics.dispose()
        }
        val fold = connected(ToolCallDisplay.FOLD)
        fold.columns = 120
        fold.receive(start)
        fold.receive(item(progress))
        assertTrue(fold.receive(item(progress, "completed"))!!.contains("$label  ✓ 8ms"))
        hidden.receive(item(progress.replace("imux_session", "other")))
        assertEquals("other.report_progress  …", hidden.line.value?.text)
    }

    @Test fun `等待单个子代理时保留任务直到等待结束`() {
        val display = connected()
        display.receive(start)
        val spawn = """{"type":"collabAgentToolCall","id":"s","tool":"spawnAgent","prompt":"统计 README 行数","agentsStates":{"child-12345678":{"status":"running"}}}"""
        display.receive(item(spawn))
        display.receive(item(spawn, "completed"))
        val wait = """{"type":"collabAgentToolCall","id":"w","tool":"wait","receiverThreadIds":["child-12345678"],"prompt":null,"durationMs":1200}"""
        display.receive(item(wait))
        assertEquals("wait 12345678 统计 README 行数  …", display.line.value?.text)
        display.receive("""{"method":"turn/completed","params":{"threadId":"child-12345678","turn":{"status":"completed"}}}""")
        display.receive(item(wait, "completed"))
        assertEquals("wait 12345678 统计 README 行数  ✓ 1.2s", display.line.value?.text)
    }

    @Test fun `隐藏行从启动到运行保留任务，等待时显示目标短号`() {
        val display = connected()
        display.receive(start)
        val spawn = """{"type":"collabAgentToolCall","id":"s","tool":"spawnAgent","prompt":"统计 README 行数","agentsStates":{"child-12345678":{"status":"running"}}}"""
        display.receive(item(spawn))
        assertEquals("spawnAgent 统计 README 行数  …", display.line.value?.text)
        display.receive(item(spawn, "completed"))
        assertEquals("spawnAgent 12345678 统计 README 行数  …", display.line.value?.text)
        display.receive(item("""{"type":"collabAgentToolCall","id":"w","tool":"waitAgent","receiverThreadIds":["child-12345678","child-abcdefgh"]}"""))
        assertEquals("waitAgent 12345678, abcdefgh  …", display.line.value?.text)
    }

    @Test fun `子代理活动先到时保留名称并补上任务`() {
        val display = connected()
        display.receive(start)
        val spawn = """{"type":"collabAgentToolCall","id":"s","tool":"spawnAgent","prompt":"检查改动","agentsStates":{"child":{"status":"running"}}}"""
        display.receive(item(spawn))
        display.receive(item("""{"type":"subAgentActivity","agentThreadId":"child","kind":"started","agentPath":"review"}"""))
        display.receive(item(spawn, "completed"))
        assertEquals("spawnAgent review 检查改动  …", display.line.value?.text)
        display.receive(item("""{"type":"mcpToolCall","id":"b","server":"idea","tool":"lint_files","arguments":{"files":["src/Main.kt","test\\Other.kt"]}}"""))
        assertEquals("""idea.lint_files files=["src/Main.kt","test\\Other.kt"]  …""", display.line.value?.text)
    }

    @Test fun `子代理启动请求返回后仍显示运行中，子线程结束才完成`() {
        for (mode in listOf(ToolCallDisplay.FOLD, ToolCallDisplay.HIDE)) {
            val display = connected(mode)
            display.receive(start)
            val spawn = """{"type":"collabAgentToolCall","id":"spawn","tool":"spawnAgent","status":"inProgress"}"""
            display.receive(item(spawn))
            assertEquals("spawnAgent  …", display.line.value?.text)
            display.receive(item("""{"type":"collabAgentToolCall","id":"spawn","tool":"spawnAgent","status":"completed","agentsStates":{"child":{"status":"pendingInit"}}}""", "completed"))
            assertEquals("spawnAgent child  …", display.line.value?.text)
            val finished = """{"method":"turn/completed","params":{"threadId":"child","turn":{"id":"sub","status":"completed"}}}"""
            display.receive(finished.replace("child", "unrelated"))
            assertEquals("spawnAgent child  …", display.line.value?.text)
            display.receive(finished)
            if (mode == ToolCallDisplay.HIDE) assertTrue(display.line.value!!.text.startsWith("spawnAgent child  ✓"))
            else assertNull(display.line.value)
        }
    }

    @Test fun `折叠保留启动后的子代理失败结果，转发原通知，重复结束不再写一次`() {
        val display = connected(ToolCallDisplay.FOLD)
        display.receive(start)
        val spawn = """{"type":"collabAgentToolCall","id":"s","tool":"spawnAgent","status":"completed","agentsStates":{"child":{"status":"running"}}}"""
        display.receive(item(spawn))
        assertTrue(display.receive(item(spawn, "completed"))!!.contains("spawnAgent  ✓"))
        val failed = """{"method":"turn/completed","params":{"threadId":"child","turn":{"id":"sub","status":"failed"}}}"""
        val messages = display.messages(failed)
        assertEquals(2, messages.size)
        val event = json(messages.first())
        assertEquals("item/completed", event["method"].asString)
        val params = event.getAsJsonObject("params")
        assertEquals("t", params["threadId"].asString)
        assertEquals("r", params["turnId"].asString)
        assertTrue(params.getAsJsonObject("item")["text"].asString.contains("spawnAgent child  ✗"))
        assertEquals(failed, messages.last())
        assertNull(display.line.value)
        assertTrue(display.messages(item("""{"type":"subAgentActivity","agentThreadId":"child","kind":"completed"}""", "completed")).isEmpty())
    }

    @Test fun `子代理活动按线程配对，后台命令在回复后完成不重新显示`() {
        val display = connected()
        display.receive(start)
        val child = """{"type":"subAgentActivity","id":"s","kind":"started","agentThreadId":"child","agentPath":"review"}"""
        display.receive(item(child, "completed"))
        assertEquals("spawnAgent review  …", display.line.value?.text)
        val bg = """{"type":"commandExecution","command":"sleep 3","processId":"55","status":"inProgress","id":"bg"}"""
        display.receive(item(bg))
        assertEquals("sleep 3  …", display.line.value?.text)
        display.receive(item(child.replace("started", "completed"), "completed"))
        assertEquals("sleep 3  …", display.line.value?.text)
        display.receive(item(command))
        display.receive("""{"method":"item/commandExecution/terminalInteraction","params":{"threadId":"t","turnId":"r","processId":"55"}}""")
        assertEquals("sleep 3  …", display.line.value?.text)
        display.receive(item("""{"type":"agentMessage","id":"answer","phase":"final_answer"}"""))
        assertNull(display.line.value)
        display.receive(item(bg.replace("inProgress", "completed"), "completed"))
        assertNull(display.line.value)
        display.receive(item(child, "completed"))
        assertNull(display.line.value)
    }

    @Test fun `折叠和隐藏都先为行尾预留空间，按终端格数截短中文命令`() {
        val long = command.replace("echo one", "读".repeat(90)).replace("\"exitCode\":0", "\"exitCode\":2")
        val hidden = connected()
        val folded = connected(ToolCallDisplay.FOLD)
        for (display in listOf(hidden, folded)) {
            display.columns = 42
            display.receive(start)
            display.receive(item(long))
        }
        assertNull(hidden.receive(item(long, "completed")))
        val row = hidden.line.value!!
        // 42 列的 95% 是 39 格，圆点占 2 格，省略号、间隔、状态共 18 格。
        val expected = "读".repeat(9) + "…  ✗ exit 2 · 71ms"
        assertEquals(expected, row.fit(42))
        val visible = folded.receive(item(long, "completed"))!!
        assertEquals("` $expected `", json(visible)["params"].asJsonObject["item"].asJsonObject["text"].asString)
        assertEquals("读".repeat(90) + "  ✗ exit 2 · 71ms", row.fit(220))
        assertEquals("a".repeat(86) + "…  ✓ 1s", CodexToolRow("a".repeat(150), "✓ 1s").fit(100))
    }

    @Test fun `保留审批和未知事件，换线程后清除旧状态`() {
        val display = connected()
        display.receive(start)
        display.receive(item(command))
        val approval = """{"id":3,"method":"item/commandExecution/requestApproval","params":{"threadId":"t"}}"""
        assertEquals(approval, display.receive(approval))
        val unknown = item("""{"type":"newKind"}""")
        assertEquals(unknown, display.receive(unknown))
        assertEquals(item(command), display.receive(item(command), "other"))
        assertNull(display.line.value?.text)
    }

    @Test fun `恢复和翻页隐藏工具，原记录可查失败详情`() {
        val display = connected()
        val items = """[$command,$failure,{"type":"agentMessage","text":"answer"}]"""
        val history = """{"id":2,"result":{"thread":{"turns":[{"items":$items}]}}}"""
        val view = display.receive(history)!!
        assertTrue(view.contains("answer"))
        assertFalse(view.contains("echo one"))
        assertFalse(view.contains("idea"))
        val details = display.details(json(history).getAsJsonObject("result"), display.snapshot("t"))!!
        assertTrue(details.contains("echo one"))
        assertTrue(details.contains("idea.build  ✗ failed · 1.3s"))
        display.request(json("""{"id":3,"method":"thread/items/list"}"""))
        val page = display.receive("""{"id":3,"result":{"data":[{"item":$command}],"nextCursor":"next"}}""")!!
        assertFalse(page.contains("echo one"))
        assertTrue(page.contains("nextCursor"))
    }

    @Test fun `并行时详情列出仍在执行的命令，活动行只显示最后开始的一次`() {
        val display = connected()
        val empty = json("""{"thread":{"turns":[]}}""")
        display.receive(start)
        display.receive(item("""{"type":"commandExecution","id":"one","command":"echo one"}"""))
        display.receive(item("""{"type":"mcpToolCall","id":"two","server":"idea","tool":"build"}"""))
        val details = display.details(empty, display.snapshot("t"))!!
        assertEquals("", display.details(empty, display.snapshot("other")))
        assertTrue(details.contains("echo one  …"))
        assertTrue(details.contains("idea.build  …"))
        assertEquals("idea.build  …", display.line.value?.text)
        display.receive(item(command, "completed"))
        assertFalse(display.details(empty, display.snapshot("t"))!!.contains("echo one"))
        assertEquals("idea.build  …", display.line.value?.text)
        display.receive(start.replace("started", "completed"))
        assertEquals("", display.details(empty, display.snapshot("t")))
    }

    @Test fun `读取期间完成的调用用历史结果替换，前一轮同编号不覆盖本轮`() {
        val display = connected()
        display.receive(start)
        display.receive(item("""{"type":"commandExecution","id":"one","command":"echo one"}"""))
        val snapshot = display.snapshot("t")
        display.receive(item(command, "completed"))
        val history = json("""{"thread":{"turns":[{"id":"r","items":[$command]}]}}""")
        val details = display.details(history, snapshot)!!
        assertTrue(details.contains("echo one  ✓ 71ms"))
        assertFalse(details.contains("echo one  …"))
        val older = json("""{"thread":{"turns":[{"id":"other","items":[$command]}]}}""")
        assertTrue(display.details(older, snapshot)!!.contains("echo one  …"))
    }
}
