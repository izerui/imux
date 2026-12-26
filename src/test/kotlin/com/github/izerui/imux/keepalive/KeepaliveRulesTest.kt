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
    private val env = KeepaliveEnv(running = true, auto = null)
    private val autoEnv = env.copy(auto = Duration.ofMinutes(30))

    /** 这次启动已加载、续问器 i 报过一份：会话 s 在 t0 做完过一次请求、5 分钟档。 */
    private val ready = KeepaliveTab(modLoaded = true, sessionId = "s", tier = five, last = t0, requestAt = t0, instance = "i", seq = 1)
    private fun at(seconds: Long): Instant = t0.plusSeconds(seconds)

    // ---- 续问器：从标签上记着的状态接着报下一份（编号加一），只改这一份里变了的那几项。
    // 测试里的续问器就是一个状态一致、报告按顺序送到的续问器；乱序、丢失另有用例直接构造报告。

    private fun KeepaliveTab.next(
        env: KeepaliveEnv, now: Instant, kind: KeepaliveReport.Kind = KeepaliveReport.Kind.STATE, tier: KeepaliveTier? = five,
        change: KeepaliveReport.() -> KeepaliveReport = { this },
    ): KeepaliveTab = onReport(state(kind, tier).change().let { if (it.lastAt == null) it.copy(tier = null) else it }, env, now)

    /** 续问器眼下的状态（标签上记着的），编号接着往下。档位是 imux 读到的：报告里没有请求时 imux 不去读（见 next）。 */
    private fun KeepaliveTab.state(kind: KeepaliveReport.Kind = KeepaliveReport.Kind.STATE, tier: KeepaliveTier? = five) = KeepaliveReport(
        instance = instance ?: "i", seq = seq + 1, kind = kind, sessionId = sessionId, warmable = !unwarmable,
        inTurn = inTurn, askingAt = askingAt, turnEndAt = turnEndAt, epoch = epoch, lastAt = requestAt, prompt = prompt, tier = tier,
        warm = warmAt?.let { KeepaliveWarm(it, "warmed", 0) },
    )

    /** 主对话的一次请求（在 [at] 发出）做完了，这一轮还在进行。 */
    private fun KeepaliveTab.step(
        at: Instant, env: KeepaliveEnv, now: Instant, tier: KeepaliveTier? = five, prompt: Long? = this.prompt, session: String? = sessionId ?: "s",
    ) = next(env, now, tier = tier) { copy(sessionId = session, inTurn = true, lastAt = at, prompt = prompt) }

    /** 一轮结束（在 [now]），最后做完的那次请求在 [at] 发出。 */
    private fun KeepaliveTab.turnEnd(
        at: Instant, env: KeepaliveEnv, now: Instant, tier: KeepaliveTier? = five, prompt: Long? = this.prompt, session: String? = sessionId ?: "s",
    ) = next(env, now, tier = tier) { copy(sessionId = session, inTurn = false, turnEndAt = now, lastAt = at, prompt = prompt) }

    /** 到点来问；[busyAt] 不为 null 是模型正在生成、那次请求在它发出。 */
    private fun KeepaliveTab.ask(env: KeepaliveEnv, now: Instant, busyAt: Instant? = null, tier: KeepaliveTier? = five) =
        next(env, now, KeepaliveReport.Kind.ASK, tier) { copy(busyAt = busyAt) }

    /** 续的结果：续的那次请求在 [at] 发出；[lostStreak] 是续问器算的连续几次读到的缓存不足一半。 */
    private fun KeepaliveTab.result(outcome: String, at: Instant, env: KeepaliveEnv, now: Instant, lostStreak: Int = if (outcome == "lost") 1 else 0) =
        next(env, now) { copy(warm = KeepaliveWarm(at, outcome, lostStreak)) }

    /** 压缩、换模型（缓存作废），或清空、切换、退出（会话结束，新会话还没出现）。 */
    private fun KeepaliveTab.ended(reason: String, env: KeepaliveEnv, now: Instant) = next(env, now, tier = five.takeIf { reason == "compact" || reason == "model" }) {
        when (reason) {
            "compact", "model" -> copy(epoch = epoch + 1, epochReason = reason, epochAt = now, lastAt = null, prompt = null, warm = null)
            else -> copy(sessionId = null, inTurn = false, turnEndAt = null, lastAt = null, prompt = null, warm = null)
        }
    }

    /** 打开会话（Freehand 打开、或换了接口再报）：换到别的会话时旧缓存不算；[warmable] 是当前接口续不续得了。 */
    private fun KeepaliveTab.opened(env: KeepaliveEnv, now: Instant, session: String? = "s", warmable: Boolean = true) = next(env, now) {
        if (session == sessionId) copy(warmable = warmable)
        else copy(sessionId = session, warmable = warmable, inTurn = false, turnEndAt = null, lastAt = null, prompt = null, warm = null)
    }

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
        val turn = restored.turnEnd(at(100), autoEnv, at(101))
        assertEquals(KeepaliveView.On(at(101).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(turn, autoEnv, at(101)))
    }

    // ---- 上下文不到起步值不续

    private val minEnv = autoEnv.copy(minTokens = 100_000)

    @Test
    fun `上下文不到设置里的起步值：一轮结束不开始保温，按钮写明还不够，mod 照常来问但不续`() {
        val tab = ready.turnEnd(at(60), minEnv, at(61), prompt = 40_000)
        assertFalse("不开始保温", keepaliveOn(tab, minEnv, at(61)))
        assertEquals(KeepaliveView.Off(null, false, Duration.ofMinutes(30), smallBelow = 100_000), keepaliveView(tab, minEnv, at(61)))
        assertEquals("缓存没过期就隔 30 秒来问，不续", KeepaliveReply(at(91), false), keepaliveReply(tab, minEnv, at(61), asking = false))
        val warmAt = at(60).plus(five.warmDelay())
        assertFalse("到了该续的时刻来问也不续", keepaliveReply(tab, minEnv, warmAt, asking = true).warm)
    }

    @Test
    fun `上下文不到起步值、缓存随后过期：按钮仍写明还不够，不退回显示所选时长`() {
        val tab = ready.turnEnd(at(60), minEnv, at(61), prompt = 80_000)
        val expired = keepaliveSettle(tab, minEnv, at(400))
        assertEquals(KeepaliveView.Off(null, false, Duration.ofMinutes(30), smallBelow = 100_000), keepaliveView(expired, minEnv, at(400)))
    }

    @Test
    fun `上下文不够时手动选时长只记下，达到起步值的那一轮结束按它开始`() {
        val small = ready.turnEnd(at(60), minEnv.copy(auto = null), at(61), prompt = 40_000)
        val chosen = small.enabled(Duration.ofMinutes(15), minEnv.copy(auto = null), at(62))
        assertFalse("选了也不保温", keepaliveOn(chosen, minEnv.copy(auto = null), at(62)))
        assertEquals(KeepaliveView.Off(null, false, Duration.ofMinutes(15), smallBelow = 100_000), keepaliveView(chosen, minEnv.copy(auto = null), at(62)))
        val grown = chosen.turnEnd(at(200), minEnv.copy(auto = null), at(201), prompt = 120_000)
        assertEquals(at(201).plus(Duration.ofMinutes(15)), grown.until)
    }

    @Test
    fun `起步值为不限、或续问器没报上下文大小：照常保温`() {
        val unlimited = ready.turnEnd(at(60), autoEnv, at(61), prompt = 1_000)
        assertEquals("不限", at(61).plus(Duration.ofMinutes(30)), unlimited.until)
        val unknown = ready.turnEnd(at(60), minEnv, at(61))
        assertEquals("没报上下文大小", at(61).plus(Duration.ofMinutes(30)), unknown.until)
    }

    @Test
    fun `保温中把起步值调高到超过当前上下文：立即停，按钮写明还不够`() {
        val on = ready.turnEnd(at(60), autoEnv.copy(minTokens = 50_000), at(61), prompt = 60_000)
        assertTrue(on.until != null)
        val settled = keepaliveSettle(on, minEnv, at(70))
        assertFalse(keepaliveOn(settled, minEnv, at(70)))
        assertEquals(100_000L, (keepaliveView(settled, minEnv, at(70)) as KeepaliveView.Off).smallBelow)
    }

    @Test
    fun `上下文不够时调低起步值、再在按钮上选时长：mod 下次来问就续`() {
        val small = ready.turnEnd(at(60), minEnv, at(61), prompt = 40_000)
        val lowered = autoEnv.copy(minTokens = 30_000)
        val chosen = small.enabled(Duration.ofMinutes(30), lowered, at(100))
        assertEquals("立即倒计时", at(100).plus(Duration.ofMinutes(30)), chosen.until)
        val warmAt = at(60).plus(five.warmDelay())
        assertEquals("到点来问就续", KeepaliveReply(null, warm = true), keepaliveReply(chosen.ask(lowered, warmAt), lowered, warmAt, asking = true))
    }

    @Test
    fun `重启前的缓存在一轮结束或压缩后不再提`() {
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0)).withTier(five, at(-60), transcriptSession = "s")
        assertNull("一轮结束", restored.turnEnd(at(30), env, at(31)).carried)
        assertNull("压缩", restored.ended("compact", env, at(31)).carried)
    }

    @Test
    fun `换了会话：上下文大小清掉，不拿旧会话的算`() {
        val old = ready.copy(prompt = 25_000)
        assertNull(old.ended("clear", env, at(10)).prompt)
        assertNull("报来别的会话 id、还没报它的上下文大小", old.turnEnd(at(20), env, at(21), session = "t", prompt = null).prompt)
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
        val turnEnd = ready.copy(last = null).turnEnd(t0, env, at(1))
        val polling = keepaliveReply(turnEnd, env, at(1), asking = false)
        assertTrue("关着时 mod 也按时来问", polling.wakeAt != null && polling.wakeAt!!.isBefore(at(300)))
        val chosen = turnEnd.enabled(Duration.ofMinutes(30), env, at(120))
        assertEquals(KeepaliveView.On(at(120).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(chosen, env, at(120)))
        val warmAt = t0.plus(five.warmDelay())
        assertEquals("到该续的时刻 mod 来问，回复续", KeepaliveReply(null, warm = true), keepaliveReply(chosen.ask(env, warmAt), env, warmAt, asking = true))
    }

    @Test
    fun `重启后恢复的会话还没发消息：mod 没有可重放的请求，选时长不倒计时，等下一轮结束开始`() {
        // 会话记录里一分钟前有请求（缓存在服务端还活着），但这次进程里 mod 还没报过请求，续不了。
        val restored = KeepaliveTab(modLoaded = true, sessionId = "s", launchedAt = at(0))
        val now = at(100)
        val read = restored.withTier(five, at(-60), transcriptSession = "s")
        assertNull(read.last)
        val view = keepaliveView(read.enabled(Duration.ofMinutes(30), env, now), env, now)
        assertEquals("如实说重启前的缓存约几点过期、续不了", KeepaliveView.Off(null, false, Duration.ofMinutes(30), carriedUntil = at(240), noCache = true), view)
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
            val dropped = ready.ended(reason, env, at(20))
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
    fun `1 小时档能开：不看 Claude Code 的空闲自动压缩（缓存续着它就用不上摘要）`() {
        assertNull(keepaliveBlock(ready.copy(tier = hour), env, at(10)))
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
        assertTrue(KeepaliveTab().opened(env, t0).modLoaded)
    }

    // ---- 续问器说当前接口续不了（Freehand 走 anthropic 以外的接口）

    @Test
    fun `报到时说接口续不了：不能开、写接口不支持，也不再来问；Claude 的 mod 不报这一项时照常能开`() {
        val unwarmable = ready.opened(env, at(1), warmable = false)
        assertEquals(KeepaliveBlock.Unsupported, keepaliveBlock(unwarmable, env, at(10)))
        assertEquals("按钮置灰写原因", KeepaliveView.Blocked(KeepaliveBlock.Unsupported, null), keepaliveView(unwarmable, env, at(10)))
        assertEquals("不再来问", KeepaliveReply(null, false), keepaliveReply(unwarmable, env, at(100), asking = true))
        assertEquals("选时长不生效", unwarmable, unwarmable.enabled(Duration.ofMinutes(30), env, at(10)))
        val claude = ready.opened(env, at(1))
        assertNull("不带这一项按续得了算", keepaliveBlock(claude, env, at(10)))
    }

    @Test
    fun `换回续得了的接口再报到：又能开；清空、切换会话不丢这一项`() {
        val unwarmable = ready.opened(env, at(1), warmable = false)
        assertNull("再报到说续得了", keepaliveBlock(unwarmable.opened(env, at(2), warmable = true), env, at(10)))
        val switched = unwarmable.ended("resume", env, at(2))
        assertTrue("会话换了，接口没换", switched.unwarmable)
        assertTrue("换模型（同一接口）也不丢", unwarmable.ended("model", env, at(2)).unwarmable)
    }

    @Test
    fun `保温中报到说接口续不了：立即关掉`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertFalse(keepaliveOn(on.opened(env, at(20), warmable = false), env, at(20)))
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
    fun `一轮还没结束、暂时没有可续的缓存时也能选：只记下时长，下一次请求做完后按它开始`() {
        val firstTurn = ready.copy(last = null, tier = null)
        val chosen = firstTurn.enabled(Duration.ofHours(1), env, at(10))
        assertFalse("现在还不能续，先不开", keepaliveOn(chosen, env, at(10)))
        assertEquals(Duration.ofHours(1), chosen.chosen)
        assertEquals("悬停可知下一次请求后开始", KeepaliveView.Off(null, false, resumeSpan = Duration.ofHours(1), noCache = true), keepaliveView(chosen, env, at(11)))
        val ended = chosen.turnEnd(at(600), env, at(601))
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
        val next = tab.turnEnd(at(60), autoEnv, at(61))
        assertNull("设置里的默认值也不让它打开", next.until)
    }

    @Test
    fun `一轮结束：记下最后一次请求时刻，清掉停止原因`() {
        val tab = ready.copy(stopReason = "compact", stoppedAt = at(30)).turnEnd(at(60), env, at(61))
        assertEquals(at(60), tab.last)
        assertNull(tab.stopReason)
    }

    @Test
    fun `没选过时按设置里的默认时长，从一轮结束时起保温`() {
        val tab = ready.turnEnd(at(60), autoEnv, at(61))
        assertEquals(at(61).plus(Duration.ofMinutes(30)), tab.until)
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(tab, autoEnv, at(62)))
    }

    @Test
    fun `一轮结束：设置里没有默认值、会话也没选过时不开`() {
        assertNull(ready.turnEnd(at(60), env, at(61)).until)
    }

    @Test
    fun `会话里选的时长每轮结束都从这一刻顺延`() {
        val chosen = ready.enabled(Duration.ofHours(1), env, at(10))
        val turn1 = chosen.turnEnd(at(3000), env, at(3000))
        assertEquals("设置里没有默认值也照样顺延", at(3000).plus(Duration.ofHours(1)), turn1.until)
        val turn2 = turn1.turnEnd(at(3200), autoEnv, at(3200))
        assertEquals("设置里有默认值时仍按选的", at(3200).plus(Duration.ofHours(1)), turn2.until)
    }

    @Test
    fun `会话里选的比默认值短时以选的为准`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), autoEnv, at(10))
        val tab = chosen.turnEnd(at(60), autoEnv, at(61))
        assertEquals(at(61).plus(Duration.ofMinutes(15)), tab.until)
    }

    @Test
    fun `点了正是默认值的时长：从现在起重新计时，但仍跟着设置里的默认值走`() {
        val restarted = ready.enabled(Duration.ofMinutes(30), autoEnv, at(10))
        assertEquals("从现在起按它保温", at(10).plus(Duration.ofMinutes(30)), restarted.until)
        assertNull("不记为会话自己选的", restarted.chosen)
        val changed = autoEnv.copy(auto = Duration.ofMinutes(15))
        assertEquals("之后改了默认值，下一轮结束按新默认值", at(61).plus(Duration.ofMinutes(15)), restarted.turnEnd(at(60), changed, at(61)).until)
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
    fun `1 小时档没有自己的默认时长时，5 分钟档的默认 30 分钟不拿来用；选 3 小时照常`() {
        val hourReady = ready.copy(tier = hour)
        val hourEnv = autoEnv
        assertNull("默认 30 分钟", hourReady.turnEnd(at(60), hourEnv, at(61), tier = hour).until)
        val chosen = hourReady.enabled(Duration.ofHours(3), hourEnv, at(10))
        assertEquals("选 3 小时", at(61).plus(Duration.ofHours(3)), chosen.turnEnd(at(60), hourEnv, at(61), tier = hour).until)
    }

    @Test
    fun `两档各按设置里自己的默认时长：5 分钟档 30 分钟，1 小时档 3 小时`() {
        val both = autoEnv.copy(autoHour = Duration.ofHours(3))
        assertEquals("5 分钟档", at(61).plus(Duration.ofMinutes(30)), ready.turnEnd(at(60), both, at(61)).until)
        val hourTab = ready.copy(tier = hour).turnEnd(at(60), both, at(61), tier = hour)
        assertEquals("1 小时档", at(61).plus(Duration.ofHours(3)), hourTab.until)
        assertEquals("1 小时档按钮写 3 小时", KeepaliveView.On(at(61).plus(Duration.ofHours(3)), Duration.ofHours(3)), keepaliveView(hourTab, both, at(62)))
    }

    @Test
    fun `1 小时档点了打勾的默认 3 小时只为重新计时：仍跟着设置走，选 7 小时记为会话自己的`() {
        val both = autoEnv.copy(autoHour = Duration.ofHours(3))
        val hourReady = ready.copy(tier = hour)
        assertNull("默认 3 小时", hourReady.enabled(Duration.ofHours(3), both, at(10)).chosen)
        assertEquals("7 小时", Duration.ofHours(7), hourReady.enabled(Duration.ofHours(7), both, at(10)).chosen)
    }

    @Test
    fun `选了 15 分钟后档位变成 1 小时：不保温`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), env, at(10))
        val tab = chosen.turnEnd(at(60), env, at(61), tier = hour)
        assertNull(tab.until)
    }

    // ---- 档位中途变了（换模型会整个清掉，这里是没换模型档位也变了的情况）：时长按当下这一档的上限收

    private val hourEnv = env

    @Test
    fun `1 小时档选了 5 小时，之后成了 5 分钟档：每轮结束按 2 小时保温，按钮写 2 小时`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val tab = chosen.turnEnd(at(60), hourEnv, at(61))
        assertEquals(at(61).plus(Duration.ofHours(2)), tab.until)
        assertEquals(KeepaliveView.On(at(61).plus(Duration.ofHours(2)), Duration.ofHours(2)), keepaliveView(tab, hourEnv, at(62)))
    }

    @Test
    fun `改小设置里的默认时长：正在倒计时的这一轮不受影响，下一轮结束起按新时长`() {
        val sixty = env.copy(auto = Duration.ofMinutes(60))
        val on = ready.turnEnd(at(0), sixty, at(1))
        assertEquals(at(1).plus(Duration.ofMinutes(60)), on.until)
        val fifteen = env.copy(auto = Duration.ofMinutes(15))
        assertEquals("这一轮照原来的截止", at(1).plus(Duration.ofMinutes(60)), keepaliveSettle(on.copy(last = at(290)), fifteen, at(300)).until)
        val next = on.copy(last = at(290)).turnEnd(at(400), fifteen, at(401))
        assertEquals("下一轮结束起按 15 分钟", at(401).plus(Duration.ofMinutes(15)), next.until)
    }

    @Test
    fun `档位变回 1 小时档：又按原来选的 5 小时`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val onFive = chosen.turnEnd(at(60), hourEnv, at(61))
        val back = onFive.turnEnd(at(120), hourEnv, at(121), tier = hour)
        assertEquals(at(121).plus(Duration.ofHours(5)), back.until)
    }

    @Test
    fun `换模型后保温从头来：选过的时长、手动关过、档位都清掉，会话 id 留着`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv, at(10))
        val switched = chosen.ended("model", hourEnv, at(20))
        assertNull("选过的时长", switched.chosen)
        assertNull("档位", switched.tier)
        assertEquals("会话 id", "s", switched.sessionId)
        assertEquals("停止原因", "model", switched.stopReason)
        val closed = ready.disabled().ended("model", env, at(20))
        assertFalse("手动关过", closed.closedByUser)
    }

    @Test
    fun `换模型后下一轮结束：没选过就按设置里的默认值，新档位重新读进来`() {
        val chosen = ready.copy(tier = hour).enabled(Duration.ofHours(5), hourEnv.copy(auto = Duration.ofMinutes(30)), at(10))
        val autoHour = hourEnv.copy(auto = Duration.ofMinutes(30))
        val switched = chosen.ended("model", autoHour, at(20))
        val next = switched.turnEnd(at(60), autoHour, at(61))
        assertEquals(five, next.tier)
        assertEquals("按默认 30 分钟，不是原来的 5 小时", at(61).plus(Duration.ofMinutes(30)), next.until)
    }

    @Test
    fun `压缩不换模型：选过的时长和档位都留着`() {
        val chosen = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val compacted = chosen.ended("compact", env, at(20))
        assertEquals(five, compacted.tier)
        assertEquals(Duration.ofMinutes(30), compacted.chosen)
    }

    @Test
    fun `下拉的选项与生效的时长用同一个上限：选项里最长的那项原样生效`() {
        assertEquals(Duration.ofHours(2), keepaliveEffectiveSpan(keepaliveOptions(five).last(), five))
        assertEquals(Duration.ofHours(10), keepaliveEffectiveSpan(keepaliveOptions(hour).last(), hour))
    }

    // ---- 一轮还在进行时不按闲置停

    @Test
    fun `一轮还在进行时一直保温，过了上一轮结束后的时长也不停，按钮按最后一次请求倒数；这一轮结束后从结束起倒计时`() {
        val span = Duration.ofMinutes(30)
        val on = ready.turnEnd(at(0), autoEnv, at(0))
        assertEquals(at(0).plus(span), on.until)
        // 新的一轮开始，中途主对话请求不断（每 4 分钟一次），一直跑过了 30 分钟
        var tab = on
        for (minute in 4L..36L step 4) tab = tab.step(at(minute * 60), autoEnv, at(minute * 60 + 5))
        val past = at(31 * 60)
        assertTrue("一轮进行中", tab.inTurn)
        val running = keepaliveSettle(tab, autoEnv, at(37 * 60))
        assertTrue("过了上一轮结束后的 30 分钟仍在保温", keepaliveOn(running, autoEnv, at(37 * 60)))
        assertTrue("上一轮的截止早已过去", at(0).plus(span).isBefore(past))
        assertEquals("按钮按最后一次请求（第 36 分钟）倒数", at(36 * 60).plus(span), running.until)
        assertEquals("到点时还能续", KeepaliveReply(null, warm = true), keepaliveReply(running, autoEnv, at(36 * 60).plus(five.warmDelay()), asking = true))
        // 这一轮结束：从结束时起再保温 30 分钟，之后没人用就停
        val ended = running.turnEnd(at(36 * 60), autoEnv, at(40 * 60))
        assertFalse(ended.inTurn)
        assertEquals(at(40 * 60).plus(span), ended.until)
        assertFalse("结束后闲置到点照常停", keepaliveOn(keepaliveSettle(ended, autoEnv, at(71 * 60)), autoEnv, at(71 * 60)))
    }

    @Test
    fun `一轮里一步等了很久（长编译）：过了上一轮结束后的时长，等待期间也照常续`() {
        val on = ready.turnEnd(at(0), autoEnv, at(0))
        // 上一轮结束后 25 分钟，新一轮的一次请求做完，之后工具跑了 25 分钟；期间只有续的结果把缓存往后挪
        var tab = on.step(at(25 * 60), autoEnv, at(25 * 60 + 1))
        var warmAt = at(25 * 60).plus(five.warmDelay())
        while (warmAt.isBefore(at(50 * 60))) {
            assertTrue("$warmAt 时还在保温（过了上一轮结束后的 30 分钟也一样）", keepaliveReply(keepaliveSettle(tab, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
            tab = keepaliveSettle(tab, autoEnv, warmAt).result("warmed", warmAt, autoEnv, warmAt)
            warmAt = warmAt.plus(five.warmDelay())
        }
        assertTrue(tab.until != null)
    }

    @Test
    fun `一轮卡在确认或提问上等人：人还在楼里，过了保温时长也照常续；这一轮结束后才开始倒计时，到点停`() {
        var waiting = ready.step(at(60), autoEnv, at(61))
        assertTrue(waiting.inTurn)
        // 等人等了 2 小时（保温时长 30 分钟），期间每到点都续
        var warmAt = at(60).plus(five.warmDelay())
        val end = at(60).plus(Duration.ofHours(2))
        var warms = 0
        while (warmAt.isBefore(end)) {
            assertTrue("$warmAt 时照常续", keepaliveReply(keepaliveSettle(waiting, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
            waiting = keepaliveSettle(waiting, autoEnv, warmAt).result("warmed", warmAt, autoEnv, warmAt)
            warmAt = warmAt.plus(five.warmDelay())
            warms++
        }
        assertTrue("2 小时里续了二十多次", warms > 20)
        // 人回来作答，这一轮结束：从结束起再保温 30 分钟，之后没人用就停
        val ended = waiting.turnEnd(at(60), autoEnv, end)
        assertTrue("结束后 29 分钟仍在保温", keepaliveOn(keepaliveSettle(ended, autoEnv, end.plus(Duration.ofMinutes(29))).let {
            it.result("warmed", end.plus(Duration.ofMinutes(25)), autoEnv, end.plus(Duration.ofMinutes(25)))
        }, autoEnv, end.plus(Duration.ofMinutes(29))))
        assertFalse("结束后超过 30 分钟就停", keepaliveOn(keepaliveSettle(ended, autoEnv, end.plus(Duration.ofMinutes(31))), autoEnv, end.plus(Duration.ofMinutes(31))))
    }

    /** 停在确认、提问上等人（[at] 起），或作答了（[at] 为 null）。 */
    private fun KeepaliveTab.asking(at: Instant?, env: KeepaliveEnv, now: Instant) = next(env, now) { copy(askingAt = at) }

    @Test
    fun `停在确认上等人：算人离开，从开始等的那一刻倒计时，超过保温时长就停；作答后回到楼里照常续`() {
        var waiting = ready.step(at(60), autoEnv, at(61)).asking(at(100), autoEnv, at(101))
        assertEquals("截止从开始等的那一刻起算", at(100).plus(Duration.ofMinutes(30)), waiting.until)
        // 等人期间倒计时内到点照常续，缓存一直活着
        val deadline = at(100).plus(Duration.ofMinutes(30))
        var warmAt = at(60).plus(five.warmDelay())
        while (warmAt.isBefore(deadline)) {
            assertTrue("$warmAt 时照常续", keepaliveReply(keepaliveSettle(waiting, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
            waiting = keepaliveSettle(waiting, autoEnv, warmAt).result("warmed", warmAt, autoEnv, warmAt)
            warmAt = warmAt.plus(five.warmDelay())
        }
        // 过了截止：缓存还活着，但人算离开了，不再续
        assertTrue("缓存还活着", keepaliveBlock(waiting, autoEnv, warmAt) == null)
        assertFalse("等了超过 30 分钟就停", keepaliveOn(keepaliveSettle(waiting, autoEnv, warmAt), autoEnv, warmAt))
        assertFalse("不再续", keepaliveReply(keepaliveSettle(waiting, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
        // 人回来作答：回到楼里，过了截止也照常续
        val back = keepaliveSettle(waiting, autoEnv, warmAt).asking(null, autoEnv, warmAt)
        assertTrue("作答后照常续", keepaliveOn(back, autoEnv, warmAt))
    }

    @Test
    fun `停在确认上等人：从弹出起倒计时；没在等时按最后一次请求倒数`() {
        val working = ready.step(at(60), autoEnv, at(61))
        assertEquals(KeepaliveView.On(at(60).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(working, autoEnv, at(90)))
        val waiting = working.asking(at(100), autoEnv, at(101))
        assertEquals(KeepaliveView.On(at(100).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(waiting, autoEnv, at(200)))
    }

    @Test
    fun `新会话第一轮还没结束：中途请求做完就开始保温，不用等这一轮结束`() {
        val fresh = KeepaliveTab(modLoaded = true, sessionId = "s")
        val tab = fresh.step(at(10), autoEnv, at(11))
        assertEquals("一轮进行中从这次请求起倒数", at(10).plus(Duration.ofMinutes(30)), tab.until)
        assertTrue(keepaliveOn(tab, autoEnv, at(11)))
        assertEquals(KeepaliveReply(at(10).plus(five.warmDelay()), false), keepaliveReply(tab, autoEnv, at(11), asking = false))
    }

    @Test
    fun `切回以前结束过的会话、当前会话的结束报告没送到：按新请求的时间认出是换回去了，用它自己的条件判断`() {
        // A（s）→ B（n）→ 切回 A，B 的结束报告丢了；A 只有 1000 Token，不到 10 万的起步值
        val onB = ready.ended("resume", minEnv, at(10))
            .step(at(20), minEnv, at(21), session = "n", prompt = 150_000)
        assertTrue("B 在保温", keepaliveOn(onB, minEnv, at(21)))
        val backToA = onB.step(at(100), minEnv, at(101), prompt = 1_000, session = "s")
        assertEquals("换回了 A", "s", backToA.sessionId)
        assertFalse("A 的上下文不到起步值，不保温", keepaliveOn(backToA, minEnv, at(101)))
        assertFalse("A 来问不续", keepaliveReply(backToA, minEnv, at(100).plus(five.warmDelay()), asking = true).warm)
    }

    @Test
    fun `切回以前结束过的会话、当前会话的结束报告没送到，还没发消息就手动关掉保温：发了消息也不重新打开`() {
        // A（s）→ B（n）→ Freehand 打开 A（报到带打开的时刻），B 的结束报告丢了
        val onB = ready.ended("resume", autoEnv, at(10))
            .step(at(20), autoEnv, at(21), session = "n")
        val reopened = onB.opened(autoEnv, at(91))
        assertEquals("打开时就换回了 A", "s", reopened.sessionId)
        val closed = reopened.disabled()
        val sent = closed.step(at(100), autoEnv, at(101), prompt = 120_000)
        assertTrue("关闭记在 A 身上", sent.closedByUser)
        assertNull("发了消息也不重新打开", sent.until)
        val warmAt = at(100).plus(five.warmDelay())
        assertFalse("到第 4 分 30 秒来问也不续", keepaliveReply(keepaliveSettle(sent, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
    }

    @Test
    fun `当前会话结束后再出现以前的会话：是真的换回去了，照常保温`() {
        val back = ready.ended("resume", autoEnv, at(10))
            .step(at(20), autoEnv, at(21), session = "n")
            .ended("resume", autoEnv, at(30))
            .step(at(40), autoEnv, at(41), session = "s")
        assertEquals("s", back.sessionId)
        assertTrue(keepaliveOn(back, autoEnv, at(41)))
    }

    @Test
    fun `新会话第一次请求做完时还读不到档位：之后读到档位就开始保温，不用等下一份报告`() {
        val fresh = KeepaliveTab(modLoaded = true, sessionId = "s")
        val noTier = fresh.step(at(10), autoEnv, at(11), tier = null)
        assertFalse("还不知道档位，先不开始", keepaliveOn(noTier, autoEnv, at(11)))
        val known = keepaliveSettle(noTier.withTier(five, at(10), transcriptSession = "s"), autoEnv, at(40))
        assertTrue("每秒刷新读到档位后开始", keepaliveOn(known, autoEnv, at(40)))
        val warmAt = at(10).plus(five.warmDelay())
        assertTrue("到第 4 分 30 秒来问就续", keepaliveReply(keepaliveSettle(known, autoEnv, warmAt), autoEnv, warmAt, asking = true).warm)
    }

    @Test
    fun `新会话第一次请求做完时还读不到档位：来问时带上档位也能开始`() {
        val noTier = KeepaliveTab(modLoaded = true, sessionId = "s").step(at(10), autoEnv, at(11), tier = null)
        val asked = noTier.ask(autoEnv, at(41))
        assertTrue("来问时带上档位就开始", keepaliveOn(asked, autoEnv, at(41)))
    }

    @Test
    fun `一轮中途续失败而停：下一次请求做完就接着续；中转站不留缓存而停：这一轮里不重开，这一轮结束再开始`() {
        val failed = ready.step(at(10), autoEnv, at(11)).copy(stopReason = "failed", stoppedAt = at(20))
        assertTrue("续失败：中途的新请求把缓存写好了，接着续", keepaliveOn(failed.step(at(60), autoEnv, at(61)), autoEnv, at(61)))
        val relay = ready.step(at(10), autoEnv, at(11)).copy(stopReason = "relay", stoppedAt = at(20))
        assertFalse("中转站不留缓存：中途的新请求不重开", keepaliveOn(relay.step(at(60), autoEnv, at(61)), autoEnv, at(61)))
        assertTrue("中转站不留缓存：一轮结束照常开始", keepaliveOn(relay.turnEnd(at(60), autoEnv, at(61)), autoEnv, at(61)))
    }

    @Test
    fun `模型生成时到点来问、随后被打断：这一轮的结束报告照常结束这一轮，闲置到点停，不一直续`() {
        val span = Duration.ofMinutes(15)
        val env15 = env.copy(auto = span)
        val running = ready.step(at(60), env15, at(61))
            // 第二次请求发出后模型在生成，到点来问只报进行中请求的发出时刻
            .ask(env15, at(330), busyAt = at(300))
        // 被打断：第二次请求没做完，结束报告带的是第一次请求的时刻
        val ended = running.turnEnd(at(60), env15, at(340))
        assertFalse("这一轮结束了", ended.inTurn)
        val later = at(340).plus(span).plusSeconds(1)
        assertFalse("闲置 15 分钟后停", keepaliveOn(keepaliveSettle(ended, env15, later), env15, later))
        assertFalse("停了就不续", keepaliveReply(keepaliveSettle(ended, env15, later), env15, later, asking = true).warm)
    }

    @Test
    fun `上一轮的结束报告没送到，下一轮还没做完一次请求就被打断：下一轮的结束报告把这一轮也结束掉，闲置到点照常停`() {
        val env15 = env.copy(auto = Duration.ofMinutes(15))
        // 第一轮 t1 的请求到过，它的结束报告没送到；第二轮 t2 没做完一次请求就被打断，结束报告带的仍是 t1 最后那次请求
        val t1 = ready.step(at(60), env15, at(61))
        val ended = t1.turnEnd(at(60), env15, at(80))
        assertFalse("不再算一轮进行中", ended.inTurn)
        val later = at(80).plus(Duration.ofMinutes(15)).plusSeconds(1)
        assertFalse("闲置 15 分钟后停", keepaliveOn(keepaliveSettle(ended, env15, later), env15, later))
        assertFalse(keepaliveReply(keepaliveSettle(ended, env15, later), env15, later, asking = true).warm)
    }

    @Test
    fun `一轮中途的请求：没有保温时长、手动关了、上下文不够时都不开始`() {
        val fresh = KeepaliveTab(modLoaded = true, sessionId = "s")
        assertFalse("没有时长", keepaliveOn(fresh.step(at(10), env, at(11)), env, at(11)))
        assertFalse("手动关了", keepaliveOn(fresh.disabled().step(at(10), autoEnv, at(11)), autoEnv, at(11)))
        assertFalse("上下文不够", keepaliveOn(fresh.step(at(10), minEnv, at(11), prompt = 1_000), minEnv, at(11)))
    }

    @Test
    fun `一轮进行中手动关掉：立即停，到点也不再顺延`() {
        val tab = ready.step(at(10), autoEnv, at(11)).disabled()
        assertNull(keepaliveSettle(tab, autoEnv, at(40 * 60)).until)
    }

    @Test
    fun `一轮进行中跟着续问器报的走：清空、退出、换会话后不算，压缩时这一轮还在就仍算，重新启动从头来`() {
        val busy = ready.step(at(10), autoEnv, at(11))
        assertFalse("清空", busy.ended("clear", autoEnv, at(12)).inTurn)
        assertFalse("退出", busy.ended("exit", autoEnv, at(12)).inTurn)
        assertFalse("切到别的会话", busy.opened(autoEnv, at(12), session = "t").inTurn)
        assertTrue("压缩发生在这一轮中间，这一轮还在", busy.ended("compact", autoEnv, at(12)).inTurn)
        assertFalse("重新启动", keepaliveLaunched(null, at(30)).inTurn)
    }

    // ---- 报告带编号：乱序、丢失都不影响

    @Test
    fun `编号不比已收到的新的报告整份不理：会话、一轮进行中、上下文大小、缓存时刻、作废、续的结果都不改`() {
        // 已收到 3 号：会话 s、一轮进行中、最后一次请求在 120 秒、12 万上下文
        val current = ready.copy(seq = 3, inTurn = true, requestAt = at(120), last = at(120), prompt = 120_000, until = at(1000))
        val stale = KeepaliveReport(
            instance = "i", seq = 2, kind = KeepaliveReport.Kind.STATE, sessionId = "old", inTurn = false, turnEndAt = at(125),
            epoch = 4, epochReason = "compact", lastAt = at(60), prompt = 90_000, tier = five, warm = KeepaliveWarm(at(126), "failed", 0),
        )
        val tab = current.onReport(stale, minEnv, at(130))
        assertEquals("整份不理", current, tab)
        assertEquals("s", tab.sessionId)
        assertTrue(tab.inTurn)
        assertEquals(120_000L, tab.prompt)
        assertEquals(at(120), tab.last)
        assertEquals(0, tab.epoch)
        assertEquals("同号的也不理", current, current.onReport(stale.copy(seq = 3), minEnv, at(130)))
    }

    @Test
    fun `回复只给编号对得上的那份：过时的报告回不续、不用再问`() {
        val warm = ready.enabled(Duration.ofMinutes(30), env, at(10)).copy(seq = 5)
        val warmAt = t0.plus(five.warmDelay())
        val staleAsk = warm.state(KeepaliveReport.Kind.ASK).copy(seq = 4)
        assertEquals(KeepaliveReply(null, false), keepaliveReply(warm.onReport(staleAsk, env, warmAt), staleAsk, env, warmAt))
        val freshAsk = warm.state(KeepaliveReport.Kind.ASK)
        assertEquals(KeepaliveReply(null, true), keepaliveReply(warm.onReport(freshAsk, env, warmAt), freshAsk, env, warmAt))
    }

    @Test
    fun `一轮结束的报告丢了：下一份报告里带着这一轮结束的时刻，照样从它起算、闲置到点停`() {
        val busy = ready.step(at(60), autoEnv, at(61))
        // 一轮结束（2 号，90 秒）丢了，下一轮还没做完一次请求就被打断（3 号）：3 号带着最近一轮结束的时刻
        val report = busy.state().copy(seq = busy.seq + 2, inTurn = false, turnEndAt = at(95))
        val tab = busy.onReport(report, autoEnv, at(100))
        assertFalse(tab.inTurn)
        assertEquals("从最近一轮结束起保温 30 分钟", at(95).plus(Duration.ofMinutes(30)), tab.until)
        assertFalse("闲置 30 分钟后停", keepaliveOn(keepaliveSettle(tab, autoEnv, at(95).plus(Duration.ofMinutes(30))), autoEnv, at(95).plus(Duration.ofMinutes(30))))
    }

    @Test
    fun `压缩的报告丢了：下一份报告里作废次数变大，照样停下、旧缓存时刻不留`() {
        val on = ready.turnEnd(at(60), autoEnv, at(61))
        val report = on.state().copy(seq = on.seq + 2, epoch = 1, epochReason = "compact", lastAt = null, prompt = null)
        val tab = on.onReport(report, autoEnv, at(70))
        assertFalse(keepaliveOn(tab, autoEnv, at(70)))
        assertNull(tab.last)
        assertEquals("compact", tab.stopReason)
    }

    @Test
    fun `会话空着时在按钮上做的选择，新会话出现后接着用：清空后还没发消息就点了关，发了消息也仍关着`() {
        val cleared = ready.turnEnd(at(60), autoEnv, at(61)).ended("clear", autoEnv, at(70))
        assertNull(cleared.sessionId)
        val closed = cleared.disabled()
        val sent = closed.step(at(100), autoEnv, at(101), prompt = 120_000, session = "n")
        assertEquals("n", sent.sessionId)
        assertTrue(sent.closedByUser)
        assertNull(sent.until)
    }

    @Test
    fun `从一个会话直接换到另一个（中间那份会话结束的报告丢了）：状态清掉重来`() {
        val closed = ready.turnEnd(at(60), autoEnv, at(61)).disabled()
        val switched = closed.step(at(100), autoEnv, at(101), session = "n")
        assertEquals("n", switched.sessionId)
        assertFalse("换了会话，关闭不带过去", switched.closedByUser)
        assertTrue("新会话一轮进行中，照常保温", keepaliveOn(switched, autoEnv, at(101)))
    }

    @Test
    fun `续问器重新启动（实例变了）：状态清掉，从新实例的报告起算，不拿旧计数比`() {
        val old = ready.turnEnd(at(60), autoEnv, at(61)).copy(epoch = 3, closedByUser = true)
        val fresh = KeepaliveReport(instance = "j", seq = 1, kind = KeepaliveReport.Kind.STATE, sessionId = "s", tier = five)
        val tab = old.onReport(fresh, autoEnv, at(100))
        assertEquals("j", tab.instance)
        assertEquals(0, tab.epoch)
        assertFalse("状态清掉", tab.closedByUser)
        assertFalse("新实例还没有请求", keepaliveOn(tab, autoEnv, at(100)))
    }

    // ---- 第三版：续的结果是状态；截止按最后一次活动算出来

    @Test
    fun `续上了但那份报告丢了：下一份报告里带着续的结果，缓存时刻照样往后挪，不会把续上的缓存当成过期`() {
        val on = ready.turnEnd(at(60), autoEnv, at(61))
        val warmAt = at(60).plus(five.warmDelay())
        // 续上（330 秒）那份报告丢了，之后一份来问的报告带着它
        val ask = on.state(KeepaliveReport.Kind.ASK).copy(seq = on.seq + 2, warm = KeepaliveWarm(warmAt, "warmed", 0))
        val tab = on.onReport(ask, autoEnv, at(400))
        assertEquals(warmAt, tab.last)
        assertTrue("缓存还活着，照常保温", keepaliveOn(tab, autoEnv, at(400)))
    }

    @Test
    fun `续的结果每份报告都带：同一次续只记一次，连续丢失次数按续问器报的算`() {
        val on = ready.turnEnd(at(60), autoEnv, at(61))
        val once = on.result("lost", at(300), autoEnv, at(301), lostStreak = 1)
        val again = once.ask(autoEnv, at(302)).let { it.next(autoEnv, at(303)) { copy(warm = KeepaliveWarm(at(300), "lost", 1)) } }
        assertNull("同一次丢失记两遍也不停", again.stopReason)
        assertEquals("连续第二次丢失：中转站不留缓存，停下", "relay", once.result("lost", at(560), autoEnv, at(561), lostStreak = 2).stopReason)
    }

    @Test
    fun `第一轮结束时还读不到档位：之后读到档位，在截止之前就开始保温`() {
        val fresh = KeepaliveTab(modLoaded = true, sessionId = "s")
        val ended = fresh.turnEnd(at(10), autoEnv, at(12), tier = null)
        assertFalse("还不知道档位", keepaliveOn(ended, autoEnv, at(12)))
        val known = keepaliveSettle(ended.withTier(five, at(10), transcriptSession = "s"), autoEnv, at(40))
        assertTrue("读到档位就开始", keepaliveOn(known, autoEnv, at(40)))
        assertEquals(KeepaliveView.On(at(12).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(known, autoEnv, at(40)))
    }

    @Test
    fun `一轮进行中按钮按缓存最后被用到的时刻倒数，续一次就往后挪；一轮结束后从结束起倒计时`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(0))
        assertEquals(at(0).plus(Duration.ofMinutes(30)), on.until)
        val running = on.step(at(1200), env, at(1210))
        assertEquals("按这次请求倒数", KeepaliveView.On(at(1200).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(running, env, at(1300)))
        val warmed = keepaliveSettle(running.copy(last = at(1470)), env, at(1471))
        assertEquals("续了一次，回到满格", KeepaliveView.On(at(1470).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(warmed, env, at(1471)))
        val ended = running.turnEnd(at(1200), env, at(1400))
        assertEquals(KeepaliveView.On(at(1400).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), keepaliveView(ended, env, at(1410)))
    }

    @Test
    fun `一轮进行中旧的请求晚报不会把截止往回拨：截止只随更晚的活动重算`() {
        val on = ready.step(at(600), autoEnv, at(601))
        val until = on.until
        val older = on.next(autoEnv, at(602)) { copy(lastAt = at(300)) }
        assertEquals(until, older.until)
    }

    @Test
    fun `闲置到点暂停后下一轮结束按原时长恢复，悬停可知会恢复`() {
        val chosen = ready.enabled(Duration.ofMinutes(15), env, at(10))
        val paused = keepaliveSettle(chosen.copy(last = at(890)), env, at(910))
        assertFalse(keepaliveOn(paused, env, at(910)))
        assertEquals(KeepaliveView.Off(null, false, resumeSpan = Duration.ofMinutes(15)), keepaliveView(paused, env, at(911)))
        val back = paused.turnEnd(at(2000), env, at(2001))
        assertEquals(at(2001).plus(Duration.ofMinutes(15)), back.until)
    }

    @Test
    fun `还没开始或暂停着时点关：下一轮结束不再开，按钮显示手动关过`() {
        val waiting = ready.copy(last = null, tier = null).enabled(Duration.ofHours(1), env, at(10)).disabled()
        assertEquals(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null, noCache = true), keepaliveView(waiting, autoEnv, at(11)))
        assertNull("第一轮结束也不开", waiting.turnEnd(at(600), autoEnv, at(601)).until)
        val paused = keepaliveSettle(ready.enabled(Duration.ofMinutes(15), env, at(10)).copy(last = at(890)), env, at(910)).disabled()
        assertEquals(KeepaliveView.Off(null, closedByUser = true, resumeSpan = null), keepaliveView(paused, autoEnv, at(911)))
        assertNull("闲置暂停后也不再恢复", paused.turnEnd(at(2000), autoEnv, at(2001)).until)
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
        val on = ready.copy(tier = hour).enabled(Duration.ofHours(2), env, at(10))
        assertEquals(at(3240), keepaliveReply(on, env, at(100), asking = true).wakeAt)
    }

    @Test
    fun `1 小时档上选的时长不比档位长（5 分钟档上选了 30 分钟后换了档）：一轮进行中、后台任务在跑时都在第 54 分钟续，人走后不续`() {
        val hourAuto = autoEnv
        val base = ready.copy(tier = hour, last = at(0), chosen = Duration.ofMinutes(30))
        val inTurn = base.copy(inTurn = true)
        assertEquals("一轮进行中：第 54 分钟来问时续", KeepaliveReply(null, warm = true), keepaliveReply(inTurn, hourAuto, at(3240), asking = true))
        val bg = hourAuto.copy(background = { it == "s" })
        val ended = base.copy(turnEndAt = at(0))
        assertEquals("后台任务在跑：第 54 分钟来问时续", KeepaliveReply(null, warm = true), keepaliveReply(ended, bg, at(3240), asking = true))
        assertFalse("一轮结束、没有后台任务：不续", keepaliveReply(ended, hourAuto, at(3240), asking = true).warm)
        assertFalse("手动关过：任务在跑也不续", keepaliveReply(inTurn.copy(closedByUser = true), hourAuto, at(3240), asking = true).warm)
        assertFalse("设置里关着、也没选过：任务在跑也不续", keepaliveReply(inTurn.copy(chosen = null), hourAuto, at(3240), asking = true).warm)
        assertTrue(
            "设置里有 1 小时档的默认时长、没选过：任务在跑照常续",
            keepaliveReply(inTurn.copy(chosen = null), hourAuto.copy(autoHour = Duration.ofHours(3)), at(3240), asking = true).warm,
        )
    }

    @Test
    fun `1 小时档只在任务中续时按钮显示保温中、倒数到缓存过期，一轮结束后回到关着`() {
        val hourAuto = autoEnv
        val inTurn = ready.copy(tier = hour, last = at(0), inTurn = true, chosen = Duration.ofMinutes(30))
        assertEquals(KeepaliveView.On(at(3595), null), keepaliveView(inTurn, hourAuto, at(100)))
        assertEquals(KeepaliveView.Off(null, false), keepaliveView(inTurn.copy(inTurn = false, turnEndAt = at(50)), hourAuto, at(100)))
    }

    @Test
    fun `mod 来问、关着、能开：隔一个询问间隔再来问；下一次赶不上就最后在过期前一刻来问，过了那一刻不再问`() {
        assertEquals("5 分钟档 30 秒", KeepaliveReply(at(130), false), keepaliveReply(ready, env, at(100), asking = true))
        assertEquals("快过期时最后在过期前一刻来问", KeepaliveReply(at(290), false), keepaliveReply(ready, env, at(270), asking = true))
        assertEquals("过了那一刻不再问", KeepaliveReply(null, false), keepaliveReply(ready, env, at(290), asking = true))
        val hourTab = ready.copy(tier = hour)
        assertEquals("1 小时档 5 分钟", KeepaliveReply(at(400), false), keepaliveReply(hourTab, env, at(100), asking = true))
    }

    @Test
    fun `mod 来问、关着、只是暂时读不到档位：照常隔 30 秒再问`() {
        assertEquals(KeepaliveReply(at(130), false), keepaliveReply(ready.copy(tier = null), env, at(100), asking = true))
    }

    @Test
    fun `mod 来问、持久不能开：不再问`() {
        assertEquals("别的保温插件", KeepaliveReply(null, false), keepaliveReply(ready.copy(warmer = "cache-warmer"), env, at(100), asking = true))
        assertEquals("mod 没加载", KeepaliveReply(null, false), keepaliveReply(ready.copy(modLoaded = false, sawRequest = true), env, at(100), asking = true))
    }

    @Test
    fun `mod 来问说模型正在生成：按进行中请求的发出时刻重新计时，不续，回新的该续时刻`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.ask(env, at(270), busyAt = at(240))
        assertEquals(at(240), tab.last)
        assertEquals(KeepaliveReply(at(510), warm = false), keepaliveReply(tab, env, at(270), asking = false))
        assertNull("到 4 分 55 秒也不会误判过期", keepaliveSettle(tab, env, at(295)).stopReason)
    }

    @Test
    fun `缓存快过期时才选时长：续问器最后那次来问还赶得上，照样续上`() {
        // 关着到第 270 秒来问：回第 290 秒再来
        val reply = keepaliveReply(ready, env, at(270), asking = true)
        assertEquals(at(290), reply.wakeAt)
        // 第 271 秒选了 30 分钟，第 290 秒来问：续
        val on = ready.enabled(Duration.ofMinutes(30), env, at(271))
        assertTrue(keepaliveReply(keepaliveSettle(on, env, at(290)), env, at(290), asking = true).warm)
    }

    @Test
    fun `档位暂时读不到时按 1 小时为限接着问`() {
        assertEquals(KeepaliveReply(at(430), false), keepaliveReply(ready.copy(tier = null), env, at(400), asking = true))
        assertEquals("快过期时最后在过期前一刻来问", KeepaliveReply(at(3590), false), keepaliveReply(ready.copy(tier = null), env, at(3580), asking = true))
        assertEquals("过了那一刻不再问", KeepaliveReply(null, false), keepaliveReply(ready.copy(tier = null), env, at(3590), asking = true))
    }

    @Test
    fun `续问器报来的最后一次请求比记着的新：缓存最后被用到的时刻往后挪`() {
        val tab = ready.next(env, at(201), KeepaliveReport.Kind.ASK) { copy(lastAt = at(200)) }
        assertEquals(at(200), tab.last)
        assertEquals(at(200), tab.requestAt)
    }

    @Test
    fun `续成功：按续的请求发出时刻重新计时`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.result("warmed", at(270), env, at(271))
        assertEquals(at(270), tab.last)
        assertEquals(KeepaliveReply(at(540), false), keepaliveReply(tab, env, at(271), asking = false))
    }

    @Test
    fun `续时缓存已丢失：按续的请求发出时刻重新计时，接着续`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.result("lost", at(270), env, at(271))
        assertEquals(at(270), tab.last)
        assertEquals(on.until, tab.until)
        assertTrue("第一次丢失接着续", keepaliveOn(tab, env, at(271)))
    }

    @Test
    fun `连续两次续时缓存都已丢失：关着，写中转站没有保留缓存`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.result("lost", at(270), env, at(271), lostStreak = 1)
            .result("lost", at(540), env, at(541), lostStreak = 2)
        assertFalse(keepaliveOn(tab, env, at(541)))
        assertEquals("relay", tab.stopReason)
    }

    @Test
    fun `续的过程中清空或切换了会话：续的结果不算`() {
        val tab = ready.ended("clear", env, at(20))
        val after = tab.result("warmed", at(270), env, at(271))
        assertNull("没有当前缓存，续上了也不记", after.last)
        assertNull(after.until)
    }

    @Test
    fun `压缩或换模型之后，之前那次续的结果不算`() {
        for (reason in listOf("compact", "model")) {
            val tab = ready.enabled(Duration.ofMinutes(30), env, at(10)).ended(reason, env, at(20))
            assertNull("$reason 后旧前缀的续上不算", tab.result("warmed", at(15), env, at(21)).last)
        }
    }

    @Test
    fun `续的结果早于缓存最后被用到的时刻（之后有更新的请求，如压缩后又过了一轮）：不算`() {
        val compacted = ready.enabled(Duration.ofMinutes(30), env, at(10)).ended("compact", env, at(20))
        val next = compacted.turnEnd(at(30), autoEnv, at(31))
        // 续的结果报告本身也是一份新报告（编号加一），除编号外什么都不改
        assertEquals("压缩后这一轮照常自动开", next, next.result("failed", at(15), autoEnv, at(32)).copy(seq = next.seq))
        assertEquals(next, next.result("lost", at(15), autoEnv, at(32)).copy(seq = next.seq))
    }

    @Test
    fun `续的过程中用户点关：迟到的失败结果不改成停止原因，仍显示手动关过`() {
        val closed = ready.enabled(Duration.ofMinutes(30), env, at(10)).disabled()
        val tab = closed.result("failed", at(270), env, at(271))
        assertEquals(KeepaliveView.Off(stopReason = null, closedByUser = true, lastWarm = at(270)), keepaliveView(tab, env, at(272)))
        val twice = closed.result("lost", at(270), env, at(271), lostStreak = 2)
        assertEquals("第二次缓存已丢失也一样", KeepaliveView.Off(stopReason = null, closedByUser = true, lastWarm = at(270)), keepaliveView(twice, env, at(272)))
    }

    @Test
    fun `续失败：关着，写保温请求失败`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.result("failed", at(270), env, at(271))
        assertFalse(keepaliveOn(tab, env, at(271)))
        assertEquals("failed", tab.stopReason)
    }

    @Test
    fun `发现缓存已过期：关着，手动和自动都一样，写缓存已过期`() {
        val manual = ready.enabled(Duration.ofHours(2), env, at(10))
        assertFalse(keepaliveOn(keepaliveSettle(manual, env, at(295)), env, at(295)))
        assertEquals("手动", "expired", (keepaliveView(keepaliveSettle(manual, env, at(295)), env, at(295)) as KeepaliveView.Off).stopReason)
        val auto = ready.turnEnd(t0, autoEnv, at(1))
        assertFalse(keepaliveOn(keepaliveSettle(auto, autoEnv, at(295)), autoEnv, at(295)))
        assertEquals("自动", "expired", (keepaliveView(keepaliveSettle(auto, autoEnv, at(295)), autoEnv, at(295)) as KeepaliveView.Off).stopReason)
    }

    @Test
    fun `缓存已过期由状态算出：晚到的报告说明缓存其实又被用过，就不再写过期，照常保温；正常保温到截止不写过期`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val expired = keepaliveSettle(on, env, at(300))
        assertEquals("expired", (keepaliveView(expired, env, at(300)) as KeepaliveView.Off).stopReason)
        // 发出得早、报得晚的请求：缓存在 200 秒时又被用过，其实没过期
        val late = expired.copy(last = at(200))
        assertTrue("其实没过期，照常保温", keepaliveOn(keepaliveSettle(late, env, at(300)), env, at(300)))
        // 截止在缓存过期之前：保温到截止就停，缓存比截止活得久，不算过期
        val ended = on.copy(until = at(100))
        assertEquals(KeepaliveView.Off(null, false, resumeSpan = Duration.ofMinutes(30), noCache = true), keepaliveView(ended, env, at(300)))
    }

    @Test
    fun `到截止时刻：关着，不写原因`() {
        val on = ready.copy(last = at(1700)).enabled(Duration.ofMinutes(30), env, at(1700)).copy(until = at(1800))
        val tab = keepaliveSettle(on, env, at(1800))
        assertFalse(keepaliveOn(tab, env, at(1800)))
        assertNull(tab.stopReason)
    }

    @Test
    fun `压缩：关着，写对话已压缩，旧前缀不再有用`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.ended("compact", env, at(20))
        assertFalse(keepaliveOn(tab, env, at(20)))
        assertEquals("compact", tab.stopReason)
        assertNull(tab.last)
    }

    @Test
    fun `换模型：关着，写已切换模型，旧前缀不再有用`() {
        val on = ready.enabled(Duration.ofMinutes(30), env, at(10))
        val tab = on.ended("model", env, at(20))
        assertNull(tab.until)
        assertEquals("model", tab.stopReason)
        assertNull(tab.last)
    }

    @Test
    fun `清空或切换会话：关着，会话 id、档位、最后请求、手动关过、停止原因全部清掉`() {
        for (reason in listOf("clear", "resume")) {
            val on = ready.copy(until = at(1800), closedByUser = true, stopReason = "failed")
            val tab = on.ended(reason, env, at(20))
            assertEquals("$reason 后只留这次启动的信息和续问器的报告进度", KeepaliveTab(modLoaded = true, instance = "i", seq = 2), tab)
        }
    }

    @Test
    fun `一轮结束换成了新会话：先清掉旧会话的状态`() {
        val old = ready.copy(closedByUser = true)
        val tab = old.turnEnd(at(60), autoEnv, at(61), session = "new")
        assertEquals("new", tab.sessionId)
        assertTrue("旧会话的手动关过不带到新会话", tab.until != null)
    }

    @Test
    fun `退出 Claude Code：关着，只留这次启动的信息`() {
        val on = ready.copy(warmer = null).enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(KeepaliveTab(modLoaded = true, instance = "i", seq = 2), on.ended("exit", env, at(20)))
    }

    @Test
    fun `设置里关掉默认保温：没选过的立即关掉，选过的不受影响`() {
        val byDefault = ready.turnEnd(at(60), autoEnv, at(61))
        assertFalse(keepaliveOn(keepaliveSettle(byDefault, env, at(62)), env, at(62)))
        val chosen = ready.enabled(Duration.ofMinutes(30), env, at(10))
        assertEquals(chosen.until, keepaliveSettle(chosen, env, at(62)).until)
    }

    @Test
    fun `清空或切换会话后选过的时长不带过去`() {
        val chosen = ready.enabled(Duration.ofHours(2), env, at(10))
        assertNull("清空", chosen.ended("clear", env, at(20)).chosen)
        assertNull("切换到别的会话", chosen.ended("resume", env, at(20)).chosen)
        assertNull("一轮结束报来新会话", chosen.turnEnd(at(60), env, at(61), session = "new").chosen)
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
        val auto = ready.turnEnd(at(60), autoEnv, at(61))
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
        assertEquals(KeepaliveView.Off("expired", false, resumeSpan = Duration.ofMinutes(30), noCache = true), keepaliveView(keepaliveSettle(on, env, at(300)), env, at(300)))
    }

    /**
     * 按回复走一遍续问器：先报一份状态，每到回复说的时刻来问，说续就报续上的结果；说压缩就记下后停下；不续、不用再问时停下。
     * 返回 (离 t0 的秒数, 续/压缩)。
     */
    private fun KeepaliveTab.mod(env: KeepaliveEnv, from: Instant): List<Pair<Long, String>> {
        var tab = this
        val events = mutableListOf<Pair<Long, String>>()
        var wake = keepaliveReply(keepaliveSettle(tab, env, from), env, from, asking = false).wakeAt
        while (wake != null && wake.isBefore(at(7200))) {
            val now = wake
            tab = keepaliveSettle(tab, env, now)
            val reply = keepaliveReply(tab, env, now, asking = true)
            if (!reply.warm) break
            if (reply.compact) {
                events += Duration.between(t0, now).seconds to "compact"
                break
            }
            events += Duration.between(t0, now).seconds to "warm"
            tab = keepaliveSettle(tab, env, now).result("warmed", now, env, now)
            wake = keepaliveReply(tab, env, now, asking = false).wakeAt
        }
        return events
    }

    @Test
    fun `开了到期时压缩：到期之前照常续，到期那一刻压缩；没开时到期只停止续`() {
        val compactEnv = autoEnv.copy(compactAtEnd = true)
        // 一轮在第 1 秒结束、最后一次请求在 t0，保温 30 分钟：截止第 1801 秒。
        val warms = listOf(270L, 540L, 810L, 1080L, 1350L, 1620L).map { it to "warm" }
        assertEquals(warms + (1801L to "compact"), ready.turnEnd(t0, compactEnv, at(1)).mod(compactEnv, at(1)))
        assertEquals(warms, ready.turnEnd(t0, autoEnv, at(1)).mod(autoEnv, at(1)))
        assertEquals(
            "按钮写明到期时压缩",
            KeepaliveView.On(at(1801), Duration.ofMinutes(30), compactAtEnd = true),
            keepaliveView(ready.turnEnd(t0, compactEnv, at(1)), compactEnv, at(2)),
        )
    }

    @Test
    fun `开了到期时压缩、缓存撑得到到期：省掉最后一次续，到期那一刻压缩`() {
        val compactEnv = autoEnv.copy(compactAtEnd = true)
        // 最后一次请求在 -100 秒：续在 170 … 1520；1520 续上的缓存活到 1815，撑得到 1801 的截止，1790 那次不续。
        val base = ready.copy(last = at(-100), requestAt = at(-100))
        val warms = listOf(170L, 440L, 710L, 980L, 1250L, 1520L).map { it to "warm" }
        assertEquals(warms + (1801L to "compact"), base.turnEnd(at(-100), compactEnv, at(1)).mod(compactEnv, at(1)))
        assertEquals("没开时 1790 照常续", warms + (1790L to "warm"), base.turnEnd(at(-100), autoEnv, at(1)).mod(autoEnv, at(1)))
    }

    @Test
    fun `开了到期时压缩、停在确认上等人：一轮还在进行压缩不了，到期只停止续`() {
        val compactEnv = autoEnv.copy(compactAtEnd = true)
        val waiting = ready.step(at(60), compactEnv, at(61)).asking(at(100), compactEnv, at(101))
        val events = waiting.mod(compactEnv, at(101))
        assertTrue("续过：$events", events.isNotEmpty())
        assertTrue("不压缩：$events", events.none { it.second == "compact" })
        assertTrue("截止（1900 秒）之后不续：$events", events.all { it.first < 1900 })
    }

    @Test
    fun `到期压缩之后不再压第二次：续问器报缓存作废，没有可续的缓存`() {
        val compactEnv = autoEnv.copy(compactAtEnd = true)
        val ended = ready.turnEnd(t0, compactEnv, at(1))
        val compacted = ended.next(compactEnv, at(1802), tier = five) {
            copy(epoch = epoch + 1, epochReason = "endCompact", epochAt = at(1802), lastAt = null, prompt = null, warm = null)
        }
        assertEquals(KeepaliveReply(null, false), keepaliveReply(compacted, compactEnv, at(1803), asking = true))
    }

    @Test
    fun `到期压缩做完：停止原因写保温到期、已压缩对话；用户自己压缩仍写对话已压缩`() {
        val compactEnv = autoEnv.copy(compactAtEnd = true)
        val ended = ready.turnEnd(t0, compactEnv, at(1))
        val byKeepalive = ended.next(compactEnv, at(1801), tier = five) {
            copy(epoch = epoch + 1, epochReason = "endCompact", epochAt = at(1801), lastAt = null, prompt = null, warm = null)
        }
        assertEquals("endCompact", (keepaliveView(byKeepalive, compactEnv, at(1900)) as KeepaliveView.Off).stopReason)
        val byUser = ended.ended("compact", compactEnv, at(1700))
        assertEquals("compact", (keepaliveView(byUser, compactEnv, at(1900)) as KeepaliveView.Off).stopReason)
    }

    @Test
    fun `按钮状态：关着时带上停止原因和手动关过`() {
        assertEquals(KeepaliveView.Off(stopReason = null, closedByUser = true), keepaliveView(ready.disabled(), env, at(10)))
        assertEquals(KeepaliveView.Off(stopReason = "model", closedByUser = false), keepaliveView(ready.copy(stopReason = "model"), env, at(10)))
    }
}
