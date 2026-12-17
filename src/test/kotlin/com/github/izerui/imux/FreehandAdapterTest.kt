package com.github.izerui.imux

import com.github.izerui.imux.agent.AgentJsonEventParser
import com.github.izerui.imux.agent.AgentProgressKind
import com.github.izerui.imux.agent.BackgroundCommandFormat
import com.github.izerui.imux.agent.deleteFreehandSession
import com.github.izerui.imux.bridge.core.SessionEvent
import com.github.izerui.imux.bridge.transcript.TranscriptDecoders
import com.github.izerui.imux.launch.AgentLaunchFormat
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.IDEA_DIRECT_TOOLS
import com.github.izerui.imux.launch.freehandInjectionPrefix
import com.github.izerui.imux.launch.ideaMcpCliArgument
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.FreehandLiveSessionLookup
import com.github.izerui.imux.session.LiveSessionLookup
import com.github.izerui.imux.session.AgentHomes
import com.github.izerui.imux.session.isSessionLock
import com.github.izerui.imux.session.scriptPids
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.turn.TurnWatcher
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * freehand 接入的各块：轮次判断（两个文件）、认领（锁文件）、启动、后台事件、手机转发、会话清理。
 * 记录与事件照 freehand 0.1.5 实测的样子造。
 */
class FreehandAdapterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---- 轮次判断：记录里看开始与打断，状态文件里看结束

    private lateinit var journal: File
    private lateinit var meta: File

    private fun watcher(): TurnWatcher {
        val dir = tmp.newFolder("20261217-102504-dd44c5")
        journal = File(dir, "log/journal.jsonl").apply { parentFile.mkdirs(); writeText("") }
        meta = File(dir, ".state/meta.json").apply { parentFile.mkdirs() }
        return TurnWatcher().apply { watch("s", AgentType.FREEHAND, journal.toPath(), inferInitialState = false) }
    }

    private fun user(turn: Int) = journal.appendText("""{"ts": 1.0, "turn": $turn, "kind": "user", "text": "hi", "images": 0}""" + "\n")

    private var stamp = 1_000_000_000_000L
    private fun meta(status: String, turn: Int) {
        meta.writeText("""{"status": "$status", "turn": $turn}""")
        stamp += 10_000
        meta.setLastModified(stamp)
    }

    @Test
    fun `说话开始、中途写运行中不算结束、写空闲且轮数越过才算完成`() {
        val watcher = watcher()
        user(turn = 5)
        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("s"), watcher.workingIds())
        meta("running", turn = 6)
        assertTrue("中途改写成运行中不算结束", watcher.poll().isEmpty())
        meta("idle", turn = 6)
        assertEquals(listOf("s"), watcher.poll())
        assertTrue(watcher.workingIds().isEmpty())
    }

    @Test
    fun `状态文件里上一轮留下的空闲不会结束新一轮`() {
        val watcher = watcher()
        user(turn = 6)
        meta("idle", turn = 6)
        assertTrue("轮数没越过这一句：是上一轮的旧值", watcher.poll().isEmpty())
        assertEquals(setOf("s"), watcher.workingIds())
    }

    @Test
    fun `打断算中断，不提醒`() {
        val watcher = watcher()
        user(turn = 7)
        watcher.poll()
        journal.appendText("""{"ts": 2.0, "turn": 8, "kind": "interrupt"}""" + "\n")
        assertTrue(watcher.poll().isEmpty())
        assertEquals(listOf("s"), watcher.abortedInLastPoll())
    }

    @Test
    fun `出错收尾算结束`() {
        val watcher = watcher()
        user(turn = 3)
        watcher.poll()
        journal.appendText("""{"ts": 2.0, "turn": 4, "kind": "turn_end", "status": "error", "summary": "HTTP 503"}""" + "\n")
        assertEquals(listOf("s"), watcher.poll())
    }

    @Test
    fun `打开标签时：最后一句话之后状态文件还没结束这一轮，算执行中；结束了算空闲`() {
        val dir = tmp.newFolder("20261217-102504-eeeeee")
        val log = File(dir, "log/journal.jsonl").apply { parentFile.mkdirs(); writeText("""{"ts": 1.0, "turn": 2, "kind": "user", "text": "hi"}""" + "\n") }
        val state = File(dir, ".state/meta.json").apply { parentFile.mkdirs(); writeText("""{"status": "running", "turn": 3}""") }
        val running = TurnWatcher().apply { watch("a", AgentType.FREEHAND, log.toPath()) }
        assertEquals(setOf("a"), running.workingIds())
        state.writeText("""{"status": "idle", "turn": 3}""")
        val idle = TurnWatcher().apply { watch("b", AgentType.FREEHAND, log.toPath()) }
        assertTrue(idle.workingIds().isEmpty())
    }

    // ---- 认领：按启动参数找进程，看占着哪个会话的锁文件

    @Test
    fun `认领：进程占着哪个会话的锁文件就是哪个会话，别的文件不算`() {
        val lookup = FreehandLiveSessionLookup(pidsOf = { listOf(7L) }) { _, accept ->
            listOf(
                "/Users/x/.freehand/sessions/20261217-102504-dd44c5/.state/session.lock",
                "/Users/x/.freehand/sessions/20261217-102504-dd44c5/log/journal.jsonl",
                "/Users/x/.freehand/config.lock",
            ).filter(accept)
        }
        assertEquals("20261217-102504-dd44c5", lookup.sessionOf(7L))
        assertNull("空闲时不占锁，认不出", FreehandLiveSessionLookup(pidsOf = { listOf(7L) }) { _, _ -> emptyList() }.sessionOf(7L))
        assertFalse(isSessionLock("/Users/x/.freehand/config.lock"))
    }

    @Test
    fun `按启动参数里的脚本名找进程：解释器跑的 freehand 认得出，别的不认`() {
        val pids = scriptPids("freehand") {
            listOf(
                1L to listOf("/Users/x/.local/bin/freehand", "--resume", "abc"),
                2L to listOf("/usr/bin/tail", "freehand.log"),
                3L to listOf("-m", "freehand", "mcp"),
                4L to emptyList(),
            )
        }
        assertEquals(listOf(1L), pids)
    }

    @Test
    fun `认领方式已登记，且标着只在干活时认得出`() {
        assertTrue(LiveSessionLookup.forAgent(AgentType.FREEHAND, AgentHomes.defaults(tmp.root.toPath()), "/p") is FreehandLiveSessionLookup)
        assertTrue(AgentType.FREEHAND.claimableOnlyWhileWorking)
    }

    // ---- 启动

    private val format = AgentLaunchFormat.forAgent(AgentType.FREEHAND)

    @Test
    fun `第一句话是位置参数、不加分隔符；以减号开头或撞上子命令名时前面补空格`() {
        assertEquals("'修一下'", format.firstMessage(ShellDialect.POSIX, "修一下", "freehand"))
        assertEquals("' -x'", format.firstMessage(ShellDialect.POSIX, "-x", "freehand"))
        assertEquals("' mcp'", format.firstMessage(ShellDialect.POSIX, "mcp", "freehand"))
    }

    @Test
    fun `工具服务写成环境变量里的 JSON，通行证只写变量名`() {
        val argument = format.mcpArgument(
            ShellDialect.POSIX,
            IdeaMcpEndpoint(64342, "/p"),
            null,
            listOf(TerminalMcpServer("imux_session", "http://127.0.0.1:9/mcp", "IMUX_SESSION_TOKEN")),
            com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND,
        )!!
        assertTrue(argument.startsWith("IMUX_FREEHAND_MCP='"))
        val json = JsonParser.parseString(argument.removePrefix("IMUX_FREEHAND_MCP='").removeSuffix("'")).asJsonObject
        assertEquals("http://127.0.0.1:64342/stream", json.getAsJsonObject("idea").get("url").asString)
        assertEquals("Bearer \${IMUX_SESSION_TOKEN}", json.getAsJsonObject("imux_session").getAsJsonObject("headers").get("Authorization").asString)
        assertEquals("IMUX_FREEHAND_PROMPT='说人话'", format.guidanceArgument(ShellDialect.POSIX, "说人话"))
    }

    @Test
    fun `工具服务标明直接列给模型的工具：imux 自己的服务列全部，idea 只列常用的几个`() {
        val argument = format.mcpArgument(
            ShellDialect.POSIX,
            IdeaMcpEndpoint(64342, "/p"),
            null,
            listOf(TerminalMcpServer("imux_session", "http://127.0.0.1:9/mcp", "IMUX_SESSION_TOKEN")),
            com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND,
        )!!
        val json = JsonParser.parseString(argument.removePrefix("IMUX_FREEHAND_MCP='").removeSuffix("'")).asJsonObject
        assertEquals("*", json.getAsJsonObject("imux_session").get("imux_direct").asString)
        assertEquals(
            IDEA_DIRECT_TOOLS,
            json.getAsJsonObject("idea").getAsJsonArray("imux_direct").map { it.asString },
        )
        assertTrue("调试、数据库不在列", "xdebug_set_breakpoint" !in IDEA_DIRECT_TOOLS && "execute_sql_query" !in IDEA_DIRECT_TOOLS)
        assertEquals(com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND, AgentType.FREEHAND.mcpToolListing)
    }

    @Test
    fun `后台调用随工具服务带上工具引导，交互启动的那一段不带`() {
        val endpoint = IdeaMcpEndpoint(64342, "/p")
        // 结对审查与一次性调用都经 ideaMcpCliArgument 把引导词交给这一段
        val background = ideaMcpCliArgument(ShellDialect.POSIX, AgentType.FREEHAND, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, endpoint, "看工具", emptyList())!!
        assertTrue(background, background.endsWith(" IMUX_FREEHAND_PROMPT='看工具'"))
        // 交互启动传 null，引导词另由 guidanceArgument 带，这里不能再带一次
        val interactive = ideaMcpCliArgument(ShellDialect.POSIX, AgentType.FREEHAND, com.github.izerui.imux.model.McpToolListing.EVERY_TOOL, endpoint, null, emptyList())!!
        assertFalse(interactive, interactive.contains("IMUX_FREEHAND_PROMPT"))
    }

    @Test
    fun `注入前缀：PYTHONPATH 指向注入目录，原值另存不拼成空条目`() {
        assertEquals(
            "IMUX_FREEHAND_ORIGINAL_PYTHONPATH=\"\$PYTHONPATH\" PYTHONPATH='/plugins/imux/freehand'",
            freehandInjectionPrefix(ShellDialect.POSIX, Path.of("/plugins/imux/freehand")),
        )
        assertNull("找不到注入目录时不带", freehandInjectionPrefix(ShellDialect.POSIX, null))
    }

    // ---- 后台调用

    @Test
    fun `后台命令：任务从标准输入读，续聊带会话编号`() {
        val commands = BackgroundCommandFormat.forAgent(AgentType.FREEHAND)
        assertTrue(commands.oneShot(ShellDialect.POSIX, "/p", null, emptyList()).endsWith("freehand --json -p -"))
        assertTrue(commands.conversation(ShellDialect.POSIX, "/p", null, emptyList(), "20261217-102504-dd44c5")
            .endsWith("freehand --json --resume '20261217-102504-dd44c5' -p -"))
    }

    @Test
    fun `后台事件：首行交出会话编号，result 的 summary 是最终回答`() {
        val kinds = mutableListOf<AgentProgressKind>()
        var session: String? = null
        val parser = AgentJsonEventParser(AgentType.FREEHAND, { kinds += it.kind }, onSessionId = { session = it })
        listOf(
            """{"type": "session", "schema": 1, "id": "20261217-102835-57d7fd", "path": "/x"}""",
            """{"type": "model_call", "turn": 1}""",
            """{"type": "text", "delta": "O"}""",
            """{"type": "text", "delta": "K"}""",
            """{"type": "result", "status": "done", "summary": "OK", "session": "/x"}""",
        ).forEach(parser::accept)
        assertEquals("20261217-102835-57d7fd", session)
        assertEquals("OK", parser.finalText())
        assertNull(parser.failureDetail())
        assertEquals(listOf(AgentProgressKind.STARTING, AgentProgressKind.THINKING, AgentProgressKind.RESPONDING, AgentProgressKind.COMPLETED), kinds)
    }

    @Test
    fun `后台事件：出错状态是失败，没有 result 就断了也是失败`() {
        val failed = AgentJsonEventParser(AgentType.FREEHAND, {})
        failed.accept("""{"type": "result", "status": "error", "summary": "HTTP 503"}""")
        assertTrue(failed.failureDetail()!!.contains("HTTP 503"))
        val broken = AgentJsonEventParser(AgentType.FREEHAND, {})
        broken.accept("""{"type": "session", "id": "x"}""")
        assertTrue(broken.failureDetail()!!.contains("no result"))
    }

    @Test
    fun `需求澄清用完删会话：只删认得出的编号，连调用记录一起`() {
        val home = tmp.newFolder("fh").toPath()
        val session = Files.createDirectories(home.resolve("sessions/20261217-102835-57d7fd/log"))
        val trace = Files.createDirectories(home.resolve("trace/20261217-102835-57d7fd"))
        assertFalse("不认的编号不删", deleteFreehandSession(home, "../sessions"))
        assertTrue(deleteFreehandSession(home, "20261217-102835-57d7fd"))
        assertFalse(Files.exists(session.parent))
        assertFalse(Files.exists(trace))
    }

    // ---- 手机转发

    @Test
    fun `手机转发：用户的话去掉环境信息、回复、工具、打断、出错原因`() {
        val decoder = TranscriptDecoders.forAgent(AgentType.FREEHAND)
        assertEquals(listOf(SessionEvent.UserText("你好")), decoder.decode("""{"kind": "user", "text": "<context>\nx\n</context>\n\n你好"}"""))
        assertEquals(listOf(SessionEvent.AssistantText("好的")), decoder.decode("""{"kind": "assistant", "text": "好的"}"""))
        assertEquals(listOf(SessionEvent.ToolStarted), decoder.decode("""{"kind": "tool_call", "tool": "bash"}"""))
        assertEquals(listOf(SessionEvent.TurnInterrupted), decoder.decode("""{"kind": "interrupt"}"""))
        assertEquals(listOf(SessionEvent.AssistantText("HTTP 503"), SessionEvent.TurnEnded), decoder.decode("""{"kind": "turn_end", "status": "error", "summary": "HTTP 503"}"""))
    }

    // ---- 会话信息里的启动注入状态

    @Test
    fun `启动注入状态：三家没有这一栏，freehand 分生效、部分失效、没读到三种`() {
        assertNull(com.github.izerui.imux.terminal.injectionStatusRow(AgentType.CLAUDE, "t"))
        assertNull(com.github.izerui.imux.terminal.injectionStatusRow(AgentType.CODEX, "t"))
        assertNull(com.github.izerui.imux.terminal.injectionStatusRow(AgentType.PI, "t"))
        val dir = tmp.newFolder("status").toPath()
        fun status(json: String?) = com.github.izerui.imux.launch.freehandInjectionStatus(dir.resolve("t.json").also { f ->
            Files.deleteIfExists(f); json?.let { Files.writeString(f, it) }
        })
        assertTrue(status("""{"prompt": true, "plain": true, "mcp": true, "env": true}""").ok)
        assertEquals(listOf("mcp"), status("""{"prompt": true, "plain": true, "mcp": false, "env": true}""").failed)
        assertFalse(status(null).loaded)
        assertTrue("freehand 有这一栏", com.github.izerui.imux.terminal.injectionStatusRow(AgentType.FREEHAND, "imux-no-such-tab") != null)
    }
}
