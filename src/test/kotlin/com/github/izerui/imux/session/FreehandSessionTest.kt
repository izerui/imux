package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

/**
 * freehand 的会话读取与记录的各种读法。记录照 freehand 0.1.5 真实写出的样子造（冒号后带空格、`ts` 是秒、`kind` 区分种类、
 * 第一条用户消息前面附带 `<context>…</context>`）。
 */
class FreehandSessionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val project = "/Users/demo/proj"
    private val home: Path get() = tmp.root.toPath().resolve("freehand")

    private fun session(
        id: String,
        cwd: String = project,
        interactive: Boolean = true,
        title: String? = "整理需求",
        journal: List<String> = listOf(user("帮我看看", ts = 1797474316.6, turn = 0)),
    ): Path {
        val dir = Files.createDirectories(home.resolve("sessions").resolve(id))
        Files.writeString(
            dir.resolve("session.json"),
            """{"id": "$id", "cwd": "$cwd", "project": "$cwd", "created": "2026-12-17T10:25:04+0800", "interactive": $interactive""" +
                (title?.let { """, "title": "$it"""" } ?: "") + "}",
        )
        Files.createDirectories(dir.resolve("log"))
        Files.writeString(dir.resolve("log").resolve("journal.jsonl"), journal.joinToString("\n", postfix = "\n"))
        return dir
    }

    private fun user(text: String, ts: Double, turn: Int, context: Boolean = true): String {
        val body = (if (context) "<context>\\n<environment>\\ncwd: $project\\n</environment>\\n</context>\\n\\n" else "") + text
        return """{"ts": $ts, "turn": $turn, "kind": "user", "text": "$body", "images": 0}"""
    }

    private val reader get() = FreehandSessionReader(home, isWindows = false)

    @Test
    fun `列出本项目说过话的交互会话：标题、活动时间、记录位置`() {
        session("20261217-102504-dd44c5", journal = listOf(
            user("帮我看看", ts = 1797474316.6, turn = 0),
            """{"ts": 1797474330.0, "turn": 1, "kind": "assistant", "text": "好的"}""",
        ))
        val read = reader.read(project).single()
        assertEquals("20261217-102504-dd44c5", read.id)
        assertEquals("整理需求", read.title)
        assertEquals(AgentType.FREEHAND, read.agentType)
        assertEquals(Instant.ofEpochMilli(1797474330000), read.lastActiveAt)
        assertEquals(home.resolve("sessions/20261217-102504-dd44c5/log/journal.jsonl"), read.filePath)
    }

    @Test
    fun `Freehand 用首条传话作标题时列表仍使用任务名`() {
        session("20261217-102504-aaaaaa", title = null,
            journal = listOf(user("""[指挥官]\nCodex 会话「清洗」发来：\n\n核对第三批""", 1797474316.6, 0)))
        val model = SessionListModel({ reader.read(project) }, Instant::now) { "资料复核" }
        model.refresh()
        assertEquals("资料复核", model.sessionOf("20261217-102504-aaaaaa")?.title)
    }

    @Test
    fun `没有标题时取第一句话，去掉附带的环境信息`() {
        session("20261217-102504-aaaaaa", title = null)
        assertEquals("帮我看看", reader.read(project).single().title)
    }

    @Test
    fun `后台会话、别的项目的会话、还没说话的会话都不列`() {
        session("20261217-100000-000001", interactive = false)
        session("20261217-100000-000002", cwd = "/Users/demo/other")
        session("20261217-100000-000003", journal = listOf("""{"ts": 1.0, "turn": 0, "kind": "model_call", "input_tokens": 1}"""))
        assertTrue(reader.read(project).isEmpty())
    }

    @Test
    fun `只盯今天和昨天建的会话的记录目录`() {
        session("20261217-090000-000001")
        session("20261216-230000-000002")
        session("20261215-120000-000003")
        val dirs = reader.watchedDirs(project, LocalDate.of(2026, 12, 17))
        assertEquals(
            listOf(home.resolve("sessions/20261216-230000-000002/log"), home.resolve("sessions/20261217-090000-000001/log")),
            dirs,
        )
    }

    @Test
    fun `会话库与轮次判断都登记了 freehand`() {
        val homes = AgentHomes.defaults(tmp.root.toPath()).copy(freehand = home)
        assertTrue(AgentSessionStore.forAgent(AgentType.FREEHAND, homes) is FreehandSessionReader)
    }

    @Test
    fun `对话正文：用户的话去掉环境信息，回复原样，其余记录不算对话`() {
        val userLine = user("修一下登录", ts = 1.0, turn = 0)
        assertEquals("修一下登录", transcriptMessage(userLine, AgentType.FREEHAND, 200)?.text)
        assertEquals("user", transcriptMessage(userLine, AgentType.FREEHAND, 200)?.role)
        val reply = """{"ts": 2.0, "turn": 1, "kind": "assistant", "text": "改好了"}"""
        assertEquals("assistant", transcriptMessage(reply, AgentType.FREEHAND, 200)?.role)
        assertNull(transcriptMessage("""{"ts": 2.0, "turn": 1, "kind": "reasoning", "text": "想想"}""", AgentType.FREEHAND, 200))
        assertTrue(ConversationRecordFormat.forAgent(AgentType.FREEHAND).isToolCallLine("""{"ts": 3.0, "kind": "tool_call", "tool": "bash"}"""))
    }

    @Test
    fun `用量：最近一次请求的输入、模型，以及工具调用次数`() {
        val usage = sessionUsage(AgentType.FREEHAND, sequenceOf(
            """{"ts": 1.0, "turn": 1, "kind": "model_call", "request": 1, "model": "claude-opus-5-5", "input_tokens": 5277, "cached_tokens": 0, "cache_write_tokens": 5273, "output_tokens": 1064}""",
            """{"ts": 2.0, "turn": 1, "kind": "tool_call", "tool": "bash", "args": "{}"}""",
            """{"ts": 3.0, "turn": 1, "kind": "model_call", "request": 2, "model": "claude-opus-5-5", "input_tokens": 6000, "cached_tokens": 5273, "cache_write_tokens": 700, "output_tokens": 20}""",
        ))
        assertEquals(6000L, usage.last)
        assertEquals("claude-opus-5-5", usage.model)
        assertEquals(mapOf("bash" to 1), usage.toolCalls)
    }

    @Test
    fun `同一模型压缩后弹窗和浮动条先显示估值再恢复实测`() {
        val dir = session("20261217-102504-bbbbbb")
        val journal = freehandJournalOf(dir)
        Files.writeString(dir.resolve("config.json"), """{"context_window": 1000000}""")
        val ledger = CacheLedger(AgentType.FREEHAND)
        fun check(line: String, expected: Long) {
            Files.writeString(journal, line + "\n", java.nio.file.StandardOpenOption.APPEND)
            ledger.accept(line)
            val popup = readSessionUsage(AgentType.FREEHAND, journal) {}
            assertEquals(expected, popup.last)
            assertEquals(1000000L, popup.window)
            assertEquals(expected / 1000000.0, ledger.context(journal)!!, 0.000001)
        }
        check("""{"ts":1,"kind":"model_call","model":"gpt-test","input_tokens":238533}""", 238533)
        check("""{"ts":2,"kind":"transcript_edit","tokens_after_est":15220}""", 15220)
        assertEquals(Instant.ofEpochSecond(1), ledger.estimate()!!.lastRequest)
        check("""{"ts":3,"kind":"model_call","model":"gpt-test","input_tokens":45322}""", 45322)
        check("""{"ts":4,"kind":"model_call","purpose":"compaction","model":"gpt-test","input_tokens":40000}""", 45322)
        check("""{"ts":5,"kind":"compaction","estimated_tokens_after":12000}""", 12000)
        check("""{"ts":6,"kind":"transcript_edit","tokens_after_est":null}""", 12000)
        check("""{"ts":7,"kind":"model_call","model":"gpt-test","input_tokens":129213}""", 129213)
    }

    @Test
    fun `缺少窗口时只借用相同服务同名模型的配置`() {
        val codex = tmp.newFolder("codex").toPath()
        val catalog = codex.resolve("models.json")
        Files.writeString(catalog, """{"models":[{"slug":"gpt-test","context_window":1050000}]}""")
        Files.writeString(codex.resolve("config.toml"), """
            model_provider = "custom"
            model_catalog_json = "${catalog.toString().replace('\\', '/')}"
            [model_providers.custom]
              base_url = "https://example.org/v1/"
        """.trimIndent())
        fun window(endpoint: String, model: String) = sharedModelWindow(com.google.gson.JsonObject().apply {
            addProperty("provider", "openai-responses")
            addProperty("api_base", endpoint)
            addProperty("model", model)
        }, codex)
        assertEquals(1050000L, window("https://example.org/v1", "gpt-test"))
        assertNull(window("https://example.org/v2", "gpt-test"))
        assertNull(window("https://example.org/v1", "gpt-other"))
    }

    @Test
    fun `账本：输入扣掉缓存读取与写入，续缓存的请求也算`() {
        val call = freehandTokenRecord(
            """{"ts": 1797474316.5, "turn": 1, "kind": "model_call", "request": 1, "input_tokens": 6000, "cached_tokens": 5273, "cache_write_tokens": 700, "output_tokens": 20}""",
        )!!
        assertEquals(TokenCounts(input = 27, output = 20, cacheWrite = 700, cacheRead = 5273), call.counts)
        assertEquals(1797474316500L, call.atMillis)
        val warm = freehandTokenRecord("""{"ts": 2.0, "turn": 1, "kind": "cache_keepalive", "ok": true, "input_tokens": 5000, "cached_tokens": 5000, "cache_write_tokens": 0, "output_tokens": 0}""")
        assertEquals(TokenCounts(input = 0, output = 0, cacheWrite = 0, cacheRead = 5000), warm?.counts)
        assertNull(freehandTokenRecord("""{"ts": 3.0, "kind": "assistant", "text": "input_tokens"}"""))
    }

    @Test
    fun `缓存倒计时：按记录的时刻、Claude 模型 5 分钟`() {
        val ledger = CacheLedger(AgentType.FREEHAND)
        ledger.accept("""{"ts": 1797474316.0, "turn": 1, "kind": "model_call", "request": 1, "model": "claude-opus-5-5", "input_tokens": 5277, "cached_tokens": 0, "cache_write_tokens": 5273, "output_tokens": 10}""")
        val estimate = ledger.estimate()!!
        assertEquals(Instant.ofEpochSecond(1797474316), estimate.lastRequest)
        assertEquals(Duration.ofMinutes(5), estimate.ttl)
    }

    @Test
    fun `标题读写的是会话自己的 session json，别的字段原样保留`() {
        val dir = session("20261217-102504-bbbbbb")
        val agent = AgentSession("20261217-102504-bbbbbb", "整理需求", AgentType.FREEHAND, Instant.EPOCH, Instant.EPOCH, freehandJournalOf(dir))
        val homes = AgentHomes.defaults(tmp.root.toPath()).copy(freehand = home)
        val format = SessionTitleFormat.forAgent(AgentType.FREEHAND)
        assertEquals("整理需求", format.storedTitle(agent, homes))
        format.writeTitle(agent, "新标题", homes)
        assertEquals("新标题", format.storedTitle(agent, homes))
        assertEquals(project, sessionJson(dir)?.get("cwd")?.asString)
    }

    @Test
    fun `环境信息只在开头时去掉`() {
        assertEquals("你好", stripFreehandContext("<context>\nx\n</context>\n\n你好"))
        assertEquals("说说 <context> 是什么", stripFreehandContext("说说 <context> 是什么"))
    }

    @Test
    fun `技能：从第一条消息附带的清单里取名字、说明与位置；没有清单就是确认没有`() {
        val context = "<context>\\n<skills>\\nInstructions...\\n- design-patterns: 设计模式选型 (/Users/x/.agents/skills/design-patterns/SKILL.md)\\n</skills>\\n</context>\\n\\n你好"
        val usage = sessionUsage(AgentType.FREEHAND, sequenceOf("""{"ts": 1.0, "turn": 0, "kind": "user", "text": "$context"}"""))
        assertTrue(usage.skillsReported)
        assertEquals(listOf("design-patterns"), usage.skills)
        assertEquals("/Users/x/.agents/skills/design-patterns/SKILL.md", usage.skillLocations["design-patterns"])
        assertEquals("设计模式选型", usage.skillDescriptions["design-patterns"])
        val none = sessionUsage(AgentType.FREEHAND, sequenceOf("""{"ts": 1.0, "turn": 0, "kind": "user", "text": "<context>\\n<environment>x</environment>\\n</context>\\n\\n你好"}"""))
        assertTrue(none.skillsReported && none.skills.isEmpty())
    }

    @Test
    fun `在 bash 里调的 MCP 工具按服务统计，列工具和普通命令仍算 bash`() {
        fun call(command: String) = """{"ts": 1.0, "turn": 1, "kind": "tool_call", "tool": "bash", "args": ${com.google.gson.JsonPrimitive(com.google.gson.JsonObject().apply { addProperty("command", command) }.toString())}}"""
        val usage = sessionUsage(AgentType.FREEHAND, sequenceOf(
            call("env PYTHONPATH=/p /x/python3 -m freehand mcp call idea get_project_modules '{}'"),
            call("freehand mcp call imux_session get_pair_status '{}' && freehand mcp call idea get_file_problems '{\"filePath\": \"a\"}'"),
            call("freehand mcp tools idea"),
            call("ls -la"),
        ))
        assertEquals(mapOf("idea" to 2, "imux_session" to 1), usage.mcpCalls)
        assertEquals(1, usage.toolCalls?.get("mcp__idea__get_project_modules"))
        assertEquals("列工具与普通命令", 2, usage.toolCalls?.get("bash"))
    }
}
