package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class CacheKeepaliveLaunchContributorTest {
    private val mod = Path.of("/plugins/imux/claude-mods/imux-cache-keepalive")

    @Test
    fun `Claude 会话带上 mod 目录`() {
        assertEquals(listOf(mod), keepaliveModDirs(AgentType.CLAUDE, mod, otherWarmer = null))
    }

    @Test
    fun `Pi 和 Codex 会话什么都不加，也不登记保温状态`() {
        assertEquals(emptyList<Path>(), keepaliveModDirs(AgentType.PI, mod, otherWarmer = null))
        assertEquals(emptyList<Path>(), keepaliveModDirs(AgentType.CODEX, mod, otherWarmer = null))
        val prepare = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveLaunchContributor.kt")
            .bodyAfter("override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution", '{')
        val early = prepare.indexOf("if (!agentType.supportsCacheKeepalive) return TerminalLaunchContribution()")
        assertTrue("不支持保温的智能体先返回", early >= 0 && early < prepare.indexOf("launched("))
    }

    @Test
    fun `检测到别的保温插件时不加 mod`() {
        assertEquals(emptyList<Path>(), keepaliveModDirs(AgentType.CLAUDE, mod, otherWarmer = "cache-warmer"))
    }

    @Test
    fun `找不到打包的 mod 目录时不加`() {
        assertEquals(emptyList<Path>(), keepaliveModDirs(AgentType.CLAUDE, null, otherWarmer = null))
    }
}
