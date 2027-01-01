package com.github.izerui.imux.launch

import com.github.izerui.imux.settings.ToolCallDisplay
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class CodexToolDisplayTest {
    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
    private fun CodexToolDisplay.receive(text: String, thread: String = "t") = render(json(text), text, thread)
    private fun connected(
        mode: ToolCallDisplay = ToolCallDisplay.HIDE, client: String = "0.180.0", server: String = "0.180.0",
    ) = CodexToolDisplay(mode).apply {
        request(json("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"codex-tui","version":"$client"}}}"""))
        receive("""{"id":1,"result":{"userAgent":"codex-tui/$server (test)"}}""")
    }

    private val start = """{"method":"turn/started","params":{"threadId":"t","turn":{"id":"r","items":[]}}}"""
    private val command = """{"type":"commandExecution","command":"echo one","id":"one","exitCode":0,"durationMs":71}"""
    private val failure = """{"type":"mcpToolCall","server":"idea","tool":"build","id":"two","status":"failed","durationMs":1330}"""
    private fun item(value: String, event: String = "started") =
        """{"method":"item/$event","params":{"threadId":"t","turnId":"r","item":$value}}"""

    @Test fun `旧客户端、旧服务、未知版本和原样模式保留工具事件`() {
        val call = item(command)
        assertEquals(call, connected(client = "0.179.9").receive(call))
        assertEquals(call, connected(server = "0.179.9").receive(call))
        assertEquals(call, connected(client = "unknown").receive(call))
        assertEquals(call, connected(ToolCallDisplay.ORIGINAL).receive(call))
        assertNull(connected(client = "0.181.0").receive(call))
    }

    @Test fun `折叠只改本标签收到的终端选项，保留工具事件和个人设置`() {
        val display = connected(ToolCallDisplay.FOLD)
        val config = """{"id":2,"result":{"config":{"tui":{"fullscreen_transcript":false,"collapse_turn_details":false,"theme":"my"}}}}"""
        display.request(json("""{"id":2,"method":"config/read"}"""))
        val tui = json(display.receive(config)!!)["result"].asJsonObject["config"].asJsonObject["tui"].asJsonObject
        assertTrue(display.useFullscreen)
        assertTrue(tui["fullscreen_transcript"].asBoolean)
        assertTrue(tui["collapse_turn_details"].asBoolean)
        assertEquals("my", tui["theme"].asString)
        assertEquals(item(command), display.receive(item(command)))
        assertEquals(config, display.receive(config))
    }

    @Test fun `后来的工具替换前一个，旧调用结束不抢行，回答结束才清空`() {
        val display = connected()
        display.receive(start)
        assertNull(display.receive(item(command)))
        assertEquals("… echo one", display.line.value)
        display.receive(item(command, "completed"))
        assertEquals("✓ 71ms echo one", display.line.value)
        display.receive(item(failure))
        assertEquals("… idea.build", display.line.value)
        display.receive(item(failure, "completed"))
        display.receive(item(command, "completed"))
        val answer = """{"method":"item/agentMessage/delta","params":{"threadId":"t","delta":"answer"}}"""
        assertEquals(answer, display.receive(answer))
        assertEquals("✗ 1.3s idea.build", display.line.value)
        display.receive(start.replace("started", "completed"))
        assertNull(display.line.value)
        display.receive(item(command, "completed"))
        assertNull(display.line.value)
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
        assertNull(display.line.value)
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
        assertTrue(details.contains("✗ 1.3s idea.build"))
        display.request(json("""{"id":3,"method":"thread/items/list"}"""))
        val page = display.receive("""{"id":3,"result":{"data":[{"item":$command}],"nextCursor":"next"}}""")!!
        assertFalse(page.contains("echo one"))
        assertTrue(page.contains("nextCursor"))
    }

    @Test fun `并行时详情列出仍在执行的命令，底部只显示最后开始的一次`() {
        val display = connected()
        val empty = json("""{"thread":{"turns":[]}}""")
        display.receive(start)
        display.receive(item("""{"type":"commandExecution","id":"one","command":"echo one"}"""))
        display.receive(item("""{"type":"mcpToolCall","id":"two","server":"idea","tool":"build"}"""))
        val details = display.details(empty, display.snapshot("t"))!!
        assertEquals("", display.details(empty, display.snapshot("other")))
        assertTrue(details.contains("… echo one"))
        assertTrue(details.contains("… idea.build"))
        assertEquals("… idea.build", display.line.value)
        display.receive(item(command, "completed"))
        assertFalse(display.details(empty, display.snapshot("t"))!!.contains("echo one"))
        assertEquals("… idea.build", display.line.value)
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
        assertTrue(details.contains("✓ 71ms echo one"))
        assertFalse(details.contains("… echo one"))
        val older = json("""{"thread":{"turns":[{"id":"other","items":[$command]}]}}""")
        assertTrue(display.details(older, snapshot)!!.contains("… echo one"))
    }
}
