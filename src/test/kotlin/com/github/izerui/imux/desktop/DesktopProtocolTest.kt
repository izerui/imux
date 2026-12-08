package com.github.izerui.imux.desktop

import com.github.izerui.imux.progress.ProgressEndReason
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopProtocolTest {

    /** 扩展点是全局共享链：认错路径会吞掉别的 handler 的请求，认漏了桌面应用就拿到 404。 */
    @Test
    fun `只有 GET 的 sessions 与 POST 的 focus 被认领`() {
        assertEquals(DesktopRoute.SESSIONS, desktopRouteOf("/api/imux/desktop/sessions", "GET"))
        assertEquals(DesktopRoute.FOCUS, desktopRouteOf("/api/imux/desktop/focus", "POST"))
        assertNull(desktopRouteOf("/api/imux/desktop/sessions", "POST"))
        assertNull(desktopRouteOf("/api/imux/desktop/focus", "GET"))
        assertEquals(DesktopRoute.SESSIONS, desktopRouteOf("/api/imux/desktop/sessions?x=1", "GET"))
        assertNull(desktopRouteOf("/api/imux/desktop/sessions-other", "GET"))
        assertNull(desktopRouteOf("/imux/pi-session", "POST"))
    }

    /** 令牌是唯一门禁：宽松比较会让本机任意进程调动 IDE 窗口。 */
    @Test
    fun `令牌缺失、为空、前缀或多一个字符都被拒绝`() {
        val expected = "0123456789abcdef"
        assertFalse(desktopTokenMatches(null, expected))
        assertFalse(desktopTokenMatches("", expected))
        assertFalse(desktopTokenMatches(expected.dropLast(1), expected))
        assertFalse(desktopTokenMatches(expected + "x", expected))
        assertTrue(desktopTokenMatches(expected, expected))
    }

    /** 等确认的会话若被显示成「干活中」，用户就不会去点它，它也永远不会动。 */
    @Test
    fun `等待优先于运行`() {
        assertEquals(DesktopState.WAITING, desktopStateOf(waiting = true, running = true))
        assertEquals(DesktopState.WAITING, desktopStateOf(waiting = true, running = false))
        assertEquals(DesktopState.WORKING, desktopStateOf(waiting = false, running = true))
        assertEquals(DesktopState.IDLE, desktopStateOf(waiting = false, running = false))
    }

    @Test
    fun `上一轮结束原因映射到线上取值`() {
        assertEquals("normal", lastTurnWire(ProgressEndReason.NORMAL))
        assertEquals("interrupted", lastTurnWire(ProgressEndReason.INTERRUPTED))
        assertEquals("failed", lastTurnWire(ProgressEndReason.FAILED))
        assertNull(lastTurnWire(ProgressEndReason.UNKNOWN))
        assertNull(lastTurnWire(null))
    }

    @Test
    fun `sessions JSON 含协议号与进度`() {
        val withProgress = DesktopSessionView(
            tabId = "t1", key = "k1", agent = "claude", title = "修 bug", state = DesktopState.WAITING,
            lastTurn = "interrupted", percent = 40, message = "跑测试", reportedAt = 1000L, unread = true,
        )
        val without = withProgress.copy(tabId = "t2", key = "k2", state = DesktopState.IDLE, percent = null, message = null, reportedAt = null)
        val json = sessionsJson(
            idePid = 123, ideName = "IntelliJ IDEA 2026.2",
            projects = listOf(DesktopProjectView("h", "imux", "/p/imux", listOf(withProgress, without))),
        )
        val root = JsonParser.parseString(json).asJsonObject
        assertEquals(1, root["protocol"].asInt)
        assertEquals(123L, root["ide"].asJsonObject["pid"].asLong)
        assertEquals("IntelliJ IDEA 2026.2", root["ide"].asJsonObject["name"].asString)
        val project = root["projects"].asJsonArray[0].asJsonObject
        assertEquals("h", project["id"].asString)
        val first = project["sessions"].asJsonArray[0].asJsonObject
        assertEquals("t1", first["tabId"].asString)
        assertEquals("waiting", first["state"].asString)
        assertEquals("interrupted", first["lastTurn"].asString)
        assertEquals(40, first["progress"].asJsonObject["percent"].asInt)
        assertEquals("跑测试", first["progress"].asJsonObject["message"].asString)
        assertTrue(first["unread"].asBoolean)
        val second = project["sessions"].asJsonArray[1].asJsonObject
        assertTrue(second["progress"].isJsonNull)
        assertEquals("idle", second["state"].asString)
    }

    @Test
    fun `focus 请求缺字段时解析为空`() {
        assertNull(parseFocusRequest("""{"projectId":"a"}"""))
        assertNull(parseFocusRequest("x"))
        assertNull(parseFocusRequest("{}"))
        assertEquals(FocusRequest("a", "t"), parseFocusRequest("""{"projectId":"a","tabId":"t"}"""))
    }

    /** IDE 卡住时桌面端每秒问一次：不拦住就一秒压一个线程，恢复后还要连算几十遍。 */
    @Test
    fun `同一时刻只放行一个计算，算完后再放行`() {
        val flight = SingleFlight()
        var innerAttempt: Boolean? = null
        val first = flight.tryRun { innerAttempt = flight.tryRun { } }
        assertTrue("空闲时放行", first)
        assertEquals("计算进行中再来一个被拒", false, innerAttempt)
        assertTrue("算完后再次放行", flight.tryRun { })
    }

    @Test
    fun `计算抛异常后仍会放行下一个`() {
        val flight = SingleFlight()
        runCatching { flight.tryRun { error("boom") } }
        assertTrue(flight.tryRun { })
    }

    /** 弹着提交框或设置框时跳转会在模态框背后切编辑器、抢焦点。 */
    @Test
    fun `有模态框时拒绝跳转，没有时放行`() {
        assertEquals(FocusGate.BUSY, focusGate(modalShowing = true))
        assertEquals(FocusGate.ALLOWED, focusGate(modalShowing = false))
    }
}
