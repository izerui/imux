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

/** 保温服务：每个标签一份状态，规则交给 KeepaliveRules.kt；这里测按标签记、mod 报告的解析与回复、读写排队。 */
class CacheKeepaliveServiceTest {
    private val t0: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private fun json(text: String): JsonObject = JsonParser.parseString(text).asJsonObject
    private fun event(text: String) = parseKeepaliveEvent(json(text), KeepaliveTier.FIVE_MINUTES)!!
    private fun at(seconds: Long) = t0.plusSeconds(seconds)
    private fun turn(sessionId: String = "s", atSeconds: Long = 0) =
        event("""{"event":"turn","sessionId":"$sessionId","at":${at(atSeconds).toEpochMilli()},"promptTokens":1}""")

    @Test
    fun `每个标签各记各的`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.launched("b", AgentType.CLAUDE, null, t0)
        service.onMod("a", event("""{"event":"hello","sessionId":"s"}"""), at(1))
        service.onMod("a", turn(), at(2))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(3))
        assertTrue(service.view("a", running = true, now = at(4)) is KeepaliveView.On)
        assertEquals(KeepaliveView.Off(null, false), service.view("b", running = true, now = at(4)))
    }

    @Test
    fun `启动时记下这次有没有别的保温插件；终端结束或关标签时这个标签的状态删掉`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, "cache-warmer", t0)
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.OtherWarmer("cache-warmer"), null), service.view("a", running = true, now = t0))
        service.closed("a")
        assertEquals(KeepaliveView.Off(null, false), service.view("a", running = true, now = t0))
    }

    @Test
    fun `空闲压缩按工程、按智能体记：读到一次，这家的每个标签都按它判断`() {
        val service = CacheKeepaliveService { null }
        for (tab in listOf("b", "c")) {
            service.launched(tab, AgentType.CLAUDE, null, t0)
            service.onMod(tab, event("""{"event":"hello","sessionId":"$tab"}"""), at(1))
            service.onMod(tab, parseKeepaliveEvent(json("""{"event":"turn","sessionId":"$tab","at":${at(1).toEpochMilli()}}"""), KeepaliveTier.ONE_HOUR)!!, at(2))
            assertEquals(tab, KeepaliveView.Blocked(KeepaliveBlock.IdleCompaction, null), service.view(tab, running = true, now = at(3)))
        }
        service.setIdleCompaction(AgentType.CLAUDE, false)
        assertEquals("b", KeepaliveView.Off(null, false), service.view("b", running = true, now = at(3)))
        assertEquals("c", KeepaliveView.Off(null, false), service.view("c", running = true, now = at(3)))
    }

    @Test
    fun `默认保温时长取自设置，设置关掉后按默认值保温的立即关掉`() {
        var auto: Duration? = Duration.ofMinutes(30)
        val service = CacheKeepaliveService { auto }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", event("""{"event":"hello","sessionId":"s"}"""), at(1))
        service.onMod("a", turn(atSeconds = 1), at(2))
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
        assertEquals("迟到的报告回不用再问", KeepaliveReply(null, false), service.onMod("a", turn(atSeconds = 1), at(2)))
        assertTrue("没有重建", service.needsTier("a", "s"))
        assertEquals(KeepaliveView.Off(null, false), service.view("a", running = true, now = at(3)))
    }

    @Test
    fun `每秒刷新读到的请求晚于这次启动时，才算这次启动后发过消息`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.setTier("a", KeepaliveTier.FIVE_MINUTES, t0.minusSeconds(60), now = at(1))
        assertEquals("恢复的标签刚启动：只说先发消息", KeepaliveView.Off(null, false), service.view("a", running = true, now = at(2)))
        service.setTier("a", KeepaliveTier.FIVE_MINUTES, at(3), now = at(4))
        assertEquals("发过消息、插件却没报到", KeepaliveView.Blocked(KeepaliveBlock.NotLoaded, null), service.view("a", running = true, now = at(5)))
    }

    @Test
    fun `模型正在生成时来问，到了该续的时刻也不回现在续`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", event("""{"event":"hello","sessionId":"s"}"""), at(1))
        service.onMod("a", turn(atSeconds = 1), at(2))
        service.enable("a", Duration.ofMinutes(30), running = true, now = at(3))
        val busy = service.onMod("a", event("""{"event":"ask","sessionId":"s","at":${at(1).toEpochMilli()},"busy":true}"""), at(280))
        assertFalse(busy.warm)
        assertEquals(at(271), busy.wakeAt)
    }

    @Test
    fun `回复 mod 的正文：几点再来问和续不续`() {
        assertEquals(json("""{"wakeAt":1797400000000,"warm":false}"""), KeepaliveReply(Instant.ofEpochMilli(1797400000000), false).toJson())
        assertEquals(json("""{"wakeAt":null,"warm":true}"""), KeepaliveReply(null, true).toJson())
        assertEquals(json("""{"wakeAt":null,"warm":false}"""), idleKeepaliveReply())
    }

    @Test
    fun `mod 的报告逐种解析，认不出的不算`() {
        assertEquals(KeepaliveEvent.Hello("s"), parseKeepaliveEvent(json("""{"event":"hello","sessionId":"s"}"""), null))
        assertEquals("报到说接口续不了", KeepaliveEvent.Hello("s", warmable = false), parseKeepaliveEvent(json("""{"event":"hello","sessionId":"s","warmable":false}"""), null))
        assertEquals("说续得了", KeepaliveEvent.Hello("s", warmable = true), parseKeepaliveEvent(json("""{"event":"hello","sessionId":"s","warmable":true}"""), null))
        assertEquals("不是布尔值按续得了算", KeepaliveEvent.Hello("s", warmable = true), parseKeepaliveEvent(json("""{"event":"hello","sessionId":"s","warmable":"no"}"""), null))
        assertEquals(KeepaliveEvent.Turn("s", Instant.ofEpochMilli(5), null), parseKeepaliveEvent(json("""{"event":"turn","sessionId":"s","at":5}"""), null))
        assertEquals(KeepaliveEvent.Ask("s", Instant.ofEpochMilli(5), null), parseKeepaliveEvent(json("""{"event":"ask","sessionId":"s","at":5}"""), null))
        assertEquals("正在生成", KeepaliveEvent.Ask("s", Instant.ofEpochMilli(5), null, busy = true), parseKeepaliveEvent(json("""{"event":"ask","sessionId":"s","at":5,"busy":true}"""), null))
        assertEquals(KeepaliveEvent.Result("s", "lost", Instant.ofEpochMilli(5)), parseKeepaliveEvent(json("""{"event":"result","sessionId":"s","outcome":"lost","at":5}"""), null))
        assertEquals(KeepaliveEvent.Ended("s", "compact"), parseKeepaliveEvent(json("""{"event":"ended","sessionId":"s","reason":"compact"}"""), null))
        assertNull("没有时刻的一轮", parseKeepaliveEvent(json("""{"event":"turn","sessionId":"s"}"""), null))
        assertNull("不认识的结果", parseKeepaliveEvent(json("""{"event":"result","sessionId":"s","outcome":"x","at":5}"""), null))
        assertNull("不认识的结束原因", parseKeepaliveEvent(json("""{"event":"ended","sessionId":"s","reason":"x"}"""), null))
        assertNull("不认识的事", parseKeepaliveEvent(json("""{"event":"x"}"""), null))
    }

    @Test
    fun `一轮结束和来问带上报来的上下文大小`() {
        assertEquals(
            KeepaliveEvent.Turn("s", Instant.ofEpochMilli(5), null, prompt = 30_000),
            parseKeepaliveEvent(json("""{"event":"turn","sessionId":"s","at":5,"promptTokens":30000}"""), null),
        )
        assertEquals(
            KeepaliveEvent.Ask("s", Instant.ofEpochMilli(5), null, prompt = 30_000),
            parseKeepaliveEvent(json("""{"event":"ask","sessionId":"s","at":5,"promptTokens":30000}"""), null),
        )
    }

    @Test
    fun `会话换了或还没读到档位时要读一次`() {
        val service = CacheKeepaliveService { null }
        service.launched("a", AgentType.CLAUDE, null, t0)
        assertTrue(service.needsTier("a", "s"))
        service.onMod("a", turn("s"), at(1))
        assertFalse("同一会话、已有档位", service.needsTier("a", "s"))
        assertTrue("换了会话", service.needsTier("a", "t"))
    }

    @Test
    fun `起步值取自设置：上下文不够时这个标签不倒计时`() {
        val service = CacheKeepaliveService({ 100_000L }) { Duration.ofMinutes(30) }
        service.launched("a", AgentType.CLAUDE, null, t0)
        service.onMod("a", event("""{"event":"turn","sessionId":"s","at":${at(0).toEpochMilli()},"promptTokens":40000}"""), at(1))
        assertEquals(100_000L, (service.view("a", running = true, at(2)) as KeepaliveView.Off).smallBelow)
        service.onMod("a", event("""{"event":"turn","sessionId":"s","at":${at(10).toEpochMilli()},"promptTokens":120000}"""), at(11))
        assertTrue(service.view("a", running = true, at(12)) is KeepaliveView.On)
    }

    @Test
    fun `状态的读写一律排队，点开点关和 mod 的报告不会交错`() {
        val unsynchronized = CacheKeepaliveService::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.name != "getChanges" }
            .filterNot { java.lang.reflect.Modifier.isSynchronized(it.modifiers) }
            .map { it.name }
        assertTrue("这些方法没排队：$unsynchronized", unsynchronized.isEmpty())
    }

    @Test
    fun `回复续问器时：报到和每轮结束读这家的空闲压缩，档位先按这家算出的会话记录位置读、找不到再查会话列表`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveService.kt")
        val body = source.bodyAfter("internal suspend fun keepaliveModReply(project: Project, tabId: String, agentType: AgentType, json: JsonObject): JsonObject", '{')
        val code = source.compact(body)
        val early = code.indexOf(source.compact("val format = KeepaliveFormat.forAgent(agentType) ?: return idleKeepaliveReply()"))
        assertTrue("不支持保温的先回不用再问", early >= 0 && early < code.indexOf("CacheKeepaliveService.getInstance"))
        assertTrue("报到和每轮结束读空闲压缩", code.contains(source.compact("""if (type == "hello" || type == "turn")""")) && "format.idleCompaction(" in body)
        val direct = body.indexOf("format.transcriptOf(")
        val monitor = body.indexOf("sessionOf(")
        assertTrue("先按位置算", direct >= 0)
        assertTrue("会话列表只作后备", monitor > direct)
        assertTrue("会话列表里只认同一家的会话", code.contains(source.compact("?.takeIf { it.agentType == agentType }")))
    }

    /** 用户看到的：同一个工程里 Freehand 标签的接口续不了，旁边 Claude 标签的保温照常能开。 */
    @Test
    fun `Freehand 标签报接口续不了，只置灰它自己，Claude 标签不受影响`() {
        val service = CacheKeepaliveService { null }
        service.launched("claude", AgentType.CLAUDE, null, t0)
        service.launched("freehand", AgentType.FREEHAND, null, t0)
        service.onMod("claude", event("""{"event":"hello","sessionId":"c"}"""), at(1))
        service.onMod("claude", event("""{"event":"turn","sessionId":"c","at":${at(1).toEpochMilli()}}"""), at(2))
        service.onMod("freehand", event("""{"event":"hello","sessionId":"f","warmable":false}"""), at(1))
        service.onMod("freehand", event("""{"event":"turn","sessionId":"f","at":${at(1).toEpochMilli()}}"""), at(2))
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.Unsupported, null), service.view("freehand", running = true, now = at(3)))
        assertEquals(KeepaliveView.Off(null, closedByUser = false), service.view("claude", running = true, now = at(3)))
    }

    @Test
    fun `空闲压缩各家分开记：一家关掉不影响另一家的标签`() {
        val service = CacheKeepaliveService { null }
        service.launched("claude", AgentType.CLAUDE, null, t0)
        service.onMod("claude", event("""{"event":"hello","sessionId":"s"}"""), at(1))
        service.onMod("claude", parseKeepaliveEvent(json("""{"event":"turn","sessionId":"s","at":${at(1).toEpochMilli()}}"""), KeepaliveTier.ONE_HOUR)!!, at(2))
        service.setIdleCompaction(AgentType.CODEX, false)
        assertEquals(KeepaliveView.Blocked(KeepaliveBlock.IdleCompaction, null), service.view("claude", running = true, now = at(3)))
    }
}
