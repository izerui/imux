package com.github.izerui.imux.session

import com.github.izerui.imux.progress.TurnProgressStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PiSessionReportTest {
    @Test
    fun `恢复通知丢失后由下一次快照解除等待，迟到的失焦通知不再生效`() {
        val store = TurnProgressStore()
        fun receive(type: String, sequence: Int, extra: String = "") {
            val report = requireNotNull(parsePiReport(
                """{"type":"$type","tabId":"tab","sessionId":"s","cwd":"/work","sequence":"$sequence","timestampMillis":"1000"$extra}"""
            ))
            store.setWaiting(report.sessionId, requireNotNull(report.inputWaiting), requireNotNull(report.timestampMillis), report.sequence)
        }
        receive("ui_prompt_start", 1)
        assertEquals(true, store.snapshot("s").waiting)
        receive("user_message", 4, ""","inputWaiting":"false"""")
        assertEquals(false, store.snapshot("s").waiting)
        receive("ui_prompt_start", 2)
        assertEquals(false, store.snapshot("s").waiting)
    }

    @Test
    fun `等待开始和结束携带顺序与时间并拒绝无序新协议`() {
        fun body(type: String, extra: String) =
            """{"type":"$type","tabId":"tab","sessionId":"s","cwd":"/work"$extra}"""
        val metadata = ""","sequence":"2","timestampMillis":"1000""""
        assertEquals(PiReportType.UI_PROMPT_START, parsePiReport(body("ui_prompt_start", metadata))?.type)
        assertEquals(PiReportType.UI_PROMPT_END, parsePiReport(body("ui_prompt_end", metadata))?.type)
        assertEquals(2L, parsePiReport(body("ui_prompt_end", metadata))?.sequence)
        assertEquals(true, parsePiReport(body("ui_prompt_start", metadata))?.inputWaiting)
        assertEquals(false, parsePiReport(body("ui_prompt_end", metadata))?.inputWaiting)
        assertEquals(false, parsePiReport(body("session_start", metadata + ""","inputWaiting":"false""""))?.inputWaiting)
        assertEquals(true, parsePiReport(body("user_message", metadata + ""","inputWaiting":"true""""))?.inputWaiting)
        assertNull(parsePiReport(body("user_message", ""","inputWaiting":"false""""))?.inputWaiting)
        assertNull(parsePiReport(body("ui_prompt_start", "")))
        assertNull(parsePiReport(body("ui_prompt_end", "")))
    }

    @Test
    fun `解析会话切换上报体`() {
        val body =
            """{"type":"session_start","tabId":"imux-1","sessionId":"team.custom_1","cwd":"/Users/demo/proj"}"""

        assertEquals(
            PiSessionReport(
                PiReportType.SESSION_START,
                "imux-1",
                "team.custom_1",
                "/Users/demo/proj",
            ),
            parsePiReport(body),
        )
    }

    @Test
    fun `解析不含正文的用户消息提示`() {
        val body =
            """{"type":"user_message","tabId":"imux-1","sessionId":"abc-123","cwd":"/Users/demo/proj"}"""

        assertEquals(
            PiSessionReport(
                PiReportType.USER_MESSAGE,
                "imux-1",
                "abc-123",
                "/Users/demo/proj",
            ),
            parsePiReport(body),
        )
    }

    @Test
    fun `解析自动重试后的最终失败`() {
        val body =
            """{"type":"agent_settled","tabId":"imux-1","sessionId":"abc-123","cwd":"/Users/demo/proj","stopReason":"error","messageId":"msg-1"}"""

        assertEquals(
            PiSessionReport(
                PiReportType.AGENT_SETTLED,
                "imux-1",
                "abc-123",
                "/Users/demo/proj",
                PiStopReason.ERROR,
                "msg-1",
            ),
            parsePiReport(body),
        )
    }

    /** 上报来自另一个进程，任何字段都不能假定存在——损坏的报文只该被丢弃。 */
    @Test
    fun `缺字段或损坏的上报体解析为 null`() {
        assertNull(parsePiReport(""))
        assertNull(parsePiReport("这不是 json"))
        assertNull(parsePiReport("""{"tabId":"imux-1","sessionId":"abc","cwd":"/tmp"}"""))
        assertNull(parsePiReport("""{"type":"session_start","sessionId":"abc","cwd":"/tmp"}"""))
        assertNull(parsePiReport("""{"type":"session_start","tabId":"","sessionId":"abc","cwd":"/tmp"}"""))
        assertNull(parsePiReport("""{"type":"session_start","tabId":"imux-1","sessionId":"abc","cwd":""}"""))
    }

    @Test
    fun `会话 id 只接受 pi 官方允许的字符与边界`() {
        fun report(id: String) = """{"type":"session_start","tabId":"imux-1","sessionId":"$id","cwd":"/tmp"}"""

        assertEquals("a", parsePiReport(report("a"))?.sessionId)
        assertEquals("A0._-z", parsePiReport(report("A0._-z"))?.sessionId)
        assertNull(parsePiReport(report("-abc")))
        assertNull(parsePiReport(report("abc_")))
        assertNull(parsePiReport(report("a/b")))
        assertNull(parsePiReport(report("中文")))
    }

    @Test
    fun `settled 只接受 error 或 length`() {
        fun report(reason: String) =
            """{"type":"agent_settled","tabId":"imux-1","sessionId":"abc","cwd":"/tmp","stopReason":"$reason","messageId":"msg-1"}"""

        assertEquals(PiStopReason.LENGTH, parsePiReport(report("length"))?.stopReason)
        assertNull(parsePiReport(report("stop")))
        assertNull(parsePiReport(report("unknown")))
        assertNull(
            parsePiReport(
                """{"type":"agent_settled","tabId":"imux-1","sessionId":"abc","cwd":"/tmp"}""",
            ),
        )
        assertNull(
            parsePiReport(
                """{"type":"agent_settled","tabId":"imux-1","sessionId":"abc","cwd":"/tmp","stopReason":"error"}""",
            ),
        )
    }
}
