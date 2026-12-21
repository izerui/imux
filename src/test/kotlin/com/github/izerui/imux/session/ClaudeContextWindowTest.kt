package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class ClaudeContextWindowTest {
    @Test fun `当前各型号是 100 万窗口`() {
        listOf("claude-opus-5-5", "claude-opus-5", "claude-opus-4-8", "claude-opus-4-6", "claude-sonnet-5-5", "claude-sonnet-4-6",
            "claude-haiku-5-5", "claude-fable-5-2", "claude-mythos-5-1").forEach {
            assertEquals(it, 1_000_000L, claudeContextWindow(it))
        }
    }

    @Test fun `Haiku 4_5 和更早的型号是 20 万窗口，带日期的名字也认得`() {
        listOf("claude-haiku-4-5", "claude-haiku-4-5-20251001", "claude-opus-4-5", "claude-sonnet-4-5-20250929",
            "claude-sonnet-4-20250514", "claude-opus-4-1", "claude-3-5-sonnet-20241022", "claude-3-opus-20240229").forEach {
            assertEquals(it, 200_000L, claudeContextWindow(it))
        }
    }

    @Test fun `带 1m 后缀的按 100 万`() {
        assertEquals(1_000_000L, claudeContextWindow("claude-sonnet-4-5[1m]"))
    }

    @Test fun `认不出的模型不给窗口`() {
        assertNull(claudeContextWindow("glm-4.6"))
        assertNull(claudeContextWindow(null))
        assertNull(claudeContextWindow("<synthetic>"))
    }

    private fun claudeRow(model: String, tokens: Int, sidechain: Boolean = false) =
        """{"type":"assistant","isSidechain":$sidechain,"timestamp":"2026-12-15T10:00:00Z","message":{"role":"assistant","model":"$model","usage":{"input_tokens":$tokens,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}}"""

    @Test fun `图标组的 Claude 上下文占比取主对话最后一次请求，子代理不算，认不出模型就不给`() {
        val file = Files.createTempFile("imux-context", ".jsonl")
        try {
            Files.writeString(file, claudeRow("claude-opus-5-5", 90_000) + "\n" + claudeRow("claude-opus-5-5", 500_000, sidechain = true) + "\n")
            assertEquals(0.09, readContextFraction(AgentType.CLAUDE, file)!!, 1e-9)
            Files.writeString(file, claudeRow("claude-haiku-4-5", 100_000) + "\n")
            assertEquals(0.5, readContextFraction(AgentType.CLAUDE, file)!!, 1e-9)
            Files.writeString(file, claudeRow("private-unknown", 100_000) + "\n")
            assertNull(readContextFraction(AgentType.CLAUDE, file))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /** 搭一个 Claude Code 配置目录：<home>/projects/p/t.jsonl，配置写在 <home>/settings.json。 */
    private fun withHome(settings: String, body: (java.nio.file.Path) -> Unit) {
        val home = Files.createTempDirectory("imux-claude-home")
        try {
            Files.writeString(home.resolve("settings.json"), settings)
            val transcript = Files.createDirectories(home.resolve("projects/p")).resolve("t.jsonl")
            Files.writeString(transcript, "")
            body(transcript)
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test fun `CLI 配置里把模型映射成带 1M 的名字时按 100 万，没写的照模型表`() {
        withHome("""{"env":{"ANTHROPIC_DEFAULT_SONNET_MODEL":"claude-sonnet-4-5[1M]"}}""") { t ->
            assertEquals("配置写了 [1M]", 1_000_000L, claudeSessionWindow(t, "claude-sonnet-4-5", null))
            assertEquals("配置没写的模型照模型表", 200_000L, claudeSessionWindow(t, "claude-opus-4-5", null))
        }
    }

    @Test fun `CLI 配置里用家族别名写 1m 时，同家族的模型都按 100 万`() {
        withHome("""{"model":"opus[1m]"}""") { t ->
            assertEquals(1_000_000L, claudeSessionWindow(t, "claude-opus-4-5-20251101", null))
            assertEquals(200_000L, claudeSessionWindow(t, "claude-sonnet-4-5", null))
        }
    }

    @Test fun `项目自己的 claude 配置也算`() {
        withHome("{}") { t ->
            val project = Files.createTempDirectory("imux-project")
            try {
                Files.createDirectories(project.resolve(".claude"))
                Files.writeString(project.resolve(".claude/settings.local.json"), """{"env":{"ANTHROPIC_MODEL":"claude-sonnet-4-5[1m]"}}""")
                assertEquals(1_000_000L, claudeSessionWindow(t, "claude-sonnet-4-5", project.toString()))
                assertEquals("不传工作目录就读不到项目配置", 200_000L, claudeSessionWindow(t, "claude-sonnet-4-5", null))
            } finally {
                project.toFile().deleteRecursively()
            }
        }
    }

    @Test fun `配置文件坏了或不存在时照模型表`() {
        withHome("not json") { t -> assertEquals(1_000_000L, claudeSessionWindow(t, "claude-opus-5-5", null)) }
    }

    @Test fun `图标组的 Claude 占比在压缩后按压缩后的大小，且不含输出`() {
        val file = Files.createTempFile("imux-context", ".jsonl")
        try {
            val request = """{"type":"assistant","timestamp":"2026-12-15T10:00:00Z","message":{"role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":0,"output_tokens":50000,"cache_read_input_tokens":500000,"cache_creation_input_tokens":0}}}"""
            Files.writeString(file, request + "\n")
            assertEquals("不含 5 万输出", 0.5, readContextFraction(AgentType.CLAUDE, file)!!, 1e-9)
            val compact = """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:05:00Z","compactMetadata":{"preTokens":550000,"postTokens":20000}}"""
            Files.writeString(file, request + "\n" + compact + "\n")
            assertEquals("压缩后", 0.02, readContextFraction(AgentType.CLAUDE, file)!!, 1e-9)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `换模型后请求失败再压缩时，图标组按上次有效请求的模型窗口算压缩后的占比，与弹窗一致`() {
        val file = Files.createTempFile("imux-claude-fail-compact", ".jsonl")
        try {
            val ok = """{"type":"assistant","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":2,"output_tokens":8,"cache_read_input_tokens":500000,"cache_creation_input_tokens":0}}}"""
            // 换成 20 万窗口的旧模型，请求失败：用量全为零
            val failed = """{"type":"assistant","timestamp":"2026-12-15T10:02:00Z","message":{"id":"m2","role":"assistant","model":"claude-haiku-4-5","usage":{"input_tokens":0,"output_tokens":0,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}}"""
            val compact = """{"type":"system","subtype":"compact_boundary","timestamp":"2026-12-15T10:05:00Z","compactMetadata":{"preTokens":500010,"postTokens":20000}}"""
            Files.writeString(file, listOf(ok, failed, compact).joinToString("\n", postfix = "\n"))
            assertEquals("按 100 万窗口：2%", 0.02, readContextFraction(AgentType.CLAUDE, file)!!, 1e-9)
            val usage = readSessionUsage(AgentType.CLAUDE, file) {}
            assertEquals("弹窗同样是 2 万 ÷ 100 万", 0.02, usage.last!!.toDouble() / usage.window!!, 1e-9)
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun `请求之后切到子目录时，小表和弹窗都按请求那一行的工作目录读项目配置`() {
        withHome("{}") { t ->
            val project = Files.createTempDirectory("imux-project-root")
            try {
                Files.createDirectories(project.resolve(".claude"))
                Files.writeString(project.resolve(".claude/settings.json"), """{"env":{"ANTHROPIC_MODEL":"claude-sonnet-4-5[1m]"}}""")
                val sub = Files.createDirectories(project.resolve("sub"))
                val request = """{"type":"assistant","cwd":"$project","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-sonnet-4-5","usage":{"input_tokens":0,"output_tokens":5,"cache_read_input_tokens":100000,"cache_creation_input_tokens":0}}}"""
                val later = """{"type":"user","cwd":"$sub","timestamp":"2026-12-15T10:01:00Z","message":{"role":"user","content":"cd sub"}}"""
                Files.writeString(t, listOf(request, later).joinToString("\n", postfix = "\n"))
                assertEquals("小表：10 万 ÷ 100 万", 0.1, readContextFraction(AgentType.CLAUDE, t)!!, 1e-9)
                val usage = readSessionUsage(AgentType.CLAUDE, t) {}
                assertEquals("弹窗也读到项目根目录的 [1m]，窗口 100 万", 1_000_000L, usage.window)
            } finally {
                project.toFile().deleteRecursively()
            }
        }
    }

    @Test fun `最新一次请求没写工作目录时，小表和弹窗都不沿用上一条请求的目录`() {
        withHome("{}") { t ->
            val project = Files.createTempDirectory("imux-project-old")
            try {
                Files.createDirectories(project.resolve(".claude"))
                Files.writeString(project.resolve(".claude/settings.json"), """{"env":{"ANTHROPIC_MODEL":"claude-sonnet-4-5[1m]"}}""")
                val first = """{"type":"assistant","cwd":"$project","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-sonnet-4-5","usage":{"input_tokens":0,"output_tokens":5,"cache_read_input_tokens":50000,"cache_creation_input_tokens":0}}}"""
                val latest = """{"type":"assistant","timestamp":"2026-12-15T10:05:00Z","message":{"id":"m2","role":"assistant","model":"claude-sonnet-4-5","usage":{"input_tokens":0,"output_tokens":5,"cache_read_input_tokens":100000,"cache_creation_input_tokens":0}}}"""
                Files.writeString(t, listOf(first, latest).joinToString("\n", postfix = "\n"))
                assertEquals("小表：10 万 ÷ 20 万", 0.5, readContextFraction(AgentType.CLAUDE, t)!!, 1e-9)
                val usage = readSessionUsage(AgentType.CLAUDE, t) {}
                assertEquals("弹窗同样按 20 万", 200_000L, usage.window)
                assertEquals(0.5, usage.last!!.toDouble() / usage.window!!, 1e-9)
            } finally {
                project.toFile().deleteRecursively()
            }
        }
    }

    @Test fun `最新一次请求没写模型名时，小表和弹窗都不显示占比，也不把上一款模型当成当前模型`() {
        val file = Files.createTempFile("imux-claude-nomodel", ".jsonl")
        try {
            val first = """{"type":"assistant","timestamp":"2026-12-15T10:00:00Z","message":{"id":"m1","role":"assistant","model":"claude-opus-5-5","usage":{"input_tokens":0,"output_tokens":5,"cache_read_input_tokens":50000,"cache_creation_input_tokens":0}}}"""
            val latest = """{"type":"assistant","timestamp":"2026-12-15T10:05:00Z","message":{"id":"m2","role":"assistant","usage":{"input_tokens":0,"output_tokens":5,"cache_read_input_tokens":100000,"cache_creation_input_tokens":0}}}"""
            Files.writeString(file, listOf(first, latest).joinToString("\n", postfix = "\n"))
            assertNull("小表不显示占比", readContextFraction(AgentType.CLAUDE, file))
            val usage = readSessionUsage(AgentType.CLAUDE, file) {}
            assertNull("弹窗不知道窗口，同样不显示占比", usage.window)
            assertNull("也不把上一款模型当成当前模型显示", usage.model)
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
