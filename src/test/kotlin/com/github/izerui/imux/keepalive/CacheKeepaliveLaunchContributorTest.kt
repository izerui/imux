package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class CacheKeepaliveLaunchContributorTest {
    private val mod = Path.of("/plugins/imux/claude-mods/imux-cache-keepalive")

    @Test
    fun `Claude 会话带上 mod 目录`() {
        assertEquals(listOf(mod), keepaliveModDirs(mod, otherWarmer = null))
    }

    @Test
    fun `Pi 和 Codex 会话什么都不加，也不登记保温状态`() {
        assertNull(KeepaliveFormat.forAgent(AgentType.PI))
        assertNull(KeepaliveFormat.forAgent(AgentType.CODEX))
        val prepare = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveLaunchContributor.kt")
            .bodyAfter("override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution", '{')
        val early = prepare.indexOf("val format = KeepaliveFormat.forAgent(agentType) ?: return TerminalLaunchContribution()")
        assertTrue("不支持保温的智能体先返回", early >= 0 && early < prepare.indexOf("launched("))
    }

    @Test
    fun `检测到别的保温插件时不加 mod`() {
        assertEquals(emptyList<Path>(), keepaliveModDirs(mod, otherWarmer = "cache-warmer"))
    }

    @Test
    fun `找不到打包的 mod 目录时不加`() {
        assertEquals(emptyList<Path>(), keepaliveModDirs(null, otherWarmer = null))
    }

    /** 终端层看开关决定有没有保温按钮，保温服务看接法：两边对不上，就会有按钮没续问器，或有续问器没按钮。 */
    @Test
    fun `有保温开关的智能体都有保温接法，没开关的都没有`() {
        assertNotNull(KeepaliveFormat.forAgent(AgentType.CLAUDE))
        assertTrue(AgentType.CLAUDE.supportsCacheKeepalive)
        AgentType.entries.forEach { agent ->
            assertEquals(agent.name, agent.supportsCacheKeepalive, KeepaliveFormat.forAgent(agent) != null)
        }
    }
}
