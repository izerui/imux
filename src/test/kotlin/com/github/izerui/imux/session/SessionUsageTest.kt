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
        assertEquals(null, usage.skillCalls)
        assertEquals(emptyMap<String, Int>(), usage.toolCalls)
    }

    @Test fun `Claude 技能说明按清单名称对应`() {
        val row = """{"type":"attachment","attachment":{"type":"skill_listing","names":["review"],"content":"- review: Check code changes"}}"""
        val usage = sessionUsage(AgentType.CLAUDE, sequenceOf(row))
        assertEquals("Check code changes", usage.skillDescriptions["review"])
        assertEquals(emptyMap<String, Int>(), usage.skillCalls)
    }

    @Test fun `Pi 从上报读取技能用途`() {
        val row = """{"type":"session_start","tabId":"tab","sessionId":"s","cwd":"/project","skillNames":"review","skillDescriptions":{"review":"Check changes"}}"""
        assertEquals("Check changes", parsePiReport(row)?.skillDescriptions?.get("review"))
    }
    @Test fun `Claude 弹窗按模型名推算上下文窗口、上下文不含输出，不读任何插件的快照`() {
        val row = """{"type":"assistant","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"output_tokens":8,"cache_read_input_tokens":90000,"cache_creation_input_tokens":0}}}"""
        val file = java.nio.file.Files.createTempFile("imux-usage", ".jsonl")
        try {
            java.nio.file.Files.writeString(file, row + "\n")
            val usage = readSessionUsage(AgentType.CLAUDE, file) {}
            assertEquals(1_000_000L, usage.window)
            assertEquals("上下文只算输入和缓存，不含这次输出（与 Claude Code 同一口径）", 90_002L, usage.last)
        } finally { java.nio.file.Files.deleteIfExists(file) }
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
        assertEquals(SessionUsage(120, 35, 200, mcpCalls = emptyMap(), toolCalls = emptyMap()),
            sessionUsage(AgentType.CODEX, sequenceOf(line, line, "{")))
    }

    @Test fun `Claude 恢复会话补的占位回复不算最近一次请求也不改模型`() {
        val real = """{"type":"assistant","message":{"role":"assistant","id":"m1","model":"claude-opus-5-5","usage":{"input_tokens":1200,"output_tokens":30,"cache_read_input_tokens":80000}}}"""
        val synthetic = """{"type":"assistant","message":{"role":"assistant","id":"m2","model":"<synthetic>","usage":{"input_tokens":0,"output_tokens":0}}}"""
        val usage = sessionUsage(AgentType.CLAUDE, sequenceOf(real, synthetic))
        assertEquals("模型仍是真实回复的", "claude-opus-5-5", usage.model)
        assertEquals("最近一次请求仍是真实回复占的上下文（输入加缓存，不含输出）", 81200L, usage.last)
        assertEquals("占位回复不计入累计", 81230L, usage.total)
    }

    @Test fun `Claude 同一回复的用量更新只算一次并包含缓存`() {
        val line = """{"message":{"role":"assistant","id":"x","usage":{"input_tokens":1,"cache_read_input_tokens":2,"cache_creation_input_tokens":3,"output_tokens":4}}}"""
        assertEquals(10L, sessionUsage(AgentType.CLAUDE, sequenceOf(line, line)).total)
    }

    @Test fun `Pi 累加记录中的助手回复并忽略用户正文`() {
        val line = """{"id":"1","message":{"role":"assistant","model":"m","usage":{"totalTokens":33}}}"""
        val next = line.replace("\"1\"", "\"2\"")
        assertEquals(SessionUsage(66, 33, model = "m", mcpCalls = emptyMap(), toolCalls = emptyMap(), entryId = "2"),
            sessionUsage(AgentType.PI, sequenceOf(line, next, next.replace("assistant", "user"))))
    }

    @Test fun `MCP 调用次数在三个 CLI 的记录里都按服务名累计`() {
        val claude = listOf(
            """{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            // 同一次调用的另一行副本：类型不是 assistant，不能再算一次
            """{"type":"api-request-blob","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            // 同一 id 重复出现也只算一次
            """{"type":"assistant","message":{"id":"m1","role":"assistant","content":[{"type":"tool_use","id":"t1","name":"mcp__imux_code__file_outline"}]}}""",
            """{"type":"assistant","message":{"id":"m2","role":"assistant","content":[{"type":"tool_use","id":"t2","name":"mcp__idea__read_file"},{"type":"tool_use","id":"t3","name":"Bash"}]}}""",
            // 子代理的调用不计入主线，单独记到子代理
            """{"type":"assistant","isSidechain":true,"message":{"id":"m3","role":"assistant","content":[{"type":"tool_use","id":"t4","name":"mcp__idea__read_file"}]}}""",
        )
        val claudeUsage = sessionUsage(AgentType.CLAUDE, claude.asSequence())
        assertEquals(mapOf("imux_code" to 1, "idea" to 1), claudeUsage.mcpCalls)
        assertEquals(mapOf("idea" to 1), claudeUsage.subagentMcpCalls)
        assertEquals(mapOf("mcp__imux_code__file_outline" to 1, "mcp__idea__read_file" to 1, "Bash" to 1), claudeUsage.toolCalls)
        assertEquals(mapOf("mcp__idea__read_file" to 1), claudeUsage.subagentToolCalls)

        val codex = listOf(
            """{"type":"response_item","payload":{"type":"function_call","name":"report_progress","namespace":"mcp__imux_session","call_id":"c1"}}""",
            """{"type":"response_item","payload":{"type":"function_call","name":"report_progress","namespace":"mcp__imux_session","call_id":"c2"}}""",
            """{"type":"response_item","payload":{"type":"function_call","name":"exec_command","call_id":"c3"}}""",
            """{"type":"response_item","payload":{"type":"custom_tool_call","name":"apply_patch","call_id":"c4"}}""",
            """{"type":"response_item","payload":{"type":"custom_tool_call_output","name":"apply_patch"}}""",
        )
        val codexUsage = sessionUsage(AgentType.CODEX, (codex + codex).asSequence())
        assertEquals(mapOf("imux_session" to 2), codexUsage.mcpCalls)
        assertEquals(mapOf("mcp__imux_session__report_progress" to 2, "exec_command" to 1, "apply_patch" to 1),
            codexUsage.toolCalls)

        val pi = listOf(
            """{"type":"message","message":{"role":"assistant","content":[{"type":"toolCall","id":"p1","name":"mcp__imux_mobile__send_file"},{"type":"toolCall","id":"p2","name":"bash"}]}}""",
        )
        val piUsage = sessionUsage(AgentType.PI, (pi + pi).asSequence())
        assertEquals(mapOf("imux_mobile" to 1), piUsage.mcpCalls)
        assertEquals(mapOf("mcp__imux_mobile__send_file" to 1, "bash" to 1), piUsage.toolCalls)
        assertEquals(null, piUsage.skillCalls)
    }

    @Test fun `Claude 按技能名区分主线与子代理并去掉跨文件副本`() {
        val root = java.nio.file.Files.createTempDirectory("imux-skills")
        try {
            val main = root.resolve("s.jsonl")
            fun skill(id: String, name: String, side: Boolean = false) =
                """{"type":"assistant","isSidechain":$side,"message":{"role":"assistant","content":[{"type":"tool_use","id":"$id","name":"Skill","input":{"skill":"$name"}}]}}"""
            val read = claudeCall("r", "mcp__idea__read_file")
            java.nio.file.Files.write(main, listOf(skill("a", "build"), skill("a", "build"),
                skill("b", "plugin:review", true), read))
            val dir = java.nio.file.Files.createDirectories(root.resolve("s/subagents"))
            java.nio.file.Files.write(dir.resolve("agent-a.jsonl"),
                listOf(skill("b", "plugin:review"), read, skill("c", "plugin:review")))
            val usage = readSessionUsage(AgentType.CLAUDE, main) {}
            assertEquals(mapOf("Skill" to 1), usage.toolCalls)
            assertEquals(mapOf("build" to 1), usage.skillCalls)
            assertEquals(mapOf("Skill" to 2, "mcp__idea__read_file" to 1), usage.subagentToolCalls)
            assertEquals(mapOf("plugin:review" to 2), usage.subagentSkillCalls)
            assertEquals(mapOf("idea" to 1), usage.subagentMcpCalls)
        } finally { root.toFile().deleteRecursively() }
    }

    private fun claudeCall(id: String, tool: String) =
        """{"type":"assistant","isSidechain":true,"message":{"id":"m$id","role":"assistant","content":[{"type":"tool_use","id":"$id","name":"$tool"}]}}"""

    private fun codexCall(id: String, server: String) =
        """{"type":"response_item","payload":{"type":"function_call","name":"x","namespace":"mcp__$server","call_id":"$id"}}"""

    private fun codexSpawn(vararg children: String) =
        """{"type":"event_msg","payload":{"type":"item_completed","item":{"type":"CollabAgentToolCall","tool":"spawn_agent","receiver_thread_ids":[${children.joinToString(",") { "\"$it\"" }}]}}}"""

    @Test fun `Claude 子代理目录里的调用单独计数且不混进主线`() {
        val root = java.nio.file.Files.createTempDirectory("imux-claude-sub")
        try {
            val main = root.resolve("s1.jsonl")
            java.nio.file.Files.writeString(main, claudeMainCall("t0", "mcp__imux_session__report_progress"))
            val sub = java.nio.file.Files.createDirectories(root.resolve("s1/subagents"))
            java.nio.file.Files.writeString(sub.resolve("agent-a.jsonl"),
                claudeCall("t1", "mcp__imux_code__find_references") + "\n" + claudeCall("t2", "mcp__imux_code__file_outline"))
            java.nio.file.Files.writeString(sub.resolve("agent-b.jsonl"), claudeCall("t3", "mcp__idea__search_symbol"))
            // 元数据文件不是记录，不能当成子代理读
            java.nio.file.Files.writeString(sub.resolve("agent-a.meta.json"), claudeCall("t4", "mcp__idea__read_file"))
            val usage = readSessionUsage(AgentType.CLAUDE, main) {}
            assertEquals(mapOf("imux_session" to 1), usage.mcpCalls)
            assertEquals(mapOf("imux_code" to 2, "idea" to 1), usage.subagentMcpCalls)
        } finally { root.toFile().deleteRecursively() }
    }

    private fun claudeMainCall(id: String, tool: String) =
        """{"type":"assistant","message":{"id":"m$id","role":"assistant","content":[{"type":"tool_use","id":"$id","name":"$tool"}]}}"""

    @Test fun `Codex 顺着派生记录逐层统计子线程且不看主会话之前的日期`() {
        val root = java.nio.file.Files.createTempDirectory("imux-codex-sub")
        try {
            fun day(d: String) = java.nio.file.Files.createDirectories(root.resolve("2026/12/$d"))
            val parentId = "00000000-0000-0000-0000-000000000001"
            val childId = "00000000-0000-0000-0000-000000000002"
            val grandId = "00000000-0000-0000-0000-000000000003"
            val strayId = "00000000-0000-0000-0000-000000000004"
            val main = day("06").resolve("rollout-2026-12-06T09-00-00-$parentId.jsonl")
            java.nio.file.Files.writeString(main, codexCall("c0", "imux_session") + "\n" + codexSpawn(childId, strayId))
            java.nio.file.Files.writeString(day("06").resolve("rollout-2026-12-06T09-10-00-$childId.jsonl"),
                codexCall("c0", "imux_session") + "\n" + codexCall("c1", "imux_code") + "\n" + codexSpawn(grandId))
            // 孙线程跨天创建，也要找到
            java.nio.file.Files.writeString(day("07").resolve("rollout-2026-12-07T00-10-00-$grandId.jsonl"), codexCall("c2", "idea"))
            // 早于主会话的日期目录不看：即使 id 对得上也不算
            java.nio.file.Files.writeString(day("05").resolve("rollout-2026-12-05T09-00-00-$strayId.jsonl"), codexCall("c3", "idea"))
            val usage = readSessionUsage(AgentType.CODEX, main) {}
            assertEquals(mapOf("imux_session" to 1), usage.mcpCalls)
            assertEquals(mapOf("imux_code" to 1, "idea" to 1), usage.subagentMcpCalls)
            assertEquals(mapOf("mcp__imux_session__x" to 1), usage.toolCalls)
            assertEquals(mapOf("mcp__imux_code__x" to 1, "mcp__idea__x" to 1), usage.subagentToolCalls)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `Pi 不统计子代理即使旁边有同名的子代理目录`() {
        val root = java.nio.file.Files.createTempDirectory("imux-pi-sub")
        try {
            val main = root.resolve("s1.jsonl")
            java.nio.file.Files.writeString(main,
                """{"type":"message","message":{"role":"assistant","content":[{"type":"toolCall","id":"p1","name":"mcp__imux_mobile__send_file"}]}}""")
            val sub = java.nio.file.Files.createDirectories(root.resolve("s1/subagents"))
            java.nio.file.Files.writeString(sub.resolve("agent-a.jsonl"),
                """{"type":"message","message":{"role":"assistant","content":[{"type":"toolCall","id":"p2","name":"mcp__idea__read_file"}]}}""")
            val usage = readSessionUsage(AgentType.PI, main) {}
            assertEquals(mapOf("imux_mobile" to 1), usage.mcpCalls)
            assertEquals(emptyMap<String, Int>(), usage.subagentMcpCalls)
            assertEquals(emptyMap<String, Int>(), usage.subagentToolCalls)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `Codex 里 IDEA MCP 的两份（idea 与 idea_more）调用次数和工具名都记在 idea 名下`() {
        val codex = listOf(
            """{"type":"response_item","payload":{"type":"function_call","name":"search_symbol","namespace":"mcp__idea","call_id":"c1"}}""",
            """{"type":"response_item","payload":{"type":"function_call","name":"xdebug_get_debugger_status","namespace":"mcp__idea_more","call_id":"c2"}}""",
        )
        val usage = sessionUsage(AgentType.CODEX, codex.asSequence())
        assertEquals(mapOf("idea" to 2), usage.mcpCalls)
        assertEquals(mapOf("mcp__idea__search_symbol" to 1, "mcp__idea__xdebug_get_debugger_status" to 1), usage.toolCalls)
        assertEquals("idea", mcpServerOf("mcp__idea_more__xdebug_get_debugger_status"))
    }

    @Test fun `Claude 的直接调用和按需调用合并到 IDEA 并保留工具明细`() {
        val usage = sessionUsage(AgentType.CLAUDE, sequenceOf(
            """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"a","name":"mcp__idea__lint_files"}]}}""",
            """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"b","name":"mcp__idea_more__analyze_calls"}]}}""",
        ))
        assertEquals(mapOf("idea" to 2), usage.mcpCalls)
        assertEquals(mapOf("mcp__idea__lint_files" to 1, "mcp__idea__analyze_calls" to 1), usage.toolCalls)
    }

    @Test fun `工具名认不出服务名时不计数`() {
        assertEquals(null, mcpServerOf("mcp__idea"))
        assertEquals(null, mcpServerOf("Bash"))
        assertEquals("idea", mcpServerOf("read_file", "mcp__idea"))
        assertEquals("plugin_context7_context7", mcpServerOf("mcp__plugin_context7_context7__query-docs"))
    }

    @Test fun `Claude 压缩上下文后、下一次请求前，弹窗按压缩后的大小算`() {
        val request = """{"type":"assistant","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"output_tokens":8,"cache_read_input_tokens":500000,"cache_creation_input_tokens":0}}}"""
        val compact = """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:05:00Z","compactMetadata":{"preTokens":500010,"postTokens":21824}}"""
        assertEquals(21_824L, sessionUsage(AgentType.CLAUDE, sequenceOf(request, compact)).last)
        val after = request.replace("m1", "m2").replace("500000", "30000")
        assertEquals("压缩后又发了请求，就按那次请求", 30_002L, sessionUsage(AgentType.CLAUDE, sequenceOf(request, compact, after)).last)
    }

    @Test fun `Codex 新用量记录没写窗口时，弹窗不拿上一条的窗口去算占比`() {
        fun count(last: Int, window: Int?) =
            """{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":${last * 2}},"last_token_usage":{"total_tokens":$last}${window?.let { ",\"model_context_window\":$it" }.orEmpty()}}}}"""
        val usage = sessionUsage(AgentType.CODEX, sequenceOf(count(100_000, 272_000), count(150_000, null)))
        assertEquals(150_000L, usage.last)
        assertEquals("窗口不知道，弹窗不显示占比", null, usage.window)
        val both = sessionUsage(AgentType.CODEX, sequenceOf(count(100_000, 272_000), count(150_000, 400_000)))
        assertEquals("同一条记录里写了窗口就用它", 400_000L, both.window)
    }

    @Test fun `用量全为零的失败回复不算最近一次请求，Claude Code 和 Pi 都一样`() {
        val claudeReal = """{"type":"assistant","message":{"role":"assistant","id":"m1","model":"claude-opus-5-5","usage":{"input_tokens":1200,"output_tokens":30,"cache_read_input_tokens":80000}}}"""
        val claudeFailed = """{"type":"assistant","message":{"role":"assistant","id":"m2","model":"claude-opus-5-5","usage":{"input_tokens":0,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}}"""
        val claude = sessionUsage(AgentType.CLAUDE, sequenceOf(claudeReal, claudeFailed))
        assertEquals("Claude Code：仍是失败前那次的上下文", 81200L, claude.last)
        val piReal = """{"type":"message","id":"a","message":{"role":"assistant","provider":"openai","model":"gpt-5.6","usage":{"input":100,"output":10,"cacheRead":5000,"cacheWrite":0,"totalTokens":5110}}}"""
        val piFailed = """{"type":"message","id":"b","message":{"role":"assistant","provider":"openai","model":"gpt-5.6","stopReason":"error","usage":{"input":0,"output":0,"cacheRead":0,"cacheWrite":0,"totalTokens":0}}}"""
        val pi = sessionUsage(AgentType.PI, sequenceOf(piReal, piFailed))
        assertEquals("Pi：仍是失败前那次的用量", 5110L, pi.last)
    }
}
