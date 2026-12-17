package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneId

class TokenUsageLedgerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Shanghai")

    /** 上海时间 2026-12-09 20:00。 */
    private val now = Instant.parse("2026-12-09T12:00:00Z")

    private fun claudeLine(
        id: String,
        request: String,
        at: String,
        input: Long = 1,
        output: Long = 2,
        cacheWrite: Long = 3,
        cacheRead: Long = 100,
    ) = """{"parentUuid":"p","message":{"id":"$id","type":"message","role":"assistant","content":[{"type":"tool_use","input":{"usage":{"input_tokens":999999}}}],""" +
        """"usage":{"input_tokens":$input,"cache_creation_input_tokens":$cacheWrite,"cache_read_input_tokens":$cacheRead,"output_tokens":$output}},""" +
        """"requestId":"$request","type":"assistant","uuid":"u-$id","timestamp":"$at"}"""

    private fun codexLine(
        at: String,
        total: Long,
        input: Long,
        cached: Long,
        output: Long,
    ) = """{"timestamp":"$at","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},""" +
        """"last_token_usage":{"input_tokens":$input,"cached_input_tokens":$cached,"cache_write_input_tokens":0,"output_tokens":$output,"total_tokens":${input + output}}}}}"""

    private fun piLine(
        id: String,
        at: String,
        input: Long,
        output: Long,
        cacheWrite: Long,
        cacheRead: Long,
    ) = """{"type":"message","id":"$id","parentId":null,"timestamp":"$at","message":{"role":"assistant","content":[],""" +
        """"usage":{"input":$input,"output":$output,"cacheRead":$cacheRead,"cacheWrite":$cacheWrite,"totalTokens":${input + output + cacheRead + cacheWrite}}}}"""

    private fun write(
        path: Path,
        vararg lines: String,
    ): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, lines.joinToString("") { it + "\n" })
        return path
    }

    private fun ledger(roots: Map<AgentType, List<Path>>) = TokenUsageLedger({ roots[it].orEmpty() }, TOKEN_USAGE_DAYS)

    // ---- 三种记录格式 ----

    @Test
    fun `Claude 取 message 里的 usage，不被工具参数里同名的 usage 带偏`() {
        val record = TokenLineParsers.claude(claudeLine("m1", "r1", "2026-12-09T01:00:00Z", 10, 20, 30, 400))!!
        assertEquals(TokenCounts(10, 20, 30, 400), record.counts)
        assertEquals("m1:r1", record.key)
        assertEquals(Instant.parse("2026-12-09T01:00:00Z").toEpochMilli(), record.atMillis)
        assertNull("用户行不算", TokenLineParsers.claude("""{"type":"user","message":{"role":"user","usage":{"input_tokens":5}},"timestamp":"2026-12-09T01:00:00Z"}"""))
    }

    @Test
    fun `Codex 输入减去命中缓存的部分，累计值没变的重复事件跳过`() {
        val parser = CodexTokenParser()
        val first = parser.parse(codexLine("2026-12-09T01:00:00Z", 1100, input = 1000, cached = 800, output = 100))!!
        assertEquals(TokenCounts(input = 200, output = 100, cacheWrite = 0, cacheRead = 800), first.counts)
        assertNull("同一累计值再报一遍是重复事件", parser.parse(codexLine("2026-12-09T01:00:01Z", 1100, 1000, 800, 100)))
        assertTrue(parser.parse(codexLine("2026-12-09T01:01:00Z", 1300, 150, 0, 50)) != null)
        assertNull("别的事件不算", parser.parse("""{"timestamp":"2026-12-09T01:00:00Z","type":"event_msg","payload":{"type":"agent_message"}}"""))
    }

    @Test
    fun `Pi 取 assistant 消息的 usage 四类`() {
        val record = TokenLineParsers.pi(piLine("a1", "2026-12-09T01:00:00.000Z", 7, 8, 9, 10))!!
        assertEquals(TokenCounts(7, 8, 9, 10), record.counts)
        assertNull(
            "用户消息不算",
            TokenLineParsers.pi("""{"type":"message","id":"u1","timestamp":"2026-12-09T01:00:00Z","message":{"role":"user","usage":{"input":1}}}"""),
        )
    }

    @Test
    fun `格子里的数是输入加输出加写入缓存，不含缓存读取`() {
        assertEquals(6L, TokenCounts(1, 2, 3, 1000).counted)
    }

    // ---- 汇总 ----

    @Test
    fun `按本地日期逐天汇总，最后一格是今天，十四天前的不计`() {
        val dir = tmp.newFolder("claude").toPath()
        write(
            dir.resolve("p/s.jsonl"),
            // 上海 12-09 07:00，今天
            claudeLine("a", "r", "2026-12-08T23:00:00Z", 1, 1, 1),
            // 上海 12-08 22:00，昨天
            claudeLine("b", "r", "2026-12-08T14:00:00Z", 10, 10, 10),
            // 上海 11-26，窗口第一天
            claudeLine("c", "r", "2026-11-26T02:00:00Z", 100, 100, 100),
            // 上海 11-25，窗口外
            claudeLine("d", "r", "2026-11-25T02:00:00Z", 1000, 1000, 1000),
        )
        val snapshot = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone)
        val days = snapshot.perAgent.getValue(AgentType.CLAUDE)

        assertEquals(TOKEN_USAGE_DAYS, days.size)
        assertEquals(java.time.LocalDate.of(2026, 12, 9), snapshot.days.last())
        assertEquals("今天", 3L, days.last().counted)
        assertEquals("昨天", 30L, days[TOKEN_USAGE_DAYS - 2].counted)
        assertEquals("窗口第一天", 300L, days.first().counted)
        assertEquals("窗口外的不计", 333L, days.sumOf { it.counted })
    }

    @Test
    fun `同一条回复拆成多行只算一次`() {
        val dir = tmp.newFolder("claude").toPath()
        val line = claudeLine("m", "r", "2026-12-09T01:00:00Z", 1, 2, 3)
        write(dir.resolve("p/s.jsonl"), line, line, line)

        val days = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone).perAgent.getValue(AgentType.CLAUDE)

        assertEquals(6L, days.last().counted)
    }

    @Test
    fun `续接会话抄到新文件里的旧记录只算一次，新文件自己的记录照算`() {
        val dir = tmp.newFolder("claude").toPath()
        val line = claudeLine("m", "r", "2026-12-09T01:00:00Z", 1, 2, 3)
        write(dir.resolve("p/first.jsonl"), line)
        write(dir.resolve("p/resumed.jsonl"), line, claudeLine("n", "r2", "2026-12-09T02:00:00Z", 10, 0, 0))

        val days = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone).perAgent.getValue(AgentType.CLAUDE)

        assertEquals(16L, days.last().counted)
    }

    @Test
    fun `根目录读不了算读取失败，不当成没用过`() {
        val dir = tmp.newFolder("locked").toPath()
        write(dir.resolve("p/s.jsonl"), claudeLine("m", "r", "2026-12-09T01:00:00Z"))
        dir.toFile().setReadable(false)
        try {
            org.junit.Assume.assumeFalse("以 root 运行时权限不起作用", java.nio.file.Files.isReadable(dir))
            val snapshot = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone)
            assertEquals(setOf(AgentType.CLAUDE), snapshot.failed)
        } finally {
            dir.toFile().setReadable(true)
        }
    }

    @Test
    fun `子代理记录也算进去`() {
        val dir = tmp.newFolder("claude").toPath()
        write(dir.resolve("p/s.jsonl"), claudeLine("m", "r", "2026-12-09T01:00:00Z", 1, 0, 0))
        write(dir.resolve("p/s/subagents/agent-1.jsonl"), claudeLine("sub", "r", "2026-12-09T01:00:00Z", 5, 0, 0))

        val days = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone).perAgent.getValue(AgentType.CLAUDE)

        assertEquals(6L, days.last().counted)
    }

    @Test
    fun `文件追加后只读新增部分，写到一半的末行等写完再算`() {
        val dir = tmp.newFolder("codex").toPath()
        val file = write(dir.resolve("2026/12/09/rollout.jsonl"), codexLine("2026-12-09T01:00:00Z", 110, 100, 0, 10))
        val ledger = ledger(mapOf(AgentType.CODEX to listOf(dir)))
        fun today() = ledger.scan(listOf(AgentType.CODEX), now, zone).perAgent.getValue(AgentType.CODEX).last().counted
        fun touch(seconds: Long) = Files.setLastModifiedTime(file, FileTime.from(now.plusSeconds(seconds)))

        assertEquals(110L, today())

        val next = codexLine("2026-12-09T02:00:00Z", 330, 200, 0, 20)
        Files.writeString(file, next.substring(0, 40), StandardOpenOption.APPEND)
        touch(1)
        assertEquals("半行不算", 110L, today())

        Files.writeString(file, next.substring(40) + "\n", StandardOpenOption.APPEND)
        touch(2)
        assertEquals("写完后加上，前面的不重复算", 330L, today())

        // 累计值靠上次读到的状态判断重复：增量读时这一条与上一条累计值相同，应跳过
        Files.writeString(file, codexLine("2026-12-09T02:00:01Z", 330, 200, 0, 20) + "\n", StandardOpenOption.APPEND)
        touch(3)
        assertEquals("跨两次读取的重复事件也认得出", 330L, today())
    }

    @Test
    fun `文件变短就从头重读`() {
        val dir = tmp.newFolder("pi").toPath()
        val file =
            write(
                dir.resolve("--p--/s.jsonl"),
                piLine("a", "2026-12-09T01:00:00Z", 100, 0, 0, 0),
                piLine("b", "2026-12-09T01:00:01Z", 100, 0, 0, 0),
            )
        val ledger = ledger(mapOf(AgentType.PI to listOf(dir)))
        fun today() = ledger.scan(listOf(AgentType.PI), now, zone).perAgent.getValue(AgentType.PI).last().counted

        assertEquals(200L, today())
        write(file, piLine("c", "2026-12-09T03:00:00Z", 7, 0, 0, 0))
        Files.setLastModifiedTime(file, FileTime.from(now.plusSeconds(5)))
        assertEquals(7L, today())
    }

    @Test
    fun `目录不存在按全零显示，不算读取失败`() {
        val snapshot =
            ledger(mapOf(AgentType.PI to listOf(tmp.root.toPath().resolve("missing"))))
                .scan(listOf(AgentType.PI), now, zone)

        assertTrue(snapshot.failed.isEmpty())
        assertEquals(List(TOKEN_USAGE_DAYS) { TokenCounts.ZERO }, snapshot.perAgent.getValue(AgentType.PI))
    }

    @Test
    fun `改动时间早于窗口的文件不读`() {
        val dir = tmp.newFolder("claude").toPath()
        val old = write(dir.resolve("p/old.jsonl"), claudeLine("m", "r", "2026-12-09T01:00:00Z", 1, 0, 0))
        Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-11-01T00:00:00Z")))

        val days = ledger(mapOf(AgentType.CLAUDE to listOf(dir))).scan(listOf(AgentType.CLAUDE), now, zone).perAgent.getValue(AgentType.CLAUDE)

        assertEquals(0L, days.sumOf { it.counted })
    }

    @Test
    fun `三个 CLI 的目录各自跟随环境变量`() {
        val home = Path.of("/h")
        val homes = AgentHomes(Path.of("/c"), Path.of("/x"), null, Path.of("/p/agent"), Path.of("/ps"), Path.of("/f"))
        assertEquals(listOf(Path.of("/c/projects")), tokenUsageRoots(homes, AgentType.CLAUDE))
        assertEquals(listOf(Path.of("/x/sessions"), Path.of("/x/archived_sessions")), tokenUsageRoots(homes, AgentType.CODEX))
        assertEquals(listOf(Path.of("/p/agent/sessions"), Path.of("/ps")), tokenUsageRoots(homes, AgentType.PI))
        assertEquals(listOf(home.resolve(".pi/agent/sessions")), tokenUsageRoots(AgentHomes.defaults(home), AgentType.PI))
    }

    // ---- 工具函数 ----

    @Test
    fun `按路径逐层取嵌套对象原文，字符串里的同名键不算`() {
        val line = """{"a":"{\"usage\":1}","message":{"text":"x","usage":{"n":1,"m":{"k":2}}},"usage":{"top":true}}"""
        assertEquals("""{"n":1,"m":{"k":2}}""", JsonLineScanner.objectText(line, "message", "usage"))
        assertEquals("""{"top":true}""", JsonLineScanner.objectText(line, "usage"))
        assertNull(JsonLineScanner.objectText(line, "message", "missing"))
        assertNull("值不是对象", JsonLineScanner.objectText(line, "a"))
    }

    @Test
    fun `逐行读只交出以换行结尾的行，返回它们占的字节数`() {
        val lines = mutableListOf<String>()
        val text = "第一行\nsecond\npartial"
        val consumed = TokenUsageLedger.readLines(text.byteInputStream()) { lines += it }
        assertEquals(listOf("第一行", "second"), lines)
        assertEquals("第一行\nsecond\n".toByteArray().size.toLong(), consumed)
    }
}
