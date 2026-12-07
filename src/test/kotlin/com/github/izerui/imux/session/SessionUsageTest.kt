package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionUsageTest {
    @Test fun `Codex 技能说明与来源路径分开显示`() {
        val row = """{"type":"world_state","payload":{"state":{"host_skills":{"body":"- docs: Find documentation (file: /skills/docs/SKILL.md)"}}}}"""
        val usage = sessionUsage(AgentType.CODEX, sequenceOf(row))
        assertEquals("Find documentation", usage.skillDescriptions["docs"])
        assertEquals("/skills/docs/SKILL.md", usage.skillLocations["docs"])
    }

    @Test fun `Claude 技能说明按清单名称对应`() {
        val row = """{"type":"attachment","attachment":{"type":"skill_listing","names":["review"],"content":"- review: Check code changes"}}"""
        assertEquals("Check code changes", sessionUsage(AgentType.CLAUDE, sequenceOf(row)).skillDescriptions["review"])
    }

    @Test fun `Pi 从上报读取技能用途`() {
        val row = """{"type":"session_start","tabId":"tab","sessionId":"s","cwd":"/project","skillNames":"review","skillDescriptions":{"review":"Check changes"}}"""
        assertEquals("Check changes", parsePiReport(row)?.skillDescriptions?.get("review"))
    }
    @Test fun `Claude 弹窗用本会话状态栏占比且不会借用相邻会话的快照`() {
        val root = java.nio.file.Files.createTempDirectory("imux-context")
        try {
            val project = java.nio.file.Files.createDirectories(root.resolve("projects/sample"))
            val first = java.nio.file.Files.createFile(project.resolve("first.jsonl"))
            val other = java.nio.file.Files.createFile(project.resolve("other.jsonl"))
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(first.toString().toByteArray())
            val cache = java.nio.file.Files.createDirectories(root.resolve("plugins/claude-hud/context-cache"))
            java.nio.file.Files.writeString(cache.resolve("${java.util.HexFormat.of().formatHex(hash)}.json"),
                """{"used_percentage":86,"context_window_size":1000000}""")
            assertEquals(86, readSessionUsage(AgentType.CLAUDE, first) {}.reportedContextPercent)
            assertEquals(null, readSessionUsage(AgentType.CLAUDE, other) {}.reportedContextPercent)
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun `Claude 技能初始清单合并后续发现的技能`() {
        fun listing(initial: Boolean, name: String) =
            """{"type":"attachment","attachment":{"type":"skill_listing","isInitial":$initial,"names":["$name"]}}"""
        val usage = sessionUsage(AgentType.CLAUDE, sequenceOf(listing(true, "review"), listing(false, "build")))
        assertEquals(listOf("build", "review"), usage.skills)
        assertEquals(true, usage.skillsReported)
    }

    @Test fun `Pi 上报技能名能保留独立条目`() {
        val json = """{"type":"session_start","tabId":"tab","sessionId":"s","cwd":"/project","skillNames":"build\nreview"}"""
        assertEquals(listOf("build", "review"), parsePiReport(json)?.skillNames)
    }
    @Test fun `Codex 累计值取最近快照且不重复计算`() {
        val line = """{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":120},"last_token_usage":{"total_tokens":35},"model_context_window":200}}}"""
        assertEquals(SessionUsage(120, 35, 200, mcpCalls = emptyMap()), sessionUsage(AgentType.CODEX, sequenceOf(line, line, "{")))
    }

    @Test fun `Claude 同一回复的用量更新只算一次并包含缓存`() {
        val line = """{"message":{"role":"assistant","id":"x","usage":{"input_tokens":1,"cache_read_input_tokens":2,"cache_creation_input_tokens":3,"output_tokens":4}}}"""
        assertEquals(10L, sessionUsage(AgentType.CLAUDE, sequenceOf(line, line)).total)
    }

    @Test fun `Pi 累加记录中的助手回复并忽略用户正文`() {
        val line = """{"id":"1","message":{"role":"assistant","model":"m","usage":{"totalTokens":33}}}"""
        val next = line.replace("\"1\"", "\"2\"")
        assertEquals(SessionUsage(66, 33, model = "m", mcpCalls = emptyMap()), sessionUsage(AgentType.PI, sequenceOf(line, next, next.replace("assistant", "user"))))
    }

    @Test fun `MCP 调用次数在三个 CLI 的记录里都按服务名累计`() {
        val claude = listOf(
            """{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            // 同一次调用的另一行副本：类型不是 assistant，不能再算一次
            """{"type":"api-request-blob","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            // 同一 id 重复出现也只算一次
            """{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            """{"type":"assistant","message":{"id":"m2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"mcp__idea__read_file"},{"type":"tool_use","id":"t3","name":"Bash"}]}}""",
            // 子代理的调用不计入本会话
            """{"type":"assistant","isSidechain":true,"message":{"id":"m3","role":"assistant","content":[{"type":"tool_use","id":"t4","name":"mcp__idea__read_file"}]}}""",
        )
        assertEquals(mapOf("imux_code" to 1, "idea" to 1), sessionUsage(AgentType.CLAUDE, claude.asSequence()).mcpCalls)

        val codex = listOf(
            """{"type":"response_item","payload":{"type":"function_call","name":"report_progress","namespace":"mcp__imux_session","call_id":"c1"}}""",
            """{"type":"response_item","payload":{"type":"function_call","name":"report_progress","namespace":"mcp__imux_session","call_id":"c2"}}""",
            """{"type":"response_item","payload":{"type":"function_call","name":"exec_command","call_id":"c3"}}""",
        )
        assertEquals(mapOf("imux_session" to 2), sessionUsage(AgentType.CODEX, codex.asSequence()).mcpCalls)

        val pi = listOf(
            """{"type":"message","message":{"role":"assistant","content":[{"type":"toolCall","id":"p1","name":"mcp__imux_mobile__send_file"},{"type":"toolCall","id":"p2","name":"bash"}]}}""",
        )
        assertEquals(mapOf("imux_mobile" to 1), sessionUsage(AgentType.PI, pi.asSequence()).mcpCalls)
    }

    @Test fun `工具名认不出服务名时不计数`() {
        assertEquals(null, mcpServerOf("mcp__idea"))
        assertEquals(null, mcpServerOf("Bash"))
        assertEquals("idea", mcpServerOf("read_file", "mcp__idea"))
        assertEquals("plugin_context7_context7", mcpServerOf("mcp__plugin_context7_context7__query-docs"))
    }
}
