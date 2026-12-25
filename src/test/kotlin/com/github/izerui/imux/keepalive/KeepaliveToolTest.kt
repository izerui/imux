package com.github.izerui.imux.keepalive

import com.github.izerui.imux.PairMessages
import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.icons.NoticeTone
import com.intellij.openapi.actionSystem.KeepPopupOnPerform
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.actionSystem.Toggleable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** 保温按钮：方案第 4.1 节的三种状态怎么显示，下拉里有什么。 */
class KeepaliveToolTest {
    private val now: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private val messages: PairMessages = { key, args -> if (args.isEmpty()) key else "$key(${args.joinToString(",")})" }
    private val claude = KeepaliveFormat.forAgent(com.github.izerui.imux.model.AgentType.CLAUDE)!!.texts
    private val freehand = KeepaliveFormat.forAgent(com.github.izerui.imux.model.AgentType.FREEHAND)!!.texts

    @Test
    fun `保温中：绿色，写剩余时间，悬停写每轮结束后保温多久和截止`() {
        val state = keepaliveToolState(KeepaliveView.On(now.plus(Duration.ofMinutes(28).plusSeconds(10)), Duration.ofMinutes(30)), now, claude, ZoneOffset.UTC, messages)
        assertEquals("keepalive.tool.remaining(28:10)", state.label)
        assertTrue(state.selected)
        assertEquals(NoticeTone.SUCCESS, state.tone)
        assertEquals("keepalive.status.on(keepalive.duration.minutes(30),10:28)", state.description)
    }

    @Test
    fun `悬停写上次续缓存的时刻：保温中、停下后各在最后一行；开了到期时压缩时保温中那句写明`() {
        val on = KeepaliveView.On(now.plus(Duration.ofMinutes(20)), Duration.ofMinutes(30), compactAtEnd = true, lastWarm = now.minusSeconds(90))
        assertEquals(
            "keepalive.status.on.compact(keepalive.duration.minutes(30),10:20)\nkeepalive.status.lastWarm(09:58)",
            keepaliveToolState(on, now, claude, ZoneOffset.UTC, messages).description,
        )
        val off = KeepaliveView.Off("endCompact", false, Duration.ofMinutes(30), lastWarm = now.minusSeconds(90))
        assertEquals(
            "keepalive.status.stopped(keepalive.reason.endCompact)\nkeepalive.status.waiting(keepalive.duration.minutes(30))\nkeepalive.status.lastWarm(09:58)",
            keepaliveToolState(off, now, claude, ZoneOffset.UTC, messages).description,
        )
    }

    @Test
    fun `保温中：一小时以上写时分秒，时长按小时写`() {
        val state = keepaliveToolState(KeepaliveView.On(now.plus(Duration.ofMinutes(123).plusSeconds(4)), Duration.ofHours(3)), now, claude, ZoneOffset.UTC, messages)
        assertEquals("keepalive.tool.remaining(2:03:04)", state.label)
        assertEquals("keepalive.status.on(keepalive.duration.hours(3),12:03)", state.description)
    }

    @Test
    fun `关着：只有图标，悬停写说明`() {
        val state = keepaliveToolState(KeepaliveView.Off(stopReason = null, closedByUser = false), now, claude, ZoneOffset.UTC, messages)
        assertNull(state.label)
        assertFalse(state.selected)
        assertTrue(state.enabled)
        assertEquals("keepalive.description", state.description)
    }

    @Test
    fun `关着：悬停写上次停止的原因，或手动关过`() {
        assertEquals(
            "keepalive.status.stopped(keepalive.reason.model)",
            keepaliveToolState(KeepaliveView.Off("model", closedByUser = false), now, claude, ZoneOffset.UTC, messages).description,
        )
        assertEquals(
            "keepalive.status.closedByUser",
            keepaliveToolState(KeepaliveView.Off(null, closedByUser = true), now, claude, ZoneOffset.UTC, messages).description,
        )
    }

    @Test
    fun `关着但有保温时长：悬停写下一次请求后开始，有停止原因时另起一行`() {
        assertEquals(
            "keepalive.status.waiting(keepalive.duration.minutes(30))",
            keepaliveToolState(KeepaliveView.Off(null, false, Duration.ofMinutes(30)), now, claude, ZoneOffset.UTC, messages).description,
        )
        assertEquals(
            "keepalive.status.stopped(keepalive.reason.expired)\nkeepalive.status.waiting(keepalive.duration.hours(2))",
            keepaliveToolState(KeepaliveView.Off("expired", false, Duration.ofHours(2)), now, claude, ZoneOffset.UTC, messages).description,
        )
    }

    @Test
    fun `选了时长而缓存暂时不能续（还没开始、到点暂停、已过期）：写出时长，不着色不算开着`() {
        for ((view, text) in listOf(
            KeepaliveView.Off(null, false, Duration.ofMinutes(30)) to "keepalive.menu.start(keepalive.duration.minutes(30))",
            KeepaliveView.Off("expired", false, Duration.ofHours(2)) to "keepalive.menu.start(keepalive.duration.hours(2))",
        )) {
            val state = keepaliveToolState(view, now, claude, ZoneOffset.UTC, messages)
            assertEquals("$view", text, state.label)
            assertNull("$view", state.tone)
            assertFalse("$view", state.selected)
        }
        assertNull("没有时长（手动关了）只有图标", keepaliveToolState(KeepaliveView.Off(null, true, null), now, claude, ZoneOffset.UTC, messages).label)
    }

    @Test
    fun `上下文不到起步值：按钮写明不足多少未保温，不写保温时长；重启后还没发消息时仍写时长`() {
        val small = keepaliveToolState(KeepaliveView.Off(null, false, Duration.ofMinutes(30), smallBelow = 100_000), now, claude, ZoneOffset.UTC, messages)
        assertEquals("keepalive.tool.small(100)", small.label)
        assertEquals("keepalive.status.small(keepalive.duration.minutes(30),100)", small.description)
        assertNull(small.tone)
        assertFalse(small.selected)
        val restarted = KeepaliveView.Off(null, false, Duration.ofMinutes(30), smallBelow = 100_000, carriedUntil = now.plusSeconds(60))
        assertEquals("keepalive.menu.start(keepalive.duration.minutes(30))", keepaliveToolState(restarted, now, claude, ZoneOffset.UTC, messages).label)
        assertNull("手动关了没有时长，仍只有图标", keepaliveToolState(KeepaliveView.Off(null, true, null, smallBelow = 100_000), now, claude, ZoneOffset.UTC, messages).label)
    }

    @Test
    fun `没有可续的缓存（新会话还没发过消息、已过期）：按钮只有图标不写时长，悬停仍写下一次请求后开始；重启后旧缓存还在时照常写时长`() {
        val fresh = keepaliveToolState(KeepaliveView.Off(null, false, Duration.ofMinutes(30), noCache = true), now, claude, ZoneOffset.UTC, messages)
        assertNull(fresh.label)
        assertEquals("keepalive.status.waiting(keepalive.duration.minutes(30))", fresh.description)
        val restarted = KeepaliveView.Off(null, false, Duration.ofMinutes(30), carriedUntil = now.plusSeconds(60), noCache = true)
        assertEquals("keepalive.menu.start(keepalive.duration.minutes(30))", keepaliveToolState(restarted, now, claude, ZoneOffset.UTC, messages).label)
        val warmable = KeepaliveView.Off(null, false, Duration.ofMinutes(30))
        assertEquals("有缓存、只是暂停着：照常写时长", "keepalive.menu.start(keepalive.duration.minutes(30))", keepaliveToolState(warmable, now, claude, ZoneOffset.UTC, messages).label)
    }

    @Test
    fun `不能开：灰色，悬停写各自的原因`() {
        for ((block, text) in listOf(
            KeepaliveBlock.NotRunning to "keepalive.hint.notRunning",
            KeepaliveBlock.OtherWarmer("cache-warmer") to "keepalive.hint.otherWarmer(cache-warmer)",
            KeepaliveBlock.NotLoaded to "keepalive.hint.notLoaded",
            KeepaliveBlock.Unsupported to "keepalive.hint.unsupported",
            KeepaliveBlock.IdleCompaction to "keepalive.hint.idleCompaction",
        )) {
            val state = keepaliveToolState(KeepaliveView.Blocked(block, null), now, claude, ZoneOffset.UTC, messages)
            assertFalse("$block 置灰", state.enabled)
            assertEquals("$block 写原因", text, state.description)
        }
    }

    /** 用户看到的：Claude 标签上的说明与「没加载」原因一字不变；Freehand 标签上点名 Freehand，不会说成 Claude Code 的版本问题。 */
    @Test
    fun `点名这家的两句按家取：Claude 仍是原来的文案，Freehand 用自己的`() {
        val off = KeepaliveView.Off(stopReason = null, closedByUser = false)
        val notLoaded = KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, null)
        assertEquals("keepalive.description", keepaliveToolState(off, now, claude, ZoneOffset.UTC, messages).description)
        assertEquals("keepalive.hint.notLoaded", keepaliveToolState(notLoaded, now, claude, ZoneOffset.UTC, messages).description)
        assertEquals("keepalive.description.freehand", keepaliveToolState(off, now, freehand, ZoneOffset.UTC, messages).description)
        assertEquals("keepalive.hint.notLoaded.freehand", keepaliveToolState(notLoaded, now, freehand, ZoneOffset.UTC, messages).description)
        assertEquals(
            "接口续不了的原因各家共用",
            "keepalive.hint.unsupported",
            keepaliveToolState(KeepaliveView.Blocked(KeepaliveBlock.Unsupported, null), now, freehand, ZoneOffset.UTC, messages).description,
        )
    }

    @Test
    fun `不能开：刚停止的另起一行写停止原因`() {
        assertEquals(
            "keepalive.hint.notLoaded\nkeepalive.status.stopped(keepalive.reason.failed)",
            keepaliveToolState(KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, "failed"), now, claude, ZoneOffset.UTC, messages).description,
        )
    }

    @Test
    fun `下拉：5 分钟档列四项（最长 2 小时），当前时长打勾，保温中末尾有关闭`() {
        val on = KeepaliveView.On(now.plus(Duration.ofMinutes(40)), Duration.ofHours(1))
        assertEquals(
            listOf(
                KeepaliveMenuItem.Choose(Duration.ofMinutes(15), false), KeepaliveMenuItem.Choose(Duration.ofMinutes(30), false),
                KeepaliveMenuItem.Choose(Duration.ofHours(1), true), KeepaliveMenuItem.Choose(Duration.ofHours(2), false),
                KeepaliveMenuItem.Off,
            ),
            keepaliveMenuItems(on, KeepaliveTier.FIVE_MINUTES),
        )
    }

    @Test
    fun `下拉：改版前选的 3 小时（5 分钟档已不列）照常保温，下拉里没有它也就不打勾，仍能关`() {
        val items = keepaliveMenuItems(KeepaliveView.On(now.plus(Duration.ofHours(3)), Duration.ofHours(3)), KeepaliveTier.FIVE_MINUTES)
        assertTrue(items.none { it is KeepaliveMenuItem.Choose && it.checked })
        assertEquals(KeepaliveMenuItem.Off, items.last())
    }

    @Test
    fun `下拉：1 小时档只列 2、3、5 小时`() {
        assertEquals(
            listOf(Duration.ofHours(2), Duration.ofHours(3), Duration.ofHours(5)).map { KeepaliveMenuItem.Choose(it, false) },
            keepaliveMenuItems(KeepaliveView.Off(null, false), KeepaliveTier.ONE_HOUR),
        )
    }

    @Test
    fun `1 小时档只在任务中续：按钮绿色倒数到缓存过期，悬停写一轮结束后不再续，下拉没有打勾项、末尾有关闭`() {
        val view = KeepaliveView.On(now.plus(Duration.ofMinutes(50)), null)
        val state = keepaliveToolState(view, now, claude, ZoneOffset.UTC, messages)
        assertEquals("keepalive.tool.remaining(50:00)", state.label)
        assertEquals(NoticeTone.SUCCESS, state.tone)
        assertEquals("keepalive.status.working(10:50)", state.description)
        val items = keepaliveMenuItems(view, KeepaliveTier.ONE_HOUR)
        assertTrue(items.none { it is KeepaliveMenuItem.Choose && it.checked })
        assertEquals(KeepaliveMenuItem.Off, items.last())
    }

    @Test
    fun `下拉：关着但有保温时长时勾着它、末尾有关闭；还没读到档位时按 5 分钟档列`() {
        val items = keepaliveMenuItems(KeepaliveView.Off(null, false, Duration.ofMinutes(15)), null)
        assertEquals(5, items.size)
        assertEquals(KeepaliveMenuItem.Choose(Duration.ofMinutes(15), true), items.first())
        assertEquals(KeepaliveMenuItem.Off, items.last())
    }

    @Test
    fun `下拉：没有保温时长（手动关过、默认值关掉）时只有时长，没有关闭`() {
        val closed = keepaliveMenuItems(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null), KeepaliveTier.FIVE_MINUTES)
        assertEquals(4, closed.size)
        assertFalse(KeepaliveMenuItem.Off in closed)
        assertTrue(closed.none { it is KeepaliveMenuItem.Choose && it.checked })
        val noDefault = keepaliveMenuItems(KeepaliveView.Off(null, closedByUser = false, resumeSpan = null), KeepaliveTier.FIVE_MINUTES)
        assertEquals(4, noDefault.size)
        assertFalse(KeepaliveMenuItem.Off in noDefault)
        assertTrue(noDefault.none { it is KeepaliveMenuItem.Choose && it.checked })
    }

    @Test
    fun `下拉的时长项点完就关弹窗，当前时长用平台自带的勾`() {
        val items = listOf(KeepaliveMenuItem.Choose(Duration.ofMinutes(15), false), KeepaliveMenuItem.Choose(Duration.ofMinutes(30), true), KeepaliveMenuItem.Off)
        val actions = keepaliveMenuActions(items, {}, {})
        val choices = actions.filterNot { it is Separator }
        assertEquals(3, choices.size)
        // 开关式动作在平台默认设置下点完不关弹窗，勾就停在旧时长上；时长项必须是点完就关的普通动作。
        choices.forEach {
            assertFalse("${it.templateText} 不能是开关式动作", it is ToggleAction)
            assertEquals(it.templateText, KeepPopupOnPerform.Never, it.templatePresentation.keepPopupOnPerform)
        }
        // 勾由平台按 Toggleable 画（原来的样式），不挂自己的图标。
        val shown = choices.take(2).map { action ->
            assertTrue("${action.templateText} 要实现 Toggleable 才会画勾", action is Toggleable)
            assertNull("${action.templateText} 不挂图标", action.templatePresentation.icon)
            Toggleable.isSelected(action.templatePresentation.clone())
        }
        assertEquals("只有当前时长打勾", listOf(false, true), shown)
        assertFalse("关闭保温不打勾", choices[2] is Toggleable)
        assertTrue("关闭前有分隔线", actions[actions.size - 2] is Separator)
    }

    @Test
    fun `下拉：持久不能开时没有选项`() {
        assertEquals(emptyList<KeepaliveMenuItem>(), keepaliveMenuItems(KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, null), KeepaliveTier.FIVE_MINUTES))
    }

    @Test
    fun `小表悬停的状态句：保温中、停止原因、手动关过、等下一轮开始，别的情况没有`() {
        assertEquals("keepalive.status.on(keepalive.duration.minutes(30),10:30)", keepaliveStatusLine(KeepaliveView.On(now.plusSeconds(1800), Duration.ofMinutes(30)), ZoneOffset.UTC, messages))
        assertEquals("keepalive.status.waiting(keepalive.duration.minutes(15))", keepaliveStatusLine(KeepaliveView.Off(null, false, Duration.ofMinutes(15)), ZoneOffset.UTC, messages))
        assertEquals("keepalive.status.stopped(keepalive.reason.relay)", keepaliveStatusLine(KeepaliveView.Off("relay", false), ZoneOffset.UTC, messages))
        assertEquals("keepalive.status.closedByUser", keepaliveStatusLine(KeepaliveView.Off(null, true), ZoneOffset.UTC, messages))
        assertNull(keepaliveStatusLine(KeepaliveView.Off(null, false), ZoneOffset.UTC, messages))
        assertNull(keepaliveStatusLine(KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, null), ZoneOffset.UTC, messages))
    }

    @Test
    fun `重启后还没发消息：说明重启前的缓存几点过期、续不了，不写下一次请求后开始`() {
        val restarted = KeepaliveView.Off(null, false, Duration.ofMinutes(30), carriedUntil = Instant.parse("2026-12-16T10:04:00Z"))
        assertEquals("keepalive.status.restarted(keepalive.duration.minutes(30),10:04)", keepaliveStatusLine(restarted, ZoneOffset.UTC, messages))
    }

    @Test
    fun `上下文不到起步值时说明暂不保温，不写下一次请求后开始；按钮仍可选时长`() {
        val small = KeepaliveView.Off(null, false, Duration.ofMinutes(15), smallBelow = 100_000)
        assertEquals("keepalive.status.small(keepalive.duration.minutes(15),100)", keepaliveStatusLine(small, ZoneOffset.UTC, messages))
        assertTrue(keepaliveMenuItems(small, KeepaliveTier.FIVE_MINUTES).contains(KeepaliveMenuItem.Choose(Duration.ofMinutes(15), checked = true)))
    }

    @Test
    fun `编辑器按标签 id 接上保温服务：按钮、点开点关`() {
        val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt")
        val code = editor.compact(editor.normalized)
        fun has(text: String) = assertTrue(text, code.contains(editor.compact(text)))
        has("view = { keepalive.view(virtualFile.tabId, running()) }")
        has("enable = { duration -> keepalive.enable(virtualFile.tabId, duration, running()) }")
        has("disable = { keepalive.disable(virtualFile.tabId) }")
        assertFalse("不再按会话 id 取保温状态", code.contains(editor.compact("keepaliveSession()")))
    }

    @Test
    fun `启动支持保温的智能体时按标签记下这次启动的情况，终端结束或关标签时删掉`() {
        val contributor = SourceCode("src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveLaunchContributor.kt")
        val code = contributor.compact(contributor.normalized)
        assertTrue("启动时", code.contains(contributor.compact("service.launched(tabId, agentType, warmer)")))
        assertTrue("释放时", code.contains(contributor.compact("format.warmerLaunch(warmer) { service.closed(tabId) }")))
        val host = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt")
        val hostCode = host.compact(host.normalized)
        assertTrue("关标签时释放", hostCode.contains(host.compact("launchContributions.remove(file.tabId)?.close()")))
        assertTrue("终端结束时释放", host.bodyAfter("private fun closeTabWhenTerminated(file: AgentTerminalVirtualFile)", '{').contains("contribution?.close()"))
    }

    @Test
    fun `会话入口把令牌对应的标签和它的智能体交给保温服务`() {
        val service = SourceCode("src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt")
        assertTrue(service.compact(service.normalized).contains(service.compact("keepaliveModReply(project, tabId, agentType, event)")))
    }

    @Test
    fun `每秒刷新循环按标签记下档位，关掉缓存提醒时照样读`() {
        val loop = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/PromptCacheReminder.kt")
        val code = loop.compact(loop.normalized)
        assertTrue(code.contains(loop.compact("keepalive?.setTier(file.tabId, com.github.izerui.imux.keepalive.keepaliveTierOf(snapshot.estimate), snapshot.estimate?.lastRequest, key)")))
        assertTrue(code.contains(loop.compact("val reading = enabled || (keepalive != null && !project.isDisposed && running())")))
    }
}
