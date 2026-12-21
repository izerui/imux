package com.github.izerui.imux.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 能力开关对三家的取值必须与替换前的点名判断逐一相同：写错一家，那一家的界面或注入就会变样。
 */
class AgentCapabilitiesTest {
    @Test
    fun `缓存保温开关只对 Claude 与 Freehand 打开`() {
        assertTrue(AgentType.CLAUDE.supportsCacheKeepalive)
        assertFalse(AgentType.CODEX.supportsCacheKeepalive)
        assertFalse(AgentType.PI.supportsCacheKeepalive)
        assertTrue(AgentType.FREEHAND.supportsCacheKeepalive)
    }

    @Test
    fun `三家的审查菜单开关只对 Codex 打开`() {
        assertFalse(AgentType.CLAUDE.hasReviewMenu)
        assertTrue(AgentType.CODEX.hasReviewMenu)
        assertFalse(AgentType.PI.hasReviewMenu)
    }

    @Test
    fun `三家的手机答复权限开关只对 Claude 打开`() {
        assertTrue(AgentType.CLAUDE.answersPermissionsFromPhone)
        assertFalse(AgentType.CODEX.answersPermissionsFromPhone)
        assertFalse(AgentType.PI.answersPermissionsFromPhone)
    }

    @Test
    fun `三家的设置文件钩子开关只对 Claude 打开`() {
        assertTrue(AgentType.CLAUDE.hooksViaSettings)
        assertFalse(AgentType.CODEX.hooksViaSettings)
        assertFalse(AgentType.PI.hooksViaSettings)
    }

    @Test
    fun `三家的扩展脚本登记服务开关只对 Pi 打开`() {
        assertFalse(AgentType.CLAUDE.mcpViaExtension)
        assertFalse(AgentType.CODEX.mcpViaExtension)
        assertTrue(AgentType.PI.mcpViaExtension)
    }

    @Test
    fun `三家的状态上报通道开关只对 Pi 打开`() {
        assertFalse(AgentType.CLAUDE.hasSessionReportChannel)
        assertFalse(AgentType.CODEX.hasSessionReportChannel)
        assertTrue(AgentType.PI.hasSessionReportChannel)
    }

    @Test
    fun `三家的等待输入检测开关只对 Codex 打开`() {
        assertFalse(AgentType.CLAUDE.detectsInputWaiting)
        assertTrue(AgentType.CODEX.detectsInputWaiting)
        assertFalse(AgentType.PI.detectsInputWaiting)
    }

    @Test
    fun `三家的启动指定会话编号开关对 Claude 与 Pi 打开`() {
        assertTrue(AgentType.CLAUDE.acceptsSessionIdAtLaunch)
        assertFalse(AgentType.CODEX.acceptsSessionIdAtLaunch)
        assertTrue(AgentType.PI.acceptsSessionIdAtLaunch)
    }

    @Test
    fun `三家的单独盯会话文件开关只对 Codex 打开`() {
        assertFalse(AgentType.CLAUDE.watchesSessionFileDirectly)
        assertTrue(AgentType.CODEX.watchesSessionFileDirectly)
        assertFalse(AgentType.PI.watchesSessionFileDirectly)
    }

    /**
     * 运行态文件只有 Claude 一种读法（总调度整体按 Claude 的格式读），没按家拆开。别家把这个开关设成真，
     * 就会被当成「状态由运行态文件判定」而不再从会话文件推断轮次，结果哪条路都看不到它在跑。要放开先把读取按家拆开，再改这里。
     */
    @Test
    fun `运行态文件开关只有 Claude 能开，新智能体不能直接打开`() {
        assertTrue(AgentType.CLAUDE.hasRuntimeStatusFile)
        AgentType.entries.filter { it.name != "CLAUDE" }.forEach { agent ->
            assertFalse(agent.name, agent.hasRuntimeStatusFile)
        }
    }

    @Test
    fun `三家都有压缩命令`() {
        assertTrue(AgentType.CLAUDE.hasCompactCommand)
        assertTrue(AgentType.CODEX.hasCompactCommand)
        assertTrue(AgentType.PI.hasCompactCommand)
    }

    @Test
    fun `三家都能在 Windows 上用`() {
        assertTrue(AgentType.CLAUDE.runsOnWindows)
        assertTrue(AgentType.CODEX.runsOnWindows)
        assertTrue(AgentType.PI.runsOnWindows)
    }

    @Test
    fun `四家交给模型的 MCP 工具：Claude、Codex、Pi 常用的加工具搜索，Freehand 常用的加命令`() {
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, AgentType.CLAUDE.mcpToolListing)
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, AgentType.CODEX.mcpToolListing)
        assertEquals(McpToolListing.COMMON_THEN_SEARCH, AgentType.PI.mcpToolListing)
        assertEquals(McpToolListing.COMMON_THEN_COMMAND, AgentType.FREEHAND.mcpToolListing)
    }

    @Test
    fun `三家都随时认得出在跑哪个会话`() {
        assertFalse(AgentType.CLAUDE.claimableOnlyWhileWorking)
        assertFalse(AgentType.CODEX.claimableOnlyWhileWorking)
        assertFalse(AgentType.PI.claimableOnlyWhileWorking)
    }
}
