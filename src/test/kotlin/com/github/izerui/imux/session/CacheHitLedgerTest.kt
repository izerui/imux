package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

/** 整个会话累计的「命中缓存 / 新算 / 输出」：四家各自的记录口径、去重、压缩不影响、增量续读、子代理。 */
class CacheHitLedgerTest {
    private fun ledger(agent: AgentType, vararg lines: String) = CacheLedger(agent).apply { lines.forEach(::accept) }

    private fun claude(time: String, id: String, input: Int, read: Int, write: Int, output: Int = 10) =
        """{"type":"assistant","timestamp":"$time","message":{"id":"$id","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":$input,"output_tokens":$output,"cache_read_input_tokens":$read,"cache_creation_input_tokens":$write}}}"""

    private fun codex(time: String, total: Int, input: Int, cached: Int) =
        """{"timestamp":"$time","type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"input_tokens":$input,"cached_input_tokens":$cached,"output_tokens":5,"total_tokens":${input + 5}},"model_context_window":200000}}}"""

    private fun pi(time: String, id: String, input: Int, read: Int, write: Int) =
        """{"type":"message","id":"$id","timestamp":"$time","message":{"role":"assistant","provider":"anthropic","api":"anthropic-messages","model":"claude-opus-5-5","usage":{"input":$input,"output":3,"cacheRead":$read,"cacheWrite":$write}}}"""

    private fun freehand(ts: Double, request: Int, input: Int, cached: Int, written: Int) =
        """{"ts": $ts, "turn": 1, "kind": "model_call", "request": $request, "model": "claude-opus-5-5", "input_tokens": $input, "cached_tokens": $cached, "cache_write_tokens": $written, "output_tokens": 20}"""

    @Test fun `Claude 累计把各次请求的命中、新算、输出分别相加`() {
        val l = ledger(AgentType.CLAUDE,
            claude("2026-12-17T10:00:00Z", "m1", input = 10, read = 0, write = 990, output = 30),
            claude("2026-12-17T10:01:00Z", "m2", input = 5, read = 990, write = 5, output = 12),
        )
        assertEquals(CacheHit(read = 990, fresh = 1010, output = 42), l.sessionHit())
    }

    @Test fun `Claude 同一条回复分几行写时只算一次，按最后一行`() {
        val l = ledger(AgentType.CLAUDE,
            claude("2026-12-17T10:00:00Z", "m1", input = 10, read = 500, write = 90, output = 1),
            claude("2026-12-17T10:00:02Z", "m1", input = 10, read = 500, write = 90, output = 40),
        )
        assertEquals("重复行不能把累计翻倍，输出按最后一行", CacheHit(500, 100, 40), l.sessionHit())
    }

    @Test fun `Claude 压缩不影响累计`() {
        val compact = """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-17T10:02:00Z","compactMetadata":{"postTokens":5000}}"""
        val l = ledger(AgentType.CLAUDE, claude("2026-12-17T10:00:00Z", "m1", input = 10, read = 900, write = 90), compact)
        assertEquals(CacheHit(900, 100, 10), l.sessionHit())
    }

    @Test fun `Codex 的输入已含缓存部分，要减掉才是新算；重复上报只算一次`() {
        val l = ledger(AgentType.CODEX,
            codex("2026-12-17T10:00:00Z", total = 41172, input = 41128, cached = 32896),
            codex("2026-12-17T10:00:30Z", total = 41172, input = 41128, cached = 32896),
        )
        assertEquals(CacheHit(32896, 8232, 5), l.sessionHit())
    }

    @Test fun `Pi 的保温请求不算进累计，压缩不影响累计`() {
        val warm = """{"type":"usage","timestamp":"2026-12-17T10:04:30Z","kind":"cache_warm","provider":"anthropic","model":"claude-opus-5-5","usage":{"input":2,"output":1,"cacheRead":98769,"cacheWrite":0}}"""
        val l = ledger(AgentType.PI, pi("2026-12-17T10:00:00Z", "a", input = 100, read = 800, write = 100), warm)
        assertEquals("保温只读缓存，算进去会虚抬命中率", CacheHit(800, 200, 3), l.sessionHit())
        l.accept("""{"type":"compaction","id":"c","timestamp":"2026-12-17T10:05:00Z","summary":"…"}""")
        l.accept(pi("2026-12-17T10:06:00Z", "b", input = 50, read = 0, write = 3000))
        assertEquals(CacheHit(800, 3250, 6), l.sessionHit())
    }

    @Test fun `freehand 的输入已含读写缓存，要减掉才是没命中的部分`() {
        val l = ledger(AgentType.FREEHAND,
            freehand(1.0, 1, input = 5277, cached = 0, written = 5273),
            freehand(3.0, 2, input = 6000, cached = 5273, written = 700),
        )
        assertEquals(CacheHit(5273, 6004, 40), l.sessionHit())
    }

    @Test fun `命中比例只看输入：命中除以命中加新算，输入都为零时没有比例`() {
        assertEquals(0.75, CacheHit(75, 25, output = 1000).ratio!!, 1e-9)
        assertNull(CacheHit(0, 0, output = 10).ratio)
        assertNull("没有请求时不给累计", ledger(AgentType.CLAUDE).sessionHit())
    }

    @Test fun `每家的账本读到一半复制后接着读，累计与一次读完相同`() {
        fun check(agent: AgentType, first: List<String>, rest: List<String>) {
            val whole = ledger(agent, *(first + rest).toTypedArray())
            val resumed = ledger(agent, *first.toTypedArray()).copy().apply { rest.forEach(::accept) }
            assertNotNull("$agent 一次读完要有累计，否则比较没有意义", whole.sessionHit())
            assertEquals("$agent 累计", whole.sessionHit(), resumed.sessionHit())
        }
        // 后半段是前半段那次请求的重复行：漏复制「上一次算过的请求」就会把它再加一遍。
        check(AgentType.CLAUDE, listOf(claude("2026-12-17T10:00:00Z", "m1", 10, 500, 90)), listOf(claude("2026-12-17T10:00:02Z", "m1", 10, 500, 90)))
        check(AgentType.CODEX, listOf(codex("2026-12-17T10:00:00Z", 100, 90, 60)), listOf(codex("2026-12-17T10:00:30Z", 100, 90, 60)))
        check(AgentType.PI, listOf(pi("2026-12-17T10:00:00Z", "a", 10, 500, 90)), listOf(pi("2026-12-17T10:00:00Z", "a", 10, 500, 90)))
        check(AgentType.FREEHAND, listOf(freehand(1.0, 1, 100, 60, 10)), listOf(freehand(2.0, 2, 200, 150, 10)))
    }

    @Test fun `读文件得到的快照带上累计`() {
        val file = Files.createTempFile("imux-hit", ".jsonl")
        try {
            Files.writeString(file, claude("2026-12-17T10:00:00Z", "m1", input = 10, read = 900, write = 90) + "\n")
            assertEquals(CacheHit(900, 100, 10), CacheLedgers.read(AgentType.CLAUDE, file)!!.sessionHit)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun sidechain(time: String, id: String, input: Int, read: Int, write: Int) =
        claude(time, id, input, read, write).replace("{\"type\":\"assistant\",", "{\"type\":\"assistant\",\"isSidechain\":true,")

    @Test fun `Claude 累计连 subagents 目录下的子代理一起算`() {
        val dir = Files.createTempDirectory("imux-claude")
        try {
            val main = dir.resolve("s1.jsonl")
            Files.writeString(main, claude("2026-12-17T10:00:00Z", "m1", input = 10, read = 900, write = 90) + "\n")
            val subagents = Files.createDirectories(dir.resolve("s1").resolve("subagents"))
            Files.writeString(subagents.resolve("agent-a.jsonl"), sidechain("2026-12-17T10:00:10Z", "a1", input = 5, read = 100, write = 400) + "\n")
            Files.writeString(subagents.resolve("agent-b.jsonl"), sidechain("2026-12-17T10:00:20Z", "b1", input = 1, read = 50, write = 49) + "\n")
            val snapshot = CacheLedgers.read(AgentType.CLAUDE, main)!!
            assertEquals("累计含两个子代理", CacheHit(900 + 100 + 50, 100 + 405 + 50, 30), snapshot.sessionHit)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun spawn(time: String, vararg children: String) =
        """{"timestamp":"$time","type":"event_msg","payload":{"type":"item_completed","item":{"type":"CollabAgentToolCall","tool":"spawn_agent","receiver_thread_ids":[${children.joinToString(",") { "\"$it\"" }}]}}}"""

    @Test fun `Codex 累计顺着派生记录读子线程和孙线程的会话文件`() {
        val root = Files.createTempDirectory("imux-codex")
        try {
            val day = Files.createDirectories(root.resolve("2026/12/17"))
            val mainId = "01a28204-0000-7000-8000-000000000001"
            val childId = "01a28204-0000-7000-8000-000000000002"
            val grandId = "01a28204-0000-7000-8000-000000000003"
            val main = day.resolve("rollout-2026-12-17T10-00-00-$mainId.jsonl")
            Files.writeString(main, listOf(codex("2026-12-17T10:00:00Z", 100, input = 1000, cached = 900), spawn("2026-12-17T10:00:05Z", childId)).joinToString("\n") + "\n")
            Files.writeString(day.resolve("rollout-2026-12-17T10-00-05-$childId.jsonl"),
                listOf(codex("2026-12-17T10:00:06Z", 50, input = 500, cached = 100), spawn("2026-12-17T10:00:07Z", grandId)).joinToString("\n") + "\n")
            Files.writeString(day.resolve("rollout-2026-12-17T10-00-07-$grandId.jsonl"), codex("2026-12-17T10:00:08Z", 20, input = 200, cached = 150) + "\n")
            val snapshot = CacheLedgers.read(AgentType.CODEX, main)!!
            assertEquals("累计含子线程与孙线程", CacheHit(900 + 100 + 150, 100 + 400 + 50, 15), snapshot.sessionHit)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun `Codex 子线程文件还没找到时，同一个主会话 10 秒内不重新遍历会话目录，找到的记住不再遍历`() {
        val main = java.nio.file.Path.of("/tmp/imux-codex-throttle/2026/12/17/rollout-main.jsonl")
        var walks = 0
        val found = mutableMapOf<String, java.nio.file.Path>()
        val walk = { _: java.nio.file.Path -> walks++; found.toMap() }
        val t0 = java.time.Instant.parse("2026-12-17T10:00:00Z")
        assertEquals(emptyList<java.nio.file.Path>(), CodexThreadFiles.resolve(main, setOf("c1"), t0, walk))
        assertEquals(1, walks)
        CodexThreadFiles.resolve(main, setOf("c1"), t0.plusSeconds(5), walk)
        assertEquals("10 秒内不重扫", 1, walks)
        found["c1"] = main.resolveSibling("rollout-c1.jsonl")
        assertEquals(listOf(found["c1"]), CodexThreadFiles.resolve(main, setOf("c1"), t0.plusSeconds(11), walk))
        assertEquals(2, walks)
        CodexThreadFiles.resolve(main, setOf("c1"), t0.plusSeconds(60), walk)
        assertEquals("都找到了就不再扫", 2, walks)
    }
}
