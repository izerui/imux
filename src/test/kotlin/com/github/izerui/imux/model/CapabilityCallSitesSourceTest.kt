package com.github.izerui.imux.model

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 适配层阶段一把这些文件里「是不是某一家」的判断换成了 [AgentType] 上的能力开关。
 * 这里钉住每个文件剩下的点名判断数量：有人顺手写回 `== AgentType.X`，新智能体就会悄悄落进某一家的分支。
 *
 * 剩下的都归属后续阶段（见 docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md 第六节）：
 * - `AgentCommand.kt` 7 处：启动命令拼装，阶段三；
 * - `SessionInfoCapabilities.kt` 1 处：认 Claude 的 `Skill` 工具名，属记录格式，阶段二；
 * - `SessionMonitor.kt` 2 处：Pi 恢复判断与 Codex 会话文件，阶段四。
 * 后续阶段处理掉一处，就把这里的数字减一。
 *
 * 守不住的：只扫下面列出的文件；只认 `== / != AgentType.X`，认不出 `AgentType.X == agentType`、
 * `when (agentType) { AgentType.X -> }` 这类写法；只比数量，同一文件里删一处又加一处数量不变也测不出。
 */
class CapabilityCallSitesSourceTest {
    private val namedComparison =
        Regex("""(==|!=)\s*(com\.github\.izerui\.imux\.model\.)?AgentType\.(CLAUDE|CODEX|PI)\b""")

    private fun remaining(path: String): Int =
        namedComparison.findAll(SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()

    @Test
    fun `能力开关替换过的每个文件，点名判断只剩归属后续阶段的那几处`() {
        assertEquals(0, remaining("keepalive/CacheKeepaliveLaunchContributor.kt"))
        assertEquals(0, remaining("sessiontools/SessionMcpService.kt"))
        assertEquals(0, remaining("terminal/PromptCacheReminder.kt"))
        assertEquals(0, remaining("terminal/AgentTerminalFileEditor.kt"))
        assertEquals(0, remaining("bridge/terminal/ImuxTerminalSessionPort.kt"))
        assertEquals(0, remaining("bridge/ui/PhoneHelpDialog.kt"))
        assertEquals(0, remaining("sessiontools/SessionLaunchContributor.kt"))
        assertEquals(0, remaining("bridge/mcp/MobileLaunchContributor.kt"))
        assertEquals(0, remaining("code/CodeToolsLease.kt"))
        assertEquals(0, remaining("terminal/TerminalHost.kt"))
        assertEquals(0, remaining("peer/PeerCoordinator.kt"))
        assertEquals(0, remaining("turn/TurnWatcher.kt"))
        assertEquals(0, remaining("launch/IdeaMcpSupport.kt"))
        assertEquals(0, remaining("agent/OneShotAgentCommand.kt"))
        assertEquals(7, remaining("launch/AgentCommand.kt"))
        assertEquals(1, remaining("terminal/SessionInfoCapabilities.kt"))
        assertEquals(2, remaining("monitor/SessionMonitor.kt"))
    }
}
