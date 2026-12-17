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

    @Test
    fun `重启前的缓存只认同一会话：读到的记录不是 mod 报来的会话时不提`() {
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0))
        assertNull(restored.withTier(five, at(-60), transcriptSession = "other").carried)
        assertEquals(at(-60), restored.withTier(five, at(-60), transcriptSession = "s").carried)
        assertNull("启动后的请求不算重启前", restored.withTier(five, at(30), transcriptSession = "s").carried)
    }

    @Test
    fun `重启后发了消息、一轮结束：不再提重启前的缓存，照常保温`() {
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0)).withTier(five, at(-60), transcriptSession = "s")
        val turn = restored.onEvent(KeepaliveEvent.Turn("s", at(100), five), autoEnv, at(101))
        assertEquals(KeepaliveView.On(at(101).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(turn, autoEnv, at(101)))
    }

    // ---- 上下文不到起步值不续

    private val minEnv = autoEnv.copy(minTokens = 100_000)

    @Test
    fun `上下文不到设置里的起步值：一轮结束不开始保温，按钮写明还不够，mod 照常来问但不续`() {
        val tab = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five, prompt = 40_000), minEnv, at(61))
        assertNull("不开始倒计时", tab.until)
        assertEquals(KeepaliveView.Off(null, false, Duration.ofMinutes(30), smallBelow = 100_000), keepaliveView(tab, minEnv, at(61)))
        assertEquals("缓存没过期就隔 30 秒来问，不续", KeepaliveReply(at(91), false), keepaliveReply(tab, minEnv, at(61), asking = false))
        val warmAt = at(60).plus(five.warmDelay())
        assertFalse("到了该续的时刻来问也不续", keepaliveReply(tab, minEnv, warmAt, asking = true).warm)
    }

    @Test
    fun `上下文不够时手动选时长只记下，达到起步值的那一轮结束按它开始`() {
        val small = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five, prompt = 40_000), minEnv.copy(auto = null), at(61))
        val chosen = small.enabled(Duration.ofMinutes(15), minEnv.copy(auto = null), at(62))
        assertNull("选了也不倒计时", chosen.until)
        assertEquals(KeepaliveView.Off(null, false, Duration.ofMinutes(15), smallBelow = 100_000), keepaliveView(chosen, minEnv.copy(auto = null), at(62)))
        val grown = chosen.onEvent(KeepaliveEvent.Turn("s", at(200), five, prompt = 120_000), minEnv.copy(auto = null), at(201))
        assertEquals(at(201).plus(Duration.ofMinutes(15)), grown.until)
    }

    @Test
    fun `起步值为不限、或续问器没报上下文大小：照常保温`() {
        val unlimited = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five, prompt = 1_000), autoEnv, at(61))
        assertEquals("不限", at(61).plus(Duration.ofMinutes(30)), unlimited.until)
        val unknown = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), minEnv, at(61))
        assertEquals("没报上下文大小", at(61).plus(Duration.ofMinutes(30)), unknown.until)
    }

    @Test
    fun `保温中把起步值调高到超过当前上下文：立即停，按钮写明还不够`() {
        val on = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five, prompt = 60_000), autoEnv.copy(minTokens = 50_000), at(61))
        assertTrue(on.until != null)
        val settled = keepaliveSettle(on, minEnv, at(70))
        assertNull(settled.until)
        assertEquals(100_000L, (keepaliveView(settled, minEnv, at(70)) as KeepaliveView.Off).smallBelow)
    }

    @Test
    fun `上下文不够时调低起步值、再在按钮上选时长：mod 下次来问就续`() {
        val small = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five, prompt = 40_000), minEnv, at(61))
        val lowered = autoEnv.copy(minTokens = 30_000)
        val chosen = small.enabled(Duration.ofMinutes(30), lowered, at(100))
        assertEquals("立即倒计时", at(100).plus(Duration.ofMinutes(30)), chosen.until)
        val warmAt = at(60).plus(five.warmDelay())
        assertEquals("到点来问就续", KeepaliveReply(null, warm = true), keepaliveReply(chosen.onEvent(KeepaliveEvent.Ask("s", at(60), five), lowered, warmAt), lowered, warmAt, asking = true))
    }

    @Test
    fun `重启前的缓存在一轮结束或压缩后不再提`() {
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0)).withTier(five, at(-60), transcriptSession = "s")
        assertNull("一轮结束", restored.onEvent(KeepaliveEvent.Turn("s", at(30), five), env, at(31)).carried)
        assertNull("压缩", restored.onEvent(KeepaliveEvent.Ended("s", "compact"), env, at(31)).carried)
    }

    @Test
    fun `换了会话：上下文大小清掉，不拿旧会话的算`() {
        val old = ready.copy(prompt = 25_000)
        assertNull(old.onEvent(KeepaliveEvent.Ended("s", "clear"), env, at(10)).prompt)
        assertNull("报来别的会话 id", old.onEvent(KeepaliveEvent.Turn("t", at(20), five), env, at(21)).prompt)
    }

    // ---- 一轮跑得久时，靠会话记录里最新的请求判断缓存还活着

    @Test
    fun `一轮跑了十分钟、mod 中途没报：读到同一会话的最新请求后，选时长立刻开始倒计时`() {
        // mod 只在 t0 报过一轮结束；之后这一轮一直在跑，会话记录里最后一次请求在 9 分 50 秒。
        val stale = ready.copy(until = null)
        val now = at(600)
        assertEquals("只靠 mod 报的时刻会当成过期", KeepaliveBlock.NoCache, keepaliveBlock(stale, env, now))
        val read = stale.withTier(five, at(590), transcriptSession = "s")
        assertEquals(at(590), read.last)
        val view = keepaliveView(read.enabled(Duration.ofMinutes(30), env, now), env, now)
        assertEquals(KeepaliveView.On(now.plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), view)
    }

    @Test
    fun `上一轮结束两分钟、没发新消息就选 30 分钟：立刻倒计时，mod 一直在来问，到点真的续`() {
        // 设置里没开默认保温：上一轮结束后关着，但缓存还活着，mod 仍按档位隔一会儿来问。
        val turnEnd = ready.copy(last = null).onEvent(KeepaliveEvent.Turn("s", t0, five), env, at(1))
        val polling = keepaliveReply(turnEnd, env, at(1), asking = false)
        assertTrue("关着时 mod 也按时来问", polling.wakeAt != null && polling.wakeAt!!.isBefore(at(300)))
        val chosen = turnEnd.enabled(Duration.ofMinutes(30), env, at(120))
        assertEquals(KeepaliveView.On(at(120).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(chosen, env, at(120)))
        val warmAt = t0.plus(five.warmDelay())
        assertEquals("到该续的时刻 mod 来问，回复续", KeepaliveReply(null, warm = true), keepaliveReply(chosen.onEvent(KeepaliveEvent.Ask("s", t0, five), env, warmAt), env, warmAt, asking = true))
    }

    @Test
    fun `重启后恢复的会话还没发消息：mod 没有可重放的请求，选时长不倒计时，等下一轮结束开始`() {
        // 会话记录里一分钟前有请求（缓存在服务端还活着），但这次进程里 mod 还没报过请求，续不了。
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0))
        val now = at(100)
        val read = restored.withTier(five, at(-60), transcriptSession = "s")
        assertNull(read.last)
        val view = keepaliveView(read.enabled(Duration.ofMinutes(30), env, now), env, now)
        assertEquals("如实说重启前的缓存约几点过期、续不了", KeepaliveView.Off(null, false, Duration.ofMinutes(30), carriedUntil = at(240)), view)
        assertNull("过期之后不再提", keepaliveView(read.enabled(Duration.ofMinutes(30), env, now), env, at(240)).let { (it as KeepaliveView.Off).carriedUntil })
    }

    @Test
    fun `会话记录不是当前会话（清空、切换后 mod 还没报到）时，不拿它的请求时刻续`() {
        assertEquals("会话 id 不同", t0, ready.withTier(five, at(590), transcriptSession = "other").last)
        assertEquals("mod 还没报会话 id", null, KeepaliveTab(modLoaded = true).withTier(five, at(590), transcriptSession = "s").last)
        assertEquals("没给会话 id", t0, ready.withTier(five, at(590)).last)
        assertEquals("更早的请求不往回拨", t0, ready.copy(last = t0).withTier(five, t0.minusSeconds(30), transcriptSession = "s").last)
    }

    @Test
    fun `压缩、换模型后缓存作废：会话记录里的请求不能把它补回来，要等下一轮结束`() {
        for (reason in listOf("compact", "model")) {
            val dropped = ready.onEvent(KeepaliveEvent.Ended("s", reason), env, at(20))
            // 会话 id 没变，会话记录里最后一次请求还是压缩、换模型前后那一次。
            val read = dropped.withTier(five, at(15), transcriptSession = "s")
            assertNull(reason, read.last)
            assertEquals(reason, KeepaliveBlock.NoCache, keepaliveBlock(read, env, at(25)))
        }
    }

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

    // ---- 续问器说当前接口续不了（Freehand 走 anthropic 以外的接口）

    @Test
    fun `报到时说接口续不了：不能开、写接口不支持，也不再来问；Claude 的 mod 不报这一项时照常能开`() {
        val unwarmable = ready.onEvent(KeepaliveEvent.Hello("s", warmable = false), env, at(1))
        assertEquals(KeepaliveBlock.Unsupported, keepaliveBlock(unwarmable, env, at(10)))
        assertEquals("按钮置灰写原因", KeepaliveView.Blocked(KeepaliveBlock.Unsupported, null), keepaliveView(unwarmable, env, at(10)))
        assertEquals("不再来问", KeepaliveReply(null, false), keepaliveReply(unwarmable, env, at(100), asking = true))
        assertEquals("选时长不生效", unwarmable, unwarmable.enabled(Duration.ofMinutes(30), env, at(10)))
        val claude = ready.onEvent(KeepaliveEvent.Hello("s"), env, at(1))
        assertNull("不带这一项按续得了算", keepaliveBlock(claude, env, at(10)))
    }

    @Test
    fun `换回续得了的接口再报到：又能开；清空、切换会话不丢这一项`() {
        val unwarmable = ready.onEvent(KeepaliveEvent.Hello("s", warmable = false), env, at(1))
        assertNull("再报到说续得了", keepaliveBlock(unwarmable.onEvent(KeepaliveEvent.Hello("s", warmable = true), env, at(2)), env, at(10)))
        val switched = unwarmable.onEvent(KeepaliveEvent.Ended("s", "resume"), env, at(2))
        assertTrue("会话换了，接口没换", switched.unwarmable)
        assertTrue("换模型（同一接口）也不丢", unwarmable.onEvent(KeepaliveEvent.Ended("s", "model"), env, at(2)).unwarmable)
    }

    @Test
    fun `保温中报到说接口续不了：立即关掉`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertNull(on.onEvent(KeepaliveEvent.Hello("s", warmable = false), env, at(20)).until)
    }

    @Test
    fun `用户选时长：保温中，截止为现在加时长，成为这个会话的时长，清掉停止原因和手动关过`() {
        val tab = ready.copy(stopReason = "failed", closedByUser = true).enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(at(10).plus(Duration.ofMinutes(30)), tab.until)
        assertEquals(Duration.ofMinutes(30), tab.chosen)
        assertNull(tab.stopReason)
        assertFalse(tab.closedByUser)
    }

    @Test
    fun `一轮还没结束、暂时没有可续的缓存时也能选：只记下时长，这一轮结束后按它开始`() {
        val firstTurn = ready.copy(last = null, tier = null)
        val chosen = firstTurn.enabled(Duration.ofHours(1), env, at(10))
        assertNull("现在还不能续，先不开", chosen.until)
        assertEquals(Duration.ofHours(1), chosen.chosen)
        assertEquals("悬停可知下一轮结束后开始", KeepaliveView.Off(null, false, resumeSpan = Duration.ofHours(1)), keepaliveView(chosen, env, at(11)))
        val ended = chosen.onEvent(KeepaliveEvent.Turn("s", at(600), five), env, at(601))
        assertEquals(at(601).plus(Duration.ofHours(1)), ended.until)
    }

    @Test
    fun `持久不能开时选时长不生效`() {
        val tab = ready.copy(modLoaded = false, sawRequest = true).enabled(Duration.ofMinutes(30), env, at(10))
        assertNull(tab.until)
        assertNull(tab.chosen)
    }

    @Test
    fun `用户点关：关着，没有保温时长，下一轮也不打开，也不显示会恢复`() {
        val tab = ready.enabled(Duration.ofMinutes(30), env, at(10)).disabled()
        assertNull(tab.until)
        assertNull(tab.chosen)
        assertTrue(tab.closedByUser)
        assertEquals(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null), keepaliveView(tab, autoEnv, at(11)))
        val next = tab.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertNull("设置里的默认值也不让它打开", next.until)
    }

    @Test
    fun `一轮结束：记下最后一次请求时刻，清掉停止原因`() {
        val tab = ready.copy(stopReason = "compact").onEvent(KeepaliveEvent.Turn("s", at(60), five), env, at(61))
        assertEquals(at(60), tab.last)
        assertNull(tab.stopReason)
    }

    @Test
    fun `没选过时按设置里的默认时长，从一轮结束时起保温`() {
        val tab = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(at(61).plus(Duration.ofMinutes(30)), tab.until)
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(tab, autoEnv, at(62)))
    }

    @Test
    fun `一轮结束：设置里没有默认值、会话也没选过时不开`() {
        assertNull(ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), env, at(61)).until)
    }

    @Test
    fun `会话里选的时长每轮结束都从这一刻顺延`() {
        val chosen = ready.enabled(Duration.ofHours(1), env, at(10))
        val turn1 = chosen.onEvent(KeepaliveEvent.Turn("s", at(3000), five), env, at(3000))
        assertEquals("设置里没有默认值也照样顺延", at(3000).plus(Duration.ofHours(1)), turn1.until)
        val turn2 = turn1.onEvent(KeepaliveEvent.Turn("s", at(3200), five), autoEnv, at(3200))
        assertEquals("设置里有默认值时仍按选的", at(3200).plus(Duration.ofHours(1)), turn2.until)
    }

    @Test
    fun `会话里选的比默认值短时以选的为准`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), autoEnv, at(10))
        val tab = chosen.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(at(61).plus(Duration.ofMinutes(15)), tab.until)
    }

    @Test
    fun `点了正是默认值的时长：从现在起重新计时，但仍跟着设置里的默认值走`() {
        val restarted = ready.enabled(Duration.ofMinutes(30), autoEnv, at(10))
        assertEquals("从现在起按它保温", at(10).plus(Duration.ofMinutes(30)), restarted.until)
        assertNull("不记为会话自己选的", restarted.chosen)
        val changed = autoEnv.copy(auto = Duration.ofMinutes(15))
        assertEquals("之后改了默认值，下一轮结束按新默认值", at(61).plus(Duration.ofMinutes(15)), restarted.onEvent(KeepaliveEvent.Turn("s", at(60), five), changed, at(61)).until)
        val custom = ready.enabled(Duration.ofHours(1), autoEnv, at(10)).enabled(Duration.ofMinutes(30), autoEnv, at(20))
        assertEquals("另选过的再改回默认值那个时长，仍记为自己选的", Duration.ofMinutes(30), custom.chosen)
    }

    @Test
    fun `保温中改选更短的时长：截止按现在加新时长`() {
        val long = ready.enabled(Duration.ofHours(5), env, at(10))
        val short = long.enabled(Duration.ofMinutes(15), env, at(20))
        assertEquals(at(20).plus(Duration.ofMinutes(15)), short.until)
    }

    @Test
    fun `保温时长不比档位长时不保温：1 小时档上默认 30 分钟不开，选 2 小时照常`() {
        val hourReady = ready.copy(tier = hour)
        val hourEnv = autoEnv.copy(idleCompaction = false)
        assertNull("默认 30 分钟", hourReady.onEvent(KeepaliveEvent.Turn("s", at(60), hour), hourEnv, at(61)).until)
        val chosen = hourReady.enabled(Duration.ofHours(2), hourEnv, at(10))
        assertEquals("选 2 小时", at(61).plus(Duration.ofHours(2)), chosen.onEvent(KeepaliveEvent.Turn("s", at(60), hour), hourEnv, at(61)).until)
    }

    @Test
    fun `选了 15 分钟后档位变成 1 小时：不保温`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), env, at(10))
        val tab = chosen.onEvent(KeepaliveEvent.Turn("s", at(60), hour), env.copy(idleCompaction = false), at(61))
        assertNull(tab.until)
    }

    // ---- 档位中途变了（换模型会整个清掉，这里是没换模型档位也变了的情况）：时长按当下这一档的上限收

    private val hourEnv = env.copy(idleCompaction = false)

    @Test
    fun `1 小时档选了 5 小时，之后成了 5 分钟档：每轮结束按 2 小时保温，按钮写 2 小时`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val tab = chosen.onEvent(KeepaliveEvent.Turn("s", at(60), five), hourEnv, at(61))
        assertEquals(at(61).plus(Duration.ofHours(2)), tab.until)
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofHours(2)), Duration.ofHours(2)), keepaliveView(tab, hourEnv, at(62)))
    }

    @Test
    fun `改小设置里的默认时长：正在倒计时的这一轮不受影响，下一轮结束起按新时长`() {
        val sixty = env.copy(auto = Duration.ofMinutes(60))
        val on = ready.onEvent(KeepaliveEvent.Turn("s", at(0), five), sixty, at(1))
        assertEquals(at(1).plus(Duration.ofMinutes(60)), on.until)
        val fifteen = env.copy(auto = Duration.ofMinutes(15))
        assertEquals("这一轮照原来的截止", at(1).plus(Duration.ofMinutes(60)), keepaliveSettle(on.copy(last = at(290)), fifteen, at(300)).until)
        val next = on.copy(last = at(290)).onEvent(KeepaliveEvent.Turn("s", at(400), five), fifteen, at(401))
        assertEquals("下一轮结束起按 15 分钟", at(401).plus(Duration.ofMinutes(15)), next.until)
    }

    @Test
    fun `档位变回 1 小时档：又按原来选的 5 小时`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val onFive = chosen.onEvent(KeepaliveEvent.Turn("s", at(60), five), hourEnv, at(61))
        val back = onFive.onEvent(KeepaliveEvent.Turn("s", at(120), hour), hourEnv, at(121))
        assertEquals(at(121).plus(Duration.ofHours(5)), back.until)
    }

    @Test
    fun `换模型后保温从头来：选过的时长、手动关过、档位都清掉，会话 id 留着`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val switched = chosen.onEvent(KeepaliveEvent.Ended("s", "model"), hourEnv, at(20))
        assertNull("选过的时长", switched.chosen)
        assertNull("档位", switched.tier)
        assertEquals("会话 id", "s", switched.sessionId)
        assertEquals("停止原因", "model", switched.stopReason)
        val closed = ready.disabled().onEvent(KeepaliveEvent.Ended("s", "model"), env, at(20))
        assertFalse("手动关过", closed.closedByUser)
    }

    @Test
    fun `换模型后下一轮结束：没选过就按设置里的默认值，新档位重新读进来`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv.copy(auto = Duration.ofMinutes(30)), at(10))
        val autoHour = hourEnv.copy(auto = Duration.ofMinutes(30))
        val switched = chosen.onEvent(KeepaliveEvent.Ended("s", "model"), autoHour, at(20))
        val next = switched.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoHour, at(61))
        assertEquals(five, next.tier)
        assertEquals("按默认 30 分钟，不是原来的 5 小时", at(61).plus(Duration.ofMinutes(30)), next.until)
    }

    @Test
    fun `压缩不换模型：选过的时长和档位都留着`() {
        val chosen = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val compacted = chosen.onEvent(KeepaliveEvent.Ended("s", "compact"), env, at(20))
        assertEquals(five, compacted.tier)
        assertEquals(Duration.ofMinutes(30), compacted.chosen)
    }

    @Test
    fun `下拉的选项与生效的时长用同一个上限：选项里最长的那项原样生效`() {
        assertEquals(Duration.ofHours(2), keepaliveEffectiveSpan(keepaliveOptions(five).last(), five))
        assertEquals(Duration.ofHours(5), keepaliveEffectiveSpan(keepaliveOptions(hour).last(), hour))
    }

    @Test
    fun `闲置到点暂停后下一轮结束按原时长恢复，悬停可知会恢复`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), env, at(10))
        val paused = keepaliveSettle(chosen.copy(last = at(890)), env, at(910))
        assertNull(paused.until)
        assertEquals(KeepaliveView.Off(null, false, resumeSpan = Duration.ofMinutes(15)), keepaliveView(paused, env, at(911)))
        val back = paused.onEvent(KeepaliveEvent.Turn("s", at(2000), five), env, at(2001))
        assertEquals(at(2001).plus(Duration.ofMinutes(15)), back.until)
    }

    @Test
    fun `还没开始或暂停着时点关：下一轮结束不再开，按钮显示手动关过`() {
        val waiting = ready.copy(last = null, tier = null).enabled(Duration.ofHours(1), env, at(10)).disabled()
        assertEquals(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null), keepaliveView(waiting, autoEnv, at(11)))
        assertNull("第一轮结束也不开", waiting.onEvent(KeepaliveEvent.Turn("s", at(600), five), autoEnv, at(601)).until)
        val paused = keepaliveSettle(ready.enabled(Duration.ofMinutes(15), env, at(10)).copy(last = at(890)), env, at(910)).disabled()
        assertEquals(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null), keepaliveView(paused, autoEnv, at(911)))
        assertNull("闲置暂停后也不再恢复", paused.onEvent(KeepaliveEvent.Turn("s", at(2000), five), autoEnv, at(2001)).until)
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
    fun `设置里关掉默认保温：没选过的立即关掉，选过的不受影响`() {
        val byDefault = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertNull(keepaliveSettle(byDefault, env, at(62)).until)
        val chosen = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(chosen.until, keepaliveSettle(chosen, env, at(62)).until)
    }

    @Test
    fun `清空或切换会话后选过的时长不带过去`() {
        val chosen = ready.enabled(Duration.ofHours(2), env, at(10))
        assertNull("清空", chosen.onEvent(KeepaliveEvent.Ended("s", "clear"), env, at(20)).chosen)
        assertNull("切换到别的会话", chosen.onEvent(KeepaliveEvent.Ended("s", "resume"), env, at(20)).chosen)
        assertNull("一轮结束报来新会话", chosen.onEvent(KeepaliveEvent.Turn("new", at(60), five), env, at(61)).chosen)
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
    fun `按钮状态：保温中写截止和保温时长`() {
        val auto = ready.onEvent(KeepaliveEvent.Turn("s", at(60), five), autoEnv, at(61))
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(auto, autoEnv, at(62)))
    }

    @Test
    fun `按钮状态：持久不能开写原因，刚停止的带上停止原因`() {
        val stopped = ready.copy(modLoaded = false, sawRequest = true, stopReason = "failed")
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, "failed"), keepaliveView(stopped, env, at(10)))
    }

    @Test
    fun `按钮状态：缓存过期停止后按关着显示，写停止原因，仍带着会话的保温时长`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveView.Off("expired", false, resumeSpan = Duration.ofMinutes(30)), keepaliveView(keepaliveSettle(on, env, at(300)), env, at(300)))
    }

    @Test
    fun `按钮状态：关着时带上停止原因和手动关过`() {
        assertEquals(KeepaliveView.Off(stopReason = null, closedByUser = true), keepaliveView(ready.disabled(), env, at(10)))
        assertEquals(KeepaliveView.Off(stopReason = "model", closedByUser = false), keepaliveView(ready.copy(stopReason = "model"), env, at(10)))
    }
}
