package com.github.izerui.imux.keepalive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * 会话保温的规则，逐条对应 docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md 第四节。
 * 测试名就是规则表里的那一行。
 */
class KeepaliveRulesTest {
    private val t0: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private val five = KeepaliveTier.FIVE_MINUTES
    private val hour = KeepaliveTier.ONE_HOUR
    private val env = KeepaliveEnv(running = true, idleCompaction = true, auto = null)
    private val autoEnv = env.copy(auto = Duration.ofMinutes(30))

    /** 这次启动已加载、会话 s 在 t0 发过一次请求、5 分钟档。 */
    private val ready = KeepaliveTab(modLoaded = true, sessionId = "s", tier = five, last = t0)
    private fun at(seconds: Long): Instant = t0.plusSeconds(seconds)

    // ---- 4.2 不能开的原因（按先后）

    @Test
    fun `终端没在运行时不能开`() {
        assertEquals(KeepaliveBlock.NotRunning, keepaliveBlock(ready, env.copy(running = false), at(10)))
    }

    @Test
    fun `这次启动检测到别的保温插件时不能开，写它的名字`() {
        assertEquals(KeepaliveBlock.OtherWarmer("cache-warmer"), keepaliveBlock(ready.copy(warmer = "cache-warmer", modLoaded = false), env, at(10)))
    }

    @Test
    fun `mod 没报到而这次启动后已经发过消息时不能开`() {
        assertEquals(KeepaliveBlock.NotLoaded, keepaliveBlock(ready.copy(modLoaded = false, sawRequest = true), env, at(10)))
    }

    @Test
    fun `mod 还没报到、这次启动后也还没发过消息（例如恢复的标签刚启动）：只说先发消息`() {
        assertEquals(KeepaliveBlock.NoCache, keepaliveBlock(ready.copy(modLoaded = false, sawRequest = false), env, at(10)))
    }

    @Test
    fun `mod 没报到、会话也没发过消息时只说先发消息`() {
        assertEquals(KeepaliveBlock.NoCache, keepaliveBlock(KeepaliveTab(), env, at(10)))
    }

    @Test
    fun `1 小时档且空闲压缩开着时不能开`() {
        assertEquals(KeepaliveBlock.IdleCompaction, keepaliveBlock(ready.copy(tier = hour), env, at(10)))
        assertNull("空闲压缩关着时能开", keepaliveBlock(ready.copy(tier = hour), env.copy(idleCompaction = false), at(10)))
    }

    @Test
    fun `没有可续的缓存时不能开：还没发过消息、已过期`() {
        assertEquals("还没发过消息", KeepaliveBlock.NoCache, keepaliveBlock(ready.copy(last = null), env, at(10)))
        assertEquals("已过期（档位减 5 秒之后）", KeepaliveBlock.NoCache, keepaliveBlock(ready, env, at(295)))
        assertNull("差一点过期仍能开", keepaliveBlock(ready, env, at(294)))
    }

    // ---- 4.3 发生什么事 → 结果

    @Test
    fun `启动 Claude Code：这个标签的状态全部重置，记下这次启动有没有别的保温插件`() {
        assertEquals(KeepaliveTab(warmer = "cache-warmer", launchedAt = t0), keepaliveLaunched("cache-warmer", t0))
        assertEquals(KeepaliveTab(launchedAt = t0), keepaliveLaunched(null, t0))
    }

    @Test
    fun `读到的最后一次请求晚于这次启动：记为这次启动后发过消息`() {
        val tab = keepaliveLaunched(null, t0)
        assertFalse("启动前的旧请求不算", tab.withTier(five, t0.minusSeconds(60)).sawRequest)
        assertTrue(tab.withTier(five, at(5)).sawRequest)
    }

    @Test
    fun `mod 报到：记为这次启动已加载`() {
        assertTrue(KeepaliveTab().onEvent(KeepaliveEvent.Hello("s"), env, t0).modLoaded)
    }

    @Test
    fun `用户点开：保温中，截止为现在加时长，清掉停止原因和手动关过`() {
        val tab = ready.copy(stopReason = "failed", closedByUser = true).enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(at(10).plus(Duration.ofMinutes(30)), tab.until)
        assertFalse(tab.auto)
        assertNull(tab.stopReason)
        assertFalse(tab.closedByUser)
    }

    @Test
    fun `不能开时点开不生效`() {
        assertNull(ready.copy(last = null).enabled(Duration.ofMinutes(30), env, at(10)).until)
    }

    @Test
    fun `用户点关：关着，这个会话里不再自动开`() {
        val tab = ready.enabled(Duration.ofMinutes(30), env, at(10)).disabled()
        assertNull(tab.until)
        assertTrue(tab.closedByUser)
        val next = tab.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertNull("下一轮结束也不自动开", next.until)
    }

    @Test
    fun `一轮结束：记下最后一次请求时刻，清掉停止原因`() {
        val tab = ready.copy(stopReason = "compact").onEvent(KeepaliveEvent.Turn("s", at(60), five), env, at(61))
        assertEquals(at(60), tab.last)
        assertNull(tab.stopReason)
    }

    @Test
    fun `一轮结束且设置开着、5 分钟档、没手动关过、能开：自动保温到现在加自动时长`() {
        val tab = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(at(61).plus(Duration.ofMinutes(30)), tab.until)
        assertTrue(tab.auto)
    }

    @Test
    fun `一轮结束：设置关着时不自动开`() {
        assertNull(ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), env, at(61)).until)
    }

    @Test
    fun `一轮结束：1 小时档不自动开，关了空闲压缩也一样`() {
        val tab = ready.copy(tier = hour).onEvent(KeepaliveEvent.Turn("s", at(60), hour), autoEnv.copy(idleCompaction = false), at(61))
        assertNull(tab.until)
    }

    @Test
    fun `一轮结束：手动开的较短保温被延长时仍算手动`() {
        val manual = ready.enabled(Duration.ofMinutes(15), env, at(10))
        val tab = manual.onEvent(KeepaliveEvent.Turn("s", at(600), five), autoEnv, at(601))
        assertEquals(at(601).plus(Duration.ofMinutes(30)), tab.until)
        assertFalse("仍算手动：设置里关掉自动保温时不受影响", tab.auto)
    }

    @Test
    fun `一轮结束：不缩短手动选的更长时长`() {
        val manual = ready.enabled(Duration.ofHours(2), env, at(10))
        val tab = manual.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(manual.until, tab.until)
        assertFalse(tab.auto)
    }

    @Test
    fun `mod 来问、保温中、到了该续的时刻：回现在续`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveReply(wakeAt = null, warm = true), keepaliveReply(on, env, at(270), asking = true))
    }

    @Test
    fun `mod 来问、保温中、还没到该续的时刻：回该续的时刻再来问`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveReply(wakeAt = at(270), warm = false), keepaliveReply(on, env, at(100), asking = true))
    }

    @Test
    fun `1 小时档在第 54 分钟续`() {
        val on = ready.copy(tier = hour).enabled(Duration.ofHours(2), env.copy(idleCompaction = false), at(10))
        assertEquals(at(3240), keepaliveReply(on, env.copy(idleCompaction = false), at(100), asking = true).wakeAt)
    }

    @Test
    fun `mod 来问、关着、能开：隔一个询问间隔再来问，只要那时缓存还活着`() {
        assertEquals("5 分钟档 30 秒", KeepaliveReply(at(130), false), keepaliveReply(ready, env, at(100), asking = true))
        assertEquals("快过期就不再问", KeepaliveReply(null, false), keepaliveReply(ready, env, at(270), asking = true))
        val hourTab = ready.copy(tier = hour)
        assertEquals("1 小时档 5 分钟", KeepaliveReply(at(400), false), keepaliveReply(hourTab, env.copy(idleCompaction = false), at(100), asking = true))
    }

    @Test
    fun `mod 来问、关着、只是暂时读不到档位：照常隔 30 秒再问`() {
        assertEquals(KeepaliveReply(at(130), false), keepaliveReply(ready.copy(tier = null), env, at(100), asking = true))
    }

    @Test
    fun `mod 来问、持久不能开：不再问`() {
        assertEquals("别的保温插件", KeepaliveReply(null, false), keepaliveReply(ready.copy(warmer = "cache-warmer"), env, at(100), asking = true))
        assertEquals("空闲压缩", KeepaliveReply(null, false), keepaliveReply(ready.copy(tier = hour), env, at(100), asking = true))
        assertEquals("mod 没加载", KeepaliveReply(null, false), keepaliveReply(ready.copy(modLoaded = false, sawRequest = true), env, at(100), asking = true))
    }

    @Test
    fun `mod 来问说模型正在生成：按进行中请求的发出时刻重新计时，不续，回新的该续时刻`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Ask("s", at(240), five, busy = true), env, at(270))
        assertEquals(at(240), tab.last)
        assertEquals(KeepaliveReply(at(510), warm = false), keepaliveReply(tab, env, at(270), asking = false))
        assertNull("到 4 分 55 秒也不会误判过期", keepaliveSettle(tab, env, at(295)).stopReason)
    }

    @Test
    fun `档位暂时读不到时按 1 小时为限接着问`() {
        assertEquals(KeepaliveReply(at(430), false), keepaliveReply(ready.copy(tier = null), env, at(400), asking = true))
        assertEquals(KeepaliveReply(null, false), keepaliveReply(ready.copy(tier = null), env, at(3580), asking = true))
    }

    @Test
    fun `mod 来问时带着最后一次请求时刻：缓存最后被用到的时刻往后挪`() {
        val tab = ready.onEvent(KeepaliveEvent.Ask("s", at(200), five), env, at(201))
        assertEquals(at(200), tab.last)
    }

    @Test
    fun `续成功：按续的请求发出时刻重新计时，连续丢失清零`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10)).copy(lostStreak = 1)
        val tab = on.onEvent(KeepaliveEvent.Result("s", "warmed", at(270)), env, at(271))
        assertEquals(at(270), tab.last)
        assertEquals(0, tab.lostStreak)
        assertEquals(KeepaliveReply(at(540), false), keepaliveReply(tab, env, at(271), asking = false))
    }

    @Test
    fun `续时缓存已丢失：按续的请求发出时刻重新计时，接着续`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Result("s", "lost", at(270)), env, at(271))
        assertEquals(at(270), tab.last)
        assertEquals(1, tab.lostStreak)
        assertEquals(on.until, tab.until)
    }

    @Test
    fun `连续两次续时缓存都已丢失：关着，写中转站没有保留缓存`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Result("s", "lost", at(270)), env, at(271))
            .onEvent(KeepaliveEvent.Result("s", "lost", at(540)), env, at(541))
        assertNull(tab.until)
        assertEquals("relay", tab.stopReason)
    }

    @Test
    fun `续的结果属于别的会话（续的过程中清空或切换了会话）：不算`() {
        val tab = ready.onEvent(KeepaliveEvent.Ended("s", "clear"), env, at(20))
        assertEquals(tab, tab.onEvent(KeepaliveEvent.Result("s", "warmed", at(270)), env, at(271)))
        val other = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(other, other.onEvent(KeepaliveEvent.Result("x", "failed", at(270)), env, at(271)))
    }

    @Test
    fun `压缩或换模型之后，之前那次续的结果不算`() {
        for (reason in listOf("compact", "model")) {
            val tab = ready.enabled(Duration.ofMinutes(30), env, at(10)).onEvent(KeepaliveEvent.Ended("s", reason), env, at(20))
            assertNull("$reason 后旧前缀的续上不算", tab.onEvent(KeepaliveEvent.Result("s", "warmed", at(15)), env, at(21)).last)
        }
    }

    @Test
    fun `续的结果早于缓存最后被用到的时刻（之后有更新的请求，如压缩后又过了一轮）：不算`() {
        val compacted = ready.enabled(Duration.ofMinutes(30), env, at(10)).onEvent(KeepaliveEvent.Ended("s", "compact"), env, at(20))
        val next = compacted.onEvent(KeepaliveEvent.Turn("s", at(30), five), autoEnv, at(31))
        assertEquals("压缩后这一轮照常自动开", next, next.onEvent(KeepaliveEvent.Result("s", "failed", at(15)), autoEnv, at(32)))
        assertEquals(next, next.onEvent(KeepaliveEvent.Result("s", "lost", at(15)), autoEnv, at(32)))
    }

    @Test
    fun `续的过程中用户点关：迟到的失败结果不改成停止原因，仍显示手动关过`() {
        val closed = ready.enabled(Duration.ofMinutes(30), env, at(10)).disabled()
        val tab = closed.onEvent(KeepaliveEvent.Result("s", "failed", at(270)), env, at(271))
        assertEquals(KeepaliveView.Off(stopReason = null, closedByUser = true), keepaliveView(tab, env, at(272)))
        val twice = closed.copy(lostStreak = 1).onEvent(KeepaliveEvent.Result("s", "lost", at(270)), env, at(271))
        assertEquals("第二次缓存已丢失也一样", KeepaliveView.Off(stopReason = null, closedByUser = true), keepaliveView(twice, env, at(272)))
    }

    @Test
    fun `续失败：关着，写保温请求失败`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Result("s", "failed", at(270)), env, at(271))
        assertNull(tab.until)
        assertEquals("failed", tab.stopReason)
    }

    @Test
    fun `发现缓存已过期：关着，手动和自动都一样，写缓存已过期`() {
        val manual = ready.enabled(Duration.ofHours(2), env, at(10))
        assertNull(keepaliveSettle(manual, env, at(295)).until)
        assertEquals("expired", keepaliveSettle(manual, env, at(295)).stopReason)
        val auto = ready.onEvent(KeepaliveEvent.Turn("s", t0, five), autoEnv, at(1))
        assertEquals("expired", keepaliveSettle(auto, autoEnv, at(295)).stopReason)
    }

    @Test
    fun `到截止时刻：关着，不写原因`() {
        val on = ready.copy(last = at(1700)).enabled(Duration.ofMinutes(30), env, at(1700)).copy(until = at(1800))
        val tab = keepaliveSettle(on, env, at(1800))
        assertNull(tab.until)
        assertNull(tab.stopReason)
    }

    @Test
    fun `压缩：关着，写对话已压缩，旧前缀不再有用`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Ended("s", "compact"), env, at(20))
        assertNull(tab.until)
        assertEquals("compact", tab.stopReason)
        assertNull(tab.last)
    }

    @Test
    fun `换模型：关着，写已切换模型，旧前缀不再有用`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.onEvent(KeepaliveEvent.Ended("s", "model"), env, at(20))
        assertNull(tab.until)
        assertEquals("model", tab.stopReason)
        assertNull(tab.last)
    }

    @Test
    fun `清空或切换会话：关着，会话 id、档位、最后请求、手动关过、停止原因全部清掉`() {
        for (reason in listOf("clear", "resume")) {
            val on = ready.copy(until = at(1800), closedByUser = true, stopReason = "failed", lostStreak = 1)
            val tab = on.onEvent(KeepaliveEvent.Ended("s", reason), env, at(20))
            assertEquals("$reason 后只留这次启动的信息", KeepaliveTab(modLoaded = true), tab)
        }
    }

    @Test
    fun `一轮结束换成了新会话：先清掉旧会话的状态`() {
        val old = ready.copy(closedByUser = true)
        val tab = old.onEvent(KeepaliveEvent.Turn("new", at(60), five), autoEnv, at(61))
        assertEquals("new", tab.sessionId)
        assertTrue("旧会话的手动关过不带到新会话", tab.until != null)
    }

    @Test
    fun `退出 Claude Code：关着，只留这次启动的信息`() {
        val on = ready.copy(warmer = null).enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveTab(modLoaded = true), on.onEvent(KeepaliveEvent.Ended("s", "exit"), env, at(20)))
    }

    @Test
    fun `设置里关掉自动保温：正在自动保温的立即关掉，手动开的不受影响`() {
        val auto = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertNull(keepaliveSettle(auto, env, at(62)).until)
        val manual = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(manual.until, keepaliveSettle(manual, env, at(62)).until)
    }

    @Test
    fun `回复里截止已过、已关或缓存已过期时不会让 mod 续`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val shortOn = on.copy(until = at(280))
        assertFalse("截止已过", keepaliveReply(keepaliveSettle(shortOn, env, at(280)), env, at(280), asking = true).warm)
        assertFalse("已关", keepaliveReply(on.disabled(), env, at(280), asking = true).warm)
        assertFalse("缓存已过期", keepaliveReply(keepaliveSettle(on, env, at(295)), env, at(295), asking = true).warm)
        assertTrue("对照：都没有时到点会续", keepaliveReply(on, env, at(280), asking = true).warm)
    }

    // ---- 4.1 按钮看到的状态

    @Test
    fun `按钮状态：保温中写截止和是不是自动开的`() {
        val auto = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofMinutes(30)), auto = true), keepaliveView(auto, autoEnv, at(62)))
    }

    @Test
    fun `按钮状态：不能开写原因，刚停止的带上停止原因`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.NoCache, "expired"), keepaliveView(keepaliveSettle(on, env, at(300)), env, at(300)))
    }

    @Test
    fun `按钮状态：关着时带上停止原因和手动关过`() {
        assertEquals(KeepaliveView.Off(stopReason = null, closedByUser = true), keepaliveView(ready.disabled(), env, at(10)))
        assertEquals(KeepaliveView.Off(stopReason = "model", closedByUser = false), keepaliveView(ready.copy(stopReason = "model"), env, at(10)))
    }
}
