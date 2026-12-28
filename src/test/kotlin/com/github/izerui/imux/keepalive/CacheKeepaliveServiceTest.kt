package com.github.izerui.imux.keepalive

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/** 保温服务：每个标签一份状态，规则交给 KeepaliveRules.kt；这里测按标签记、续问器报告的解析与回复、读写排队。 */
class CacheKeepaliveServiceTest {
    private val t0: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject
    private fun at(seconds: Long) = t0.plusSeconds(seconds)

    /** 续问器的一份报告（JSON 原文），按 imux 收到时那样解析，档位按 [tier]。[turnEnd] 是最近一轮结束的时刻（秒）。 */
    private fun report(
        seq: Long, session: String? = "s", lastAt: Long? = null, prompt: Long? = null, turnEnd: Long? = null, inTurn: Boolean = false,
        kind: String = "state", warmable: Boolean? = null, busyAt: Long? = null, tier: KeepaliveTier? = KeepaliveTier.FIVE_MINUTES,
        warmedAt: Long? = null, agentsRunning: Boolean = false, askingAt: Long? = null,
    ): KeepaliveReport {
        val last = lastAt?.let { """{"at":${at(it).toEpochMilli()}${prompt?.let { p -> ""","promptTokens":$p""" } ?: ""}}""" } ?: "null"
        val text = """{"instance":"i","seq":$seq,"kind":"$kind","sessionId":${session?.let { "\"$it\"" } ?: "null"},""" +
            """"inTurn":$inTurn,"agentsRunning":$agentsRunning,"askingAt":${askingAt?.let { at(it).toEpochMilli() } ?: "null"},"turnEndAt":${turnEnd?.let { at(it).toEpochMilli() } ?: "null"},"epoch":0,"last":$last""" +
            (warmable?.let { ""","warmable":$it""" } ?: "") + (busyAt?.let { ""","busyAt":${at(it).toEpochMilli()}""" } ?: "") +
            (warmedAt?.let { ""","warm":{"at":${at(it).toEpochMilli()},"outcome":"warmed","lostStreak":0}""" } ?: "") + "}"
        return parseKeepaliveReport(json(text), tier)!!
    }

    @Test
    fun `每个标签各记各的`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.launched("b", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1), at(1))
        service.onMod("a", report(2, lastAt = 2, turnEnd = 2), at(2))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(3))
        assertTrue(service.view("a", running = true, now = at(4)) is KeepaliveView.On)
        assertEquals(KeepaliveView.Off(null, false, noCache = true), service.view("b", running = true, now = at(4)))
    }

    @Test
    fun `过时的报告（编号不比收到过的新）：不改状态，回不续、不用再问`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1, lastAt = 2, turnEnd = 2), at(2))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(3))
        val warmAt = at(2).plus(KeepaliveTier.FIVE_MINUTES.warmDelay())
        assertTrue("最新的来问照常续", service.onMod("a", report(3, lastAt = 2, turnEnd = 2, kind = "ask"), warmAt).warm)
        val stale = service.onMod("a", report(2, session = "old", lastAt = 0, kind = "ask"), warmAt)
        assertEquals(KeepaliveReply(null, false), stale)
        assertTrue("会话没被换掉", service.view("a", running = true, now = warmAt) is KeepaliveView.On)
    }

    @Test
    fun `启动时记下这次有没有别的保温插件；终端结束或关标签时这个标签的状态删掉`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, "cache-warmer", t0)
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.OtherWarmer("cache-warmer"), null), service.view("a", running = true, now = t0))
        service.closed("a")
        assertEquals(KeepaliveView.Off(null, false, noCache = true), service.view("a", running = true, now = t0))
    }

    @Test
    fun `1 小时档的 Claude Code 会话不因空闲自动压缩挡住：没设默认时长时按钮按关着显示、能选，设了就在保温`() {
        val service = CacheKeepaliveService { null }
        service.launched("b", AgentType.CLAUDE, null, t0)
        service.onMod("b", report(1, session = "b", lastAt = 1, turnEnd = 2, tier = KeepaliveTier.ONE_HOUR), at(2))
        assertEquals(KeepaliveView.Off(null, false), service.view("b", running = true, now = at(3)))
        val auto = CacheKeepaliveService({ 0L }, { _, _ -> false }, { false }, { Duration.ofHours(3) }) { Duration.ofMinutes(30) }
        auto.launched("c", AgentType.CLAUDE, null, t0)
        auto.onMod("c", report(1, session = "c", lastAt = 1, turnEnd = 2, tier = KeepaliveTier.ONE_HOUR), at(2))
        assertEquals(KeepaliveView.On(at(2).plus(Duration.ofHours(3)), Duration.ofHours(3)), auto.view("c", running = true, now = at(3)))
    }

    @Test
    fun `默认保温时长取自设置，设置关掉后按默认值保温的立即关掉`() {
        var auto: Duration? = Duration.ofMinutes(30)
        val service = CacheKeepaliveService { auto }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1), at(1))
        service.onMod("a", report(2, lastAt = 1, turnEnd = 2), at(2))
        assertEquals(KeepaliveView.On(at(2).plus(Duration.ofMinutes(30)), Duration.ofMinutes(30)), service.view("a", running = true, now = at(3)))
        auto = null
        assertEquals(KeepaliveView.Off(null, false), service.view("a", running = true, now = at(4)))
    }

    @Test
    fun `没登记过的标签不记状态：关标签后的刷新和迟到的报告都不会重建`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.closed("a")
        service.view("a", running = true, now = at(1))
        service.setTier("a", KeepaliveTier.FIVE_MINUTES, at(1), now = at(1))
        assertNull("每秒刷新读到档位也不记", service.tier("a"))
        assertEquals("迟到的报告回不用再问", KeepaliveReply(null, false), service.onMod("a", report(1, lastAt = 1, turnEnd = 2), at(2)))
        assertTrue("没有重建", service.needsTier("a", "s"))
        assertEquals(KeepaliveView.Off(null, false, noCache = true), service.view("a", running = true, now = at(3)))
    }

    @Test
    fun `每秒刷新读到的请求晚于这次启动时，才算这次启动后发过消息`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.setTier("a", KeepaliveTier.FIVE_MINUTES, t0.minusSeconds(60), now = at(1))
        assertEquals("恢复的标签刚启动：只说先发消息", KeepaliveView.Off(null, false, noCache = true), service.view("a", running = true, now = at(2)))
        service.setTier("a", KeepaliveTier.FIVE_MINUTES, at(3), now = at(4))
        assertEquals("发过消息、插件却没报到", KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, null), service.view("a", running = true, now = at(5)))
    }

    @Test
    fun `模型正在生成时来问，到了该续的时刻也不回现在续`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1, lastAt = 1, turnEnd = 2), at(2))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(3))
        val busy = service.onMod("a", report(2, lastAt = 1, turnEnd = 2, kind = "ask", busyAt = 1), at(280))
        assertFalse(busy.warm)
        assertEquals(at(271), busy.wakeAt)
    }

    @Test
    fun `回复续问器的正文：对应报告的编号、几点再来问、续不续、是否改为压缩、子代理可不可以续`() {
        assertEquals(json("""{"seq":7,"wakeAt":1797400000000,"warm":false,"compact":false,"agents":false}"""), KeepaliveReply(Instant.ofEpochMilli(1797400000000), false).toJson(7))
        assertEquals(json("""{"seq":8,"wakeAt":null,"warm":true,"compact":false,"agents":false}"""), KeepaliveReply(null, true).toJson(8))
        assertEquals(json("""{"seq":8,"wakeAt":null,"warm":true,"compact":true,"agents":false}"""), KeepaliveReply(null, true, compact = true).toJson(8))
        assertEquals(json("""{"seq":8,"wakeAt":null,"warm":false,"compact":false,"agents":true}"""), KeepaliveReply(null, false, agents = true).toJson(8))
        assertEquals(json("""{"seq":null,"wakeAt":null,"warm":false,"compact":false,"agents":false}"""), idleKeepaliveReply())
        assertEquals("兜底回复也带上报告的编号", json("""{"seq":9,"wakeAt":null,"warm":false,"compact":false,"agents":false}"""), idleKeepaliveReply(9))
    }

    /**
     * 按回复走一遍续问器（这一轮在第 2 秒结束、最后一次请求在第 1 秒）：每到回复说的时刻来问，说续就报续上的结果；
     * 说压缩就记下、报一份压缩后的状态（作废次数加一、没有请求）后停下；回复说不用再问、或不续时停下。返回 (秒, 续/压缩)。
     */
    private fun compactLoop(service: CacheKeepaliveService, tab: String): List<Pair<Long, String>> {
        val events = mutableListOf<Pair<Long, String>>()
        var n = 1L
        var warmedAt: Long? = null
        var reply = service.onMod(tab, report(n++, lastAt = 1, turnEnd = 2), at(2))
        while (true) {
            val wake = reply.wakeAt ?: break
            val second = Duration.between(t0, wake).seconds
            if (second > 7200) break
            val ask = service.onMod(tab, report(n++, lastAt = 1, turnEnd = 2, kind = "ask", warmedAt = warmedAt), wake)
            if (!ask.warm) break
            if (ask.compact) {
                events += second to "compact"
                break
            }
            events += second to "warm"
            warmedAt = second
            reply = service.onMod(tab, report(n++, lastAt = 1, turnEnd = 2, warmedAt = warmedAt), wake)
        }
        return events
    }

    /** 用户看到的：开了「保温到期时压缩对话」，Claude 与 Freehand 会话都是到期之前照常续，到期那一刻（第 902 秒）压缩，按钮悬停写明。 */
    @Test
    fun `开了到期时压缩：Claude 与 Freehand 标签各自到期前照常续、到期那一刻压缩，按钮都写明`() {
        val service = CacheKeepaliveService({ 0L }, { _, _ -> false }, { true }) { Duration.ofMinutes(15) }
        service.launched("claude", AgentType.CLAUDE, null, t0)
        service.launched("freehand", AgentType.FREEHAND, null, t0)
        val claude = compactLoop(service, "claude")
        val freehand = compactLoop(service, "freehand")
        assertEquals(listOf(271L to "warm", 541L to "warm", 811L to "warm", 902L to "compact"), claude)
        assertEquals(listOf(271L to "warm", 541L to "warm", 811L to "warm", 902L to "compact"), freehand)
        val deadline = at(2).plus(Duration.ofMinutes(15))
        val fresh = CacheKeepaliveService({ 0L }, { _, _ -> false }, { true }) { Duration.ofMinutes(15) }
        fresh.launched("claude", AgentType.CLAUDE, null, t0)
        fresh.launched("freehand", AgentType.FREEHAND, null, t0)
        fresh.onMod("claude", report(1, lastAt = 1, turnEnd = 2), at(2))
        fresh.onMod("freehand", report(1, lastAt = 1, turnEnd = 2), at(2))
        assertEquals(KeepaliveView.On(deadline, Duration.ofMinutes(15), compactAtEnd = true), fresh.view("claude", running = true, now = at(3)))
        assertEquals(KeepaliveView.On(deadline, Duration.ofMinutes(15), compactAtEnd = true), fresh.view("freehand", running = true, now = at(3)))
    }

    @Test
    fun `没开到期时压缩：Claude 标签到期只停止续，不压缩`() {
        val service = CacheKeepaliveService({ 0L }, { _, _ -> false }, { false }) { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        assertEquals(listOf(271L to "warm", 541L to "warm", 811L to "warm"), compactLoop(service, "a"))
    }

    @Test
    fun `按钮记着上次续缓存的时刻：续过之前没有，续上之后保温中和停下后都带着它`() {
        val service = CacheKeepaliveService({ 0L }, { _, _ -> false }) { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1, lastAt = 1, turnEnd = 2), at(2))
        assertNull("还没续过", (service.view("a", running = true, now = at(3)) as KeepaliveView.On).lastWarm)
        service.onMod("a", report(2, lastAt = 1, turnEnd = 2, warmedAt = 271), at(272))
        assertEquals("保温中", at(271), (service.view("a", running = true, now = at(300)) as KeepaliveView.On).lastWarm)
        assertEquals("到期停下后", at(271), (service.view("a", running = true, now = at(1000)) as KeepaliveView.Off).lastWarm)
    }

    @Test
    fun `续问器的报告：完整状态逐项解析`() {
        val parsed = parseKeepaliveReport(
            json(
                """{"instance":"i","seq":17,"kind":"ask","sessionId":"s","warmable":false,"inTurn":true,"turnEndAt":3,"epoch":2,""" +
                    """"epochReason":"compact","epochAt":4,"last":{"at":5,"promptTokens":30000},"busyAt":9,""" +
                    """"warm":{"at":7,"outcome":"warmed","lostStreak":0}}""",
            ),
            KeepaliveTier.ONE_HOUR,
        )
        assertEquals(
            KeepaliveReport(
                instance = "i", seq = 17, kind = KeepaliveReport.Kind.ASK, sessionId = "s", warmable = false, inTurn = true,
                turnEndAt = Instant.ofEpochMilli(3), epoch = 2, epochReason = "compact", epochAt = Instant.ofEpochMilli(4),
                lastAt = Instant.ofEpochMilli(5), prompt = 30_000, busyAt = Instant.ofEpochMilli(9),
                warm = KeepaliveWarm(Instant.ofEpochMilli(7), "warmed", 0), tier = KeepaliveTier.ONE_HOUR,
            ),
            parsed,
        )
    }

    @Test
    fun `续问器的报告：没有会话、没有请求、不报接口时按空和续得了算；续的结果逐项读，缺项按没续过算`() {
        val bare = parseKeepaliveReport(json("""{"instance":"i","seq":1,"kind":"state","sessionId":null,"last":null}"""), null)!!
        assertNull(bare.sessionId)
        assertNull(bare.lastAt)
        assertTrue("不报这一项按续得了算", bare.warmable)
        assertEquals("不是布尔值也按续得了算", true, parseKeepaliveReport(json("""{"seq":1,"kind":"state","warmable":"no"}"""), null)!!.warmable)
        val warmed = parseKeepaliveReport(json("""{"instance":"i","seq":2,"kind":"state","sessionId":"s","warm":{"at":5,"outcome":"lost","lostStreak":2}}"""), null)!!
        assertEquals(KeepaliveWarm(Instant.ofEpochMilli(5), "lost", 2), warmed.warm)
        assertNull("续的结果不认识时按没续过算", parseKeepaliveReport(json("""{"seq":2,"kind":"state","warm":{"at":5,"outcome":"x"}}"""), null)!!.warm)
        assertNull("续的结果没有时刻时按没续过算", parseKeepaliveReport(json("""{"seq":2,"kind":"state","warm":{"outcome":"warmed"}}"""), null)!!.warm)
    }

    @Test
    fun `续问器的报告认不出时作废：没有编号、种类不对`() {
        assertNull("没有编号", parseKeepaliveReport(json("""{"kind":"state","sessionId":"s"}"""), null))
        assertNull("种类不对", parseKeepaliveReport(json("""{"seq":1,"kind":"x"}"""), null))
        assertNull("旧格式的事件", parseKeepaliveReport(json("""{"event":"turn","sessionId":"s","at":5}"""), null))
        assertNull("旧格式单独报的续的结果", parseKeepaliveReport(json("""{"seq":1,"kind":"result","outcome":"warmed","at":5}"""), null))
    }

    @Test
    fun `会话换了或还没读到档位时要读一次`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        assertTrue(service.needsTier("a", "s"))
        service.onMod("a", report(1, lastAt = 0, turnEnd = 2), at(1))
        assertFalse("同一会话、已有档位", service.needsTier("a", "s"))
        assertTrue("换了会话", service.needsTier("a", "t"))
    }

    @Test
    fun `起步值取自设置：上下文不够时这个标签不倒计时`() {
        val service = CacheKeepaliveService({ 100_000L }) { Duration.ofMinutes(30) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1, lastAt = 0, prompt = 40_000, turnEnd = 2), at(1))
        assertEquals(100_000L, (service.view("a", running = true, at(2)) as KeepaliveView.Off).smallBelow)
        service.onMod("a", report(2, lastAt = 10, prompt = 120_000, turnEnd = 11), at(11))
        assertTrue(service.view("a", running = true, at(12)) is KeepaliveView.On)
    }

    @Test
    fun `状态的读写一律排队，点开点关和续问器的报告不会交错`() {
        val unsynchronized = CacheKeepaliveService::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.name != "getChanges" }
            .filterNot { java.lang.reflect.Modifier.isSynchronized(it.modifiers) }
            .map { it.name }
        assertTrue("这些方法没排队：$unsynchronized", unsynchronized.isEmpty())
    }

    @Test
    fun `回复续问器时：认不出的报告和不支持保温的先回不用再问，不读空闲压缩设置，档位先按这家算出的会话记录位置读、找不到再查会话列表`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveService.kt")
        val body = source.bodyAfter("internal suspend fun keepaliveModReply(project: Project, tabId: String, agentType: AgentType, json: JsonObject): JsonObject", '{')
        val code = source.compact(body)
        val early = code.indexOf(source.compact("val format = KeepaliveFormat.forAgent(agentType) ?: return idleKeepaliveReply(seq)"))
        assertTrue("不支持保温的先回不用再问", early >= 0 && early < code.indexOf("CacheKeepaliveService.getInstance"))
        assertTrue("认不出的回不用再问", code.contains(source.compact("val bare = parseKeepaliveReport(json, null) ?: return idleKeepaliveReply(seq)")))
        assertFalse("不读空闲压缩设置", "idleCompaction" in body)
        val direct = body.indexOf("format.transcriptOf(")
        val monitor = body.indexOf("sessionOf(")
        assertTrue("先按位置算", direct >= 0)
        assertTrue("会话列表只作后备", monitor > direct)
        assertTrue("会话列表里只认同一家的会话", code.contains(source.compact("?.takeIf { it.agentType == agentType }")))
        assertTrue("回复带上报告的编号", code.contains(source.compact("service.onMod(tabId, bare.copy(tier = tier)).toJson(bare.seq)")))
    }

    /** 用户看到的：同一个工程里 Freehand 标签的接口续不了，旁边 Claude 标签的保温照常能开。 */
    @Test
    fun `Freehand 标签报接口续不了，只置灰它自己，Claude 标签不受影响`() {
        val service = CacheKeepaliveService { null }
        service.launched("claude", AgentType.CLAUDE, null, t0)
        service.launched("freehand", AgentType.FREEHAND, null, t0)
        service.onMod("claude", report(1, session = "c", lastAt = 1, turnEnd = 2), at(2))
        service.onMod("freehand", report(1, session = "f", lastAt = 1, turnEnd = 2, warmable = false), at(2))
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.Unsupported, null), service.view("freehand", running = true, now = at(3)))
        assertEquals(KeepaliveView.Off(null, closedByUser = false), service.view("claude", running = true, now = at(3)))
    }

    /**
     * 按 imux 的回复走一遍续问器：每到回复说的时刻来问，说续就报一份续上的结果，直到 [until]（秒）。
     * 返回每次来问的时刻与续没续；回复说不用再问时停下。
     */
    private fun warmLoop(service: CacheKeepaliveService, tab: String, from: Long, until: Long, seq: Long): List<Pair<Long, Boolean>> {
        val asks = mutableListOf<Pair<Long, Boolean>>()
        var n = seq
        var reply = service.onMod(tab, report(n++, lastAt = 10, prompt = 200_000, turnEnd = 10, warmedAt = null), at(from))
        var lastWarm: Long? = null
        while (true) {
            val wake = reply.wakeAt ?: break
            val second = Duration.between(t0, wake).seconds
            if (second > until) break
            val ask = service.onMod(tab, report(n++, lastAt = 10, prompt = 200_000, turnEnd = 10, kind = "ask", warmedAt = lastWarm), wake)
            asks += second to ask.warm
            if (!ask.warm) break
            lastWarm = second
            reply = service.onMod(tab, report(n++, lastAt = 10, prompt = 200_000, turnEnd = 10, warmedAt = lastWarm), wake)
        }
        return asks
    }

    /**
     * 用户看到的：Claude 把命令放到后台跑、这一轮先结束了，标签图标还在转；跑多久都一直保温，不会倒数到点停掉，
     * 按钮照样从最后一次续起倒数（续一次回到满格）；后台任务停下、没开始新的一轮时，接着往下倒，到点停。
     */
    @Test
    fun `一轮结束但后台任务还在跑：超过保温时长也一直续，按钮从最后一次续起倒数；后台任务停下后接着倒数到点停`() {
        var background = true
        val span = Duration.ofMinutes(15)
        val service = CacheKeepaliveService({ 0L }, { agent, session -> agent == AgentType.CLAUDE && session == "s" && background }) { span }
        service.launched("a", AgentType.CLAUDE, null, t0)
        // 一轮在 10 秒时结束，后台任务一直跑到 2 小时
        val during = warmLoop(service, "a", from = 10, until = 7200, seq = 1)
        assertTrue("远超 15 分钟的保温时长仍在续：$during", during.size > 20 && during.all { it.second })
        val lastWarm = during.last().first
        val view = service.view("a", running = true, now = at(7200))
        assertEquals("从最后一次续起倒数，悬停写上次续的时刻", KeepaliveView.On(at(lastWarm).plus(span), span, lastWarm = at(lastWarm)), view)
        // 后台任务在 7200 秒停下（被杀掉，没有叫醒新的一轮）：截止不跳，接着往下倒
        background = false
        assertEquals("停下时截止不变", KeepaliveView.On(at(lastWarm).plus(span), span, lastWarm = at(lastWarm)), service.view("a", running = true, now = at(7200)))
        val after = warmLoop(service, "a", from = 7200, until = 7200 + 3600, seq = 10_000)
        val deadline = lastWarm + 900
        assertTrue("截止之前照常续：$after", after.any { it.second } && after.filter { it.first < deadline }.all { it.second })
        assertTrue("截止之后不再续：$after", after.none { it.second && it.first > deadline })
        assertTrue("按钮不再保温", service.view("a", running = true, now = at(deadline + 60)) !is KeepaliveView.On)
    }

    /**
     * 用户看到的：子代理放到后台、这一轮先结束了，它跑多久主对话都一直保温（Claude Code 这时的运行状态写 busy，靠续问器报）；
     * 它跑完、没开始新的一轮，接着往下倒，到点停。
     */
    @Test
    fun `一轮结束但子代理还在后台跑：过了保温时长仍保温，跑完后到点停`() {
        val service = CacheKeepaliveService { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", report(1, lastAt = 1, prompt = 200_000, turnEnd = 10, agentsRunning = true), at(10))
        // 每 270 秒续一次，续到 2700 秒（15 分钟的三倍）
        for (i in 1..10L) {
            val asked = service.onMod("a", report(2 * i, lastAt = 1, prompt = 200_000, turnEnd = 10, agentsRunning = true, kind = "ask", warmedAt = (270 * (i - 1)).takeIf { it > 0 }), at(270 * i + 1))
            assertTrue("第 $i 次来问时续", asked.warm)
            service.onMod("a", report(2 * i + 1, lastAt = 1, prompt = 200_000, turnEnd = 10, agentsRunning = true, warmedAt = 270 * i), at(270 * i + 2))
        }
        service.onMod("a", report(100, lastAt = 1, prompt = 200_000, turnEnd = 10, warmedAt = 2700), at(2710))
        assertTrue("跑完后接着倒数", service.view("a", running = true, now = at(2720)) is KeepaliveView.On)
        assertFalse("到点停", service.view("a", running = true, now = at(2700 + 900 + 1)) is KeepaliveView.On)
    }

    /** 用户看到的：会话的保温按钮是绿的，它的子代理才续；关了、不够大、离开太久，子代理也跟着不续。 */
    @Test
    fun `子代理跟着所属会话的保温走：会话在保温才可以续，没有子代理在跑、上下文不够、点了关、等人确认过了保温时长都不可以`() {
        var min = 0L
        val service = CacheKeepaliveService({ min }) { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        var seq = 0L
        fun agents(now: Long, running: Boolean = true, asking: Long? = null, last: Long = now - 1) =
            service.onMod("a", report(++seq, lastAt = last, prompt = 50_000, inTurn = true, agentsRunning = running, askingAt = asking), at(now)).agents
        assertTrue("会话在保温", agents(10))
        assertFalse("没有子代理在跑", agents(11, running = false))
        min = 100_000
        assertFalse("会话上下文不够、没保温", agents(12))
        min = 0
        assertTrue("等人确认，还在保温时长内", agents(500, asking = 13))
        assertFalse("等人确认过了保温时长", agents(1000, asking = 13))
        assertTrue("作答后恢复", agents(1001))
        service.disable("a", at(1002))
        assertFalse("点了关", agents(1003))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(1004))
        assertTrue("再选时长后恢复", agents(1005))
    }

    @Test
    fun `子代理只看自己所属的会话：一个会话关了保温，另一个会话的子代理照常可以续`() {
        val service = CacheKeepaliveService { Duration.ofMinutes(15) }
        for (tab in listOf("a", "b")) service.launched(tab, AgentType.CLAUDE, null, t0)
        for (tab in listOf("a", "b")) service.onMod(tab, report(1, session = tab, lastAt = 1, inTurn = true, agentsRunning = true), at(2))
        service.disable("a", at(3))
        assertFalse(service.onMod("a", report(2, session = "a", lastAt = 1, inTurn = true, agentsRunning = true), at(4)).agents)
        assertTrue(service.onMod("b", report(2, session = "b", lastAt = 1, inTurn = true, agentsRunning = true), at(4)).agents)
    }

    /** 用户看到的：没有后台任务时还是老样子，一轮结束后倒数保温时长，到点停。 */
    @Test
    fun `一轮结束后没有后台任务：照常倒计时，过了保温时长不再续`() {
        val service = CacheKeepaliveService({ 0L }, { _, _ -> false }) { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        val asks = warmLoop(service, "a", from = 10, until = 7200, seq = 1)
        assertTrue("15 分钟内续过：$asks", asks.any { it.second })
        assertTrue("过了截止不续：$asks", asks.none { it.second && it.first > 10 + 900 })
        assertTrue("按钮不再保温", service.view("a", running = true, now = at(7200)) !is KeepaliveView.On)
    }

    @Test
    fun `后台任务只看这个标签当前会话的：别的会话在跑后台任务，这个标签照常倒计时到点停`() {
        val service = CacheKeepaliveService({ 0L }, { _, session -> session == "other" }) { Duration.ofMinutes(15) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        val asks = warmLoop(service, "a", from = 10, until = 7200, seq = 1)
        assertTrue("15 分钟内续过：$asks", asks.any { it.second })
        assertTrue("别的会话在跑后台任务不算：$asks", asks.none { it.second && it.first > 10 + 900 })
    }

    /** 续问器重新启动（实例变了）而会话没变：状态清掉重来，后台任务照样按这个会话算，不会回「不续」。 */
    @Test
    fun `状态清掉重来但会话没变时，后台任务照样算人在楼里`() {
        val span = Duration.ofMinutes(15)
        val service = CacheKeepaliveService({ 0L }, { _, session -> session == "s" }) { span }
        service.launched("a", AgentType.CLAUDE, null, t0)
        warmLoop(service, "a", from = 10, until = 1200, seq = 1)
        // 同一会话、新的续问器实例报来一轮早已结束：后台任务仍在跑，照样算人在楼里，到点就续
        val text = """{"instance":"j","seq":1,"kind":"ask","sessionId":"s","inTurn":false,"turnEndAt":${at(10).toEpochMilli()},"epoch":0,""" +
            """"last":{"at":${at(1300).toEpochMilli()},"promptTokens":200000}}"""
        val reply = service.onMod("a", parseKeepaliveReport(json(text), KeepaliveTier.FIVE_MINUTES)!!, at(1300).plus(KeepaliveTier.FIVE_MINUTES.warmDelay()))
        assertTrue("新实例来问照常续", reply.warm)
    }
}
