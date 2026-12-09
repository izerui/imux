package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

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
    fun `双击修饰键的快捷键写明双击哪个键，Mac 与 Windows、Linux 各写各的键名`() {
        fun dbl(stroke: String) =
            com.intellij.openapi.actionSystem.KeyboardModifierGestureShortcut.newInstance(
                com.intellij.openapi.actionSystem.KeyboardGestureAction.ModifierType.dblClick,
                javax.swing.KeyStroke.getKeyStroke(stroke),
            )
        assertEquals("Mac 默认", ImuxBundle.message("shortcut.double.press", "⌘"), com.github.izerui.imux.shortcutText(dbl("meta META"), mac = true))
        assertEquals("Windows 默认", ImuxBundle.message("shortcut.double.press", "Ctrl"), com.github.izerui.imux.shortcutText(dbl("control CONTROL"), mac = false))
        assertEquals("Linux 默认", ImuxBundle.message("shortcut.double.press", "Alt"), com.github.izerui.imux.shortcutText(dbl("alt ALT"), mac = false))
        assertEquals("Mac 上改成双击 Option", ImuxBundle.message("shortcut.double.press", "⌥"), com.github.izerui.imux.shortcutText(dbl("alt ALT"), mac = true))
        val hold =
            com.intellij.openapi.actionSystem.KeyboardModifierGestureShortcut.newInstance(
                com.intellij.openapi.actionSystem.KeyboardGestureAction.ModifierType.hold,
                javax.swing.KeyStroke.getKeyStroke("control CONTROL"),
            )
        assertEquals("按住手势", ImuxBundle.message("shortcut.hold", "Ctrl"), com.github.izerui.imux.shortcutText(hold, mac = false))
    }

    @Test
    fun `加号菜单只有智能体，点一项就选中那个智能体`() {
        val chosen = mutableListOf<AgentType>()
        val children = agentActionGroup(listOf(AgentType.CLAUDE, AgentType.CODEX)) { chosen += it }.childActionsOrStubs.toList()

        assertTrue("没有分隔线和管理智能体，全是智能体", children.all { it is AgentChoiceAction })
        assertEquals(listOf(AgentType.CLAUDE, AgentType.CODEX), children.map { (it as AgentChoiceAction).agentType })
        (children[1] as AgentChoiceAction).perform()
        assertEquals(listOf(AgentType.CODEX), chosen)
    }

    @Test
    fun `加号菜单不显示数字编号和底部提示，打字筛选`() {
        val code = java.io.File("src/main/kotlin/com/github/izerui/imux/toolwindow/NewSessionPopup.kt").readText()
        val create = code.substringAfter("private fun create(").substringBefore("private fun enabledAgents()")
        assertTrue("用快速搜索而不是数字编号", create.contains("JBPopupFactory.ActionSelectionAid.SPEEDSEARCH"))
        assertFalse("不设底部提示", code.contains("setAdText"))
    }

    // ---- 启动器的内容 ----

    @Test
    fun `每个智能体统计自己的会话数与最近活动时间，没有会话的为空`() {
        val content =
            launcherContent(
                agents = listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI),
                sessions = listOf(session("a", AgentType.CLAUDE, 5), session("b", AgentType.CLAUDE, 60), session("c", AgentType.CODEX, 30)),
                lastUsed = null,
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

        val withLast = launcherContent(agents, emptyList(), AgentType.CODEX)
        assertEquals(listOf(false, true, false), withLast.cards.map { it.lastUsed })
        assertEquals(1, withLast.initialIndex)

        assertEquals(0, launcherContent(agents, emptyList(), null).initialIndex)
        // 上次用的已被停用：不标记、选第一个
        val disabled = launcherContent(listOf(AgentType.CLAUDE, AgentType.PI), emptyList(), AgentType.CODEX)
        assertFalse(disabled.cards.any { it.lastUsed })
        assertEquals(0, disabled.initialIndex)
    }

    @Test
    fun `最近会话新到旧排列，最多五条，停用智能体的会话不列`() {
        val sessions =
            (1..7).map { session("claude$it", AgentType.CLAUDE, it * 10L) } + session("pi", AgentType.PI, 1)

        val content = launcherContent(listOf(AgentType.CLAUDE, AgentType.CODEX), sessions, null)

        assertEquals(listOf("claude1", "claude2", "claude3", "claude4", "claude5"), content.recent.map { it.id })
        assertEquals(LAUNCHER_RECENT_LIMIT, content.recent.size)
    }

    private fun labels(root: java.awt.Container): List<String> =
        root.components.flatMap { c ->
            (if (c is javax.swing.JLabel) listOf(c.text) else emptyList()) + ((c as? java.awt.Container)?.let(::labels) ?: emptyList())
        }

    @Test
    fun `启动器的 token 条先显示统计中，算完换成合计，读取失败如实显示`() {
        javax.swing.SwingUtilities.invokeAndWait {
            val content = launcherContent(listOf(AgentType.CLAUDE, AgentType.CODEX), emptyList(), null)
            val view = NewSessionLauncher.buildView(content, now, null, {}, {})
            val loading = ImuxBundle.message("new.session.launcher.activity.loading")
            assertTrue("还没统计完", loading in labels(view.root))

            val days = (13 downTo 0).map { java.time.LocalDate.of(2026, 12, 9).minusDays(it.toLong()) }
            val claude = List(14) { com.github.izerui.imux.session.TokenCounts.ZERO }.toMutableList()
            claude[13] = com.github.izerui.imux.session.TokenCounts(input = 1000, output = 500, cacheWrite = 0, cacheRead = 1_000_000)
            view.showTokens(
                com.github.izerui.imux.session.TokenUsageSnapshot(
                    days,
                    mapOf(AgentType.CLAUDE to claude, AgentType.CODEX to List(14) { com.github.izerui.imux.session.TokenCounts.ZERO }),
                    failed = setOf(AgentType.CODEX),
                ),
            )
            val total = ImuxBundle.message("new.session.launcher.activity.total", TokenFormat.long(1500))
            assertTrue("合计只算输入、输出、写入缓存：${labels(view.root)}", total in labels(view.root))
            assertFalse(loading in labels(view.root))

            view.nav.down()
            view.refresh()
            assertTrue(
                "Codex 读取失败要写出来",
                ImuxBundle.message("new.session.launcher.activity.failed") in labels(view.root),
            )
        }
    }

    @Test
    fun `格子顶上的简写最多三位有效数字`() {
        assertEquals("999", TokenFormat.short(999))
        assertEquals("1.5K", TokenFormat.short(1_500))
        assertEquals("882K", TokenFormat.short(882_000))
        assertEquals("45M", TokenFormat.short(45_360_000))
        assertEquals("1.1B", TokenFormat.short(1_070_000_000))
        assertEquals("四舍五入够一千就进位", "1.0M", TokenFormat.short(999_950))
        assertEquals("10K", TokenFormat.short(9_960))
    }

    @Test
    fun `提示里列出四类，并写明格子里的数`() {
        val tip =
            TokenFormat.tooltip(
                java.time.LocalDate.of(2026, 12, 9),
                com.github.izerui.imux.session.TokenCounts(1, 2, 3, 4),
                today = java.time.LocalDate.of(2026, 12, 9),
                locale = java.util.Locale.ENGLISH,
            )
        listOf("input", "output", "cache.write", "cache.read", "counted").forEach {
            assertTrue(it, ImuxBundle.message("new.session.launcher.activity.$it") in tip)
        }
        assertTrue("今天那格注明今天", ImuxBundle.message("new.session.launcher.today") in tip)
        assertTrue("格子里的数是 1+2+3", tip.contains("&nbsp;&nbsp;6</td>"))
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
