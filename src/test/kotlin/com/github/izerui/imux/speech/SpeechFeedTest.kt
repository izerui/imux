package com.github.izerui.imux.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeechFeedTest {
    private fun speak(text: String) = SpeechCommand.Speak(text)

    @Test
    fun `默认每写下一段就念一段，包括工具调用前的过程说明`() {
        val feed = SpeechFeed { false }
        val out =
            feed.accept(
                listOf(
                    SpokenEvent.Text("我先看一下文件。"),
                    SpokenEvent.ToolCall,
                    SpokenEvent.Text("改好了。"),
                    SpokenEvent.TurnEnd,
                ),
            )
        assertEquals(listOf(speak("我先看一下文件。"), speak("改好了。")), out)
    }

    @Test
    fun `新一轮开始清掉上一轮没念完的，只念最终回复时攒着的也作废`() {
        assertEquals(listOf(SpeechCommand.Clear), SpeechFeed { false }.accept(listOf(SpokenEvent.NewTurn)))
        val finalOnly = SpeechFeed { true }
        finalOnly.accept(listOf(SpokenEvent.Text("上一轮的")))
        assertEquals(listOf(SpeechCommand.Clear), finalOnly.accept(listOf(SpokenEvent.NewTurn)))
        assertNull(finalOnly.turnCompleted())
    }

    @Test
    fun `只念最终回复时，工具调用前的过程说明作废，结束标记时念最后一段`() {
        val feed = SpeechFeed { true }
        assertEquals(
            emptyList<SpeechCommand>(),
            feed.accept(listOf(SpokenEvent.Text("我先看一下。"), SpokenEvent.ToolCall, SpokenEvent.Text("全部改完。"))),
        )
        assertEquals(listOf(speak("全部改完。")), feed.accept(listOf(SpokenEvent.TurnEnd)))
        assertNull("已经念过，不再重复", feed.turnCompleted())
    }

    @Test
    fun `只念最终回复时，没有结束标记也能由IDE的本轮完成兜底`() {
        val feed = SpeechFeed { true }
        feed.accept(listOf(SpokenEvent.Text("第一段"), SpokenEvent.Text("第二段")))
        assertEquals(speak("第一段\n\n第二段"), feed.turnCompleted())
    }

    @Test
    fun `明确标为过程说明的正文：全念时念，只念最终回复时不念也不混进最终回复`() {
        assertEquals(listOf(speak("我先搜一下")), SpeechFeed { false }.accept(listOf(SpokenEvent.Note("我先搜一下"))))
        val finalOnly = SpeechFeed { true }
        assertEquals(emptyList<SpeechCommand>(), finalOnly.accept(listOf(SpokenEvent.Note("我先搜一下"), SpokenEvent.Text("结论"))))
        assertEquals(listOf(speak("结论")), finalOnly.accept(listOf(SpokenEvent.TurnEnd)))
    }

    @Test
    fun `只念最终回复时，完成信号先到、正文晚到的那段在宽限内直接念，过了宽限照旧攒着`() {
        var clock = 1_000L
        val feed = SpeechFeed(now = { clock }) { true }
        assertNull("这时正文还没读到", feed.turnCompleted())
        clock += SpeechFeed.LATE_REPLY_MS - 1
        assertEquals("宽限内晚到的结论直接念", listOf(speak("结论")), feed.accept(listOf(SpokenEvent.Text("结论"))))
        assertEquals("宽限只用一次", emptyList<SpeechCommand>(), feed.accept(listOf(SpokenEvent.Text("下一段"))))

        val late = SpeechFeed(now = { clock }) { true }
        late.turnCompleted()
        clock += SpeechFeed.LATE_REPLY_MS + 1
        assertEquals("过了宽限不直接念", emptyList<SpeechCommand>(), late.accept(listOf(SpokenEvent.Text("很晚的"))))
    }

    @Test
    fun `新一轮开始会取消宽限`() {
        val feed = SpeechFeed(now = { 0L }) { true }
        feed.turnCompleted()
        feed.accept(listOf(SpokenEvent.NewTurn))
        assertEquals(emptyList<SpeechCommand>(), feed.accept(listOf(SpokenEvent.Text("新一轮的过程说明"))))
    }

    @Test
    fun `默认模式下本轮完成不会重复念`() {
        val feed = SpeechFeed { false }
        feed.accept(listOf(SpokenEvent.Text("一段")))
        assertNull(feed.turnCompleted())
    }
}
