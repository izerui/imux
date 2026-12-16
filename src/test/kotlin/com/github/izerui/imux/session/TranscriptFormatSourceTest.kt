package com.github.izerui.imux.session

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 读会话记录的代码按用途收进各家的 `XxxFormat.forAgent` 之后，使用记录的文件不再点名智能体，
 * 各 Format 所在文件只剩工厂里的三处（加智能体时编译器逼着补的那三行）。
 * 有人顺手在上层写回 `AgentType.X`，新智能体就会悄悄按某一家的格式去读。
 *
 * 只数 `AgentType.CLAUDE / CODEX / PI` 出现的次数（注释已由 [SourceCode.normalized] 剥掉），不比位置；
 * `import` 常量后直接写 `CLAUDE`、或按 `agent.name` 比较都能绕过它，靠审查把关。
 * 见 docs/superpowers/plans/2026-12-16-agent-adapter-phase2-transcript-formats.md。
 */
class TranscriptFormatSourceTest {
    private val named = Regex("""AgentType\.(CLAUDE|CODEX|PI)\b""")

    private fun named(path: String): Int =
        named.findAll(SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()

    @Test
    fun `读记录的每个文件，点名智能体的次数钉在约定值`() {
        assertEquals(3, named("session/ConversationRecordFormat.kt"))
        assertEquals(0, named("session/SessionTranscript.kt"))
        assertEquals(0, named("session/NavigationTranscriptIndex.kt"))
        assertEquals(0, named("peer/PeerCoordinator.kt"))
        assertEquals(3, named("overview/report/TranscriptFacts.kt"))
        // 工厂 3 + tokenUsageRoots 3（各家会话目录在哪，归阶段四「会话库」）
        assertEquals(6, named("session/TokenUsageLedger.kt"))
        assertEquals(3, named("session/PromptCacheEstimate.kt"))
        assertEquals(3, named("session/SessionUsage.kt"))
        assertEquals(0, named("terminal/SessionInfoCapabilities.kt"))
    }

    @Test
    fun `汇总报告的提取函数本身不点名智能体`() {
        val body = SourceCode("src/main/kotlin/com/github/izerui/imux/overview/report/TranscriptFacts.kt")
            .bodyAfter("internal fun transcriptFacts(", '{')
        assertEquals(0, named.findAll(body).count())
    }
}
