package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.actionSystem.Separator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class NewSessionPopupTest {
    @Test
    fun `菜单只生成已启用的 Agent`() {
        val enabled = listOf(AgentType.CLAUDE, AgentType.PI)
        val group = agentActionGroup(onChosen = {}, agentTypes = enabled)

        val names = group.childActionsOrStubs.map { it.templatePresentation.text }

        assertEquals(enabled.map(AgentType::displayName), names)
    }

    @Test
    fun `菜单为每个 Agent 生成一项并带品牌图标`() {
        val group = agentActionGroup {}

        val children = group.childActionsOrStubs

        assertEquals(AgentType.entries.size, children.size)
        AgentType.entries.forEachIndexed { index, agentType ->
            val presentation = children[index].templatePresentation
            assertEquals(agentType.displayName, presentation.text)
            // 厂商名放描述里走状态栏提示，不再单独占一行
            assertEquals(agentType.vendor, presentation.description)
            assertSame(AgentIcons.forAgent(agentType), presentation.icon)
        }
    }

    private val now = Instant.parse("2026-12-09T10:00:00Z")

    private fun session(
        id: String,
        agentType: AgentType,
        minutesAgo: Long,
        title: String = id,
    ) = AgentSession(id, title, agentType, now - Duration.ofMinutes(minutesAgo), Instant.EPOCH, Path.of("/tmp/$id.jsonl"))

    // ---- 工具窗口「+」菜单 ----

    @Test
    fun `加号菜单右侧写厂商且只有上次用过的那个注明上次使用`() {
        val agents =
            newSessionPopupGroup(listOf(AgentType.CLAUDE, AgentType.CODEX), AgentType.CODEX, {}, {})
                .childActionsOrStubs.filterIsInstance<AgentChoiceAction>()

        assertEquals(listOf(AgentType.CLAUDE, AgentType.CODEX), agents.map { it.agentType })
        assertEquals("Anthropic", agents[0].secondaryText)
        assertEquals(ImuxBundle.message("new.session.popup.vendor.last.used", "OpenAI"), agents[1].secondaryText)
    }

    @Test
    fun `加号菜单末尾是管理智能体，点智能体与点管理各走各的回调`() {
        val chosen = mutableListOf<AgentType>()
        var managed = 0
        val children =
            newSessionPopupGroup(listOf(AgentType.CLAUDE, AgentType.CODEX), null, { chosen += it }, { managed++ })
                .childActionsOrStubs.toList()

        assertTrue(children[children.size - 2] is Separator)
        val manage = children.last() as ManageAgentsAction
        assertEquals(ImuxBundle.message("new.session.popup.manage"), manage.templatePresentation.text)

        children.filterIsInstance<AgentChoiceAction>()[1].perform()
        assertEquals(listOf(AgentType.CODEX), chosen)
        manage.perform()
        assertEquals(1, managed)
    }

    // ---- 启动器的内容 ----

    @Test
    fun `每个智能体统计自己的会话数与最近活动时间，没有会话的为空`() {
        val content =
            launcherContent(
                agents = listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI),
                sessions = listOf(session("a", AgentType.CLAUDE, 5), session("b", AgentType.CLAUDE, 60), session("c", AgentType.CODEX, 30)),
                lastUsed = null,
                now = now,
            )

        val (claude, codex, pi) = content.cards
        assertEquals(2, claude.sessionCount)
        assertEquals(now - Duration.ofMinutes(5), claude.lastActiveAt)
        assertEquals(1, codex.sessionCount)
        assertEquals(now - Duration.ofMinutes(30), codex.lastActiveAt)
        assertEquals(0, pi.sessionCount)
        assertNull(pi.lastActiveAt)
    }

    @Test
    fun `上次用过的智能体默认选中，没有记录时选第一个`() {
        val agents = listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI)

        val withLast = launcherContent(agents, emptyList(), AgentType.CODEX, now)
        assertEquals(listOf(false, true, false), withLast.cards.map { it.lastUsed })
        assertEquals(1, withLast.initialIndex)

        assertEquals(0, launcherContent(agents, emptyList(), null, now).initialIndex)
        // 上次用的已被停用：不标记、选第一个
        val disabled = launcherContent(listOf(AgentType.CLAUDE, AgentType.PI), emptyList(), AgentType.CODEX, now)
        assertFalse(disabled.cards.any { it.lastUsed })
        assertEquals(0, disabled.initialIndex)
    }

    @Test
    fun `最近会话新到旧排列，最多五条，停用智能体的会话不列`() {
        val sessions =
            (1..7).map { session("claude$it", AgentType.CLAUDE, it * 10L) } + session("pi", AgentType.PI, 1)

        val content = launcherContent(listOf(AgentType.CLAUDE, AgentType.CODEX), sessions, null, now)

        assertEquals(listOf("claude1", "claude2", "claude3", "claude4", "claude5"), content.recent.map { it.id })
        assertEquals(LAUNCHER_RECENT_LIMIT, content.recent.size)
    }

    @Test
    fun `活动条按会话最后活动的日期逐天计数，最后一格是今天，超出十四天的不计`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = Duration.ofDays(1)
        val sessions =
            listOf(
                session("today1", AgentType.CLAUDE, 10),
                session("today2", AgentType.CLAUDE, 60),
                AgentSession("y", "y", AgentType.CLAUDE, now - day, Instant.EPOCH, Path.of("/tmp/y")),
                AgentSession("d13", "d13", AgentType.CLAUDE, now - day.multipliedBy(13), Instant.EPOCH, Path.of("/tmp/d13")),
                AgentSession("old", "old", AgentType.CLAUDE, now - day.multipliedBy(14), Instant.EPOCH, Path.of("/tmp/old")),
                session("codex", AgentType.CODEX, 10),
            )

        val claude = launcherContent(listOf(AgentType.CLAUDE, AgentType.CODEX), sessions, null, now, zone).cards[0]

        assertEquals(ACTIVITY_DAYS, claude.activity.size)
        assertEquals("今天两个", 2, claude.activity.last())
        assertEquals("昨天一个", 1, claude.activity[ACTIVITY_DAYS - 2])
        assertEquals("十三天前一个，落在第一格", 1, claude.activity.first())
        assertEquals("十四天前的不计，Codex 的也不混进来", 4, claude.activity.sum())
    }

    // ---- 启动器左栏的键盘导航 ----

    @Test
    fun `上下键逐行走且到头不越界`() {
        val nav = LauncherNavigation(total = 5, initial = 0)

        nav.up()
        assertEquals(0, nav.selected)
        nav.down(); nav.down()
        assertEquals(2, nav.selected)
        repeat(10) { nav.down() }
        assertEquals(4, nav.selected)
        nav.up()
        assertEquals(3, nav.selected)
    }

    @Test
    fun `初始选中越界时夹回范围内，没有任何项时停在零`() {
        assertEquals(2, LauncherNavigation(total = 3, initial = 9).selected)
        assertEquals(0, LauncherNavigation(total = 0, initial = 1).selected)
    }

    @Test
    fun `数字键对应左栏的序号，超出范围不响应`() {
        val nav = LauncherNavigation(total = 5, initial = 0)

        assertEquals(0, nav.indexOfDigit(1))
        assertEquals(3, nav.indexOfDigit(4))
        assertEquals(4, nav.indexOfDigit(5))
        assertNull(nav.indexOfDigit(6))
        assertNull(nav.indexOfDigit(0))
    }

    @Test
    fun `会话标题里的换行与成串空白压成一个空格，首尾空白去掉`() {
        assertEquals("修复 登录页 跳转", NewSessionLauncher.oneLine("  修复\n登录页\t\t跳转  "))
        assertEquals("单行标题", NewSessionLauncher.oneLine("单行标题"))
    }
}
