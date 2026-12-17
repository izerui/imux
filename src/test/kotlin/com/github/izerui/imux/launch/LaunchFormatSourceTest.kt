package com.github.izerui.imux.launch

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 启动与后台调用的按家差异收进 `AgentLaunchFormat` / `BackgroundCommandFormat` 之后，使用它们的文件不再点名智能体，
 * Format 所在文件只剩工厂里每家一处。数的是 `AgentType.CLAUDE / CODEX / PI / FREEHAND` 出现的次数（注释已剥掉），不比位置；
 * `import` 常量后直接写 `CLAUDE` 之类能绕过它，靠审查把关。
 * 见 docs/superpowers/plans/2026-12-16-agent-adapter-phase3-launch.md。
 */
class LaunchFormatSourceTest {
    private val named = Regex("""AgentType\.(CLAUDE|CODEX|PI|FREEHAND)\b""")

    private fun named(path: String): Int =
        named.findAll(SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()

    @Test
    fun `启动与后台调用的每个文件，点名智能体的次数钉在约定值`() {
        assertEquals(4, named("launch/AgentLaunchFormat.kt"))
        assertEquals(0, named("launch/AgentCommand.kt"))
        assertEquals(4, named("agent/BackgroundCommandFormat.kt"))
        assertEquals(0, named("agent/OneShotAgentCommand.kt"))
        assertEquals(0, named("peer/PeerCli.kt"))
        assertEquals(0, named("agent/OneShotAgentRunner.kt"))
        assertEquals(4, named("session/SessionTitleFormat.kt"))
        assertEquals(0, named("session/SessionTitleRegenerator.kt"))
        // 工厂 3 处 + Codex 专用对话类里调用 runOneShotAgent(AgentType.CODEX, …) 1 处
        assertEquals(6, named("agent/AgentConversation.kt"))
    }
}
