package com.github.izerui.imux.bridge.transcript

import com.github.izerui.imux.bridge.core.SessionEvent
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.speech.SpokenEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class SpeechTranscriptsImplTest {
    @Test
    fun `用户说话、CLI注入新一轮、按Esc中断都翻译成新一轮（停掉没念完的），轮次中插话不算`() {
        assertEquals(SpokenEvent.NewTurn, spokenEventOf(SessionEvent.UserText("继续")))
        assertEquals(SpokenEvent.NewTurn, spokenEventOf(SessionEvent.TurnStarted))
        assertEquals(SpokenEvent.NewTurn, spokenEventOf(SessionEvent.TurnInterrupted))
        assertNull(spokenEventOf(SessionEvent.MidTurnUserText("顺便")))
    }

    @Test
    fun `正文、过程说明、工具调用、结束标记各自翻译，失败原因不念`() {
        assertEquals(SpokenEvent.Text("好"), spokenEventOf(SessionEvent.AssistantText("好")))
        assertEquals(SpokenEvent.Note("我先看看"), spokenEventOf(SessionEvent.AssistantNote("我先看看")))
        assertEquals(SpokenEvent.ToolCall, spokenEventOf(SessionEvent.ToolStarted))
        assertEquals(SpokenEvent.TurnEnd, spokenEventOf(SessionEvent.TurnEnded))
        assertNull(spokenEventOf(SessionEvent.TurnFailed("boom")))
    }

    private val piAssistant =
        """{"type":"message","timestamp":"2026-11-30T10:00:00Z","message":{"role":"assistant","content":[{"type":"text","text":"新的回复"}]}}"""

    @Test
    fun `从末尾打开时不念历史，只念之后追加的`() {
        val file = Files.createTempFile("speech", ".jsonl")
        Files.writeString(file, piAssistant.replace("新的回复", "历史") + "\n")
        val cursor = SpeechTranscriptsImpl().open(file, AgentType.PI, Instant.parse("2026-11-30T09:00:00Z"), fromStart = false)
        assertEquals(emptyList<SpokenEvent>(), cursor.poll())
        Files.writeString(file, piAssistant + "\n", java.nio.file.StandardOpenOption.APPEND)
        assertEquals(listOf(SpokenEvent.Text("新的回复")), cursor.poll())
    }

    @Test
    fun `从头打开时念已有内容，但跳过早于会话创建的复制历史`() {
        val file = Files.createTempFile("speech", ".jsonl")
        Files.writeString(file, piAssistant.replace("2026-11-30T10:00:00Z", "2026-11-30T08:00:00Z").replace("新的回复", "复制来的") + "\n" + piAssistant + "\n")
        val cursor = SpeechTranscriptsImpl().open(file, AgentType.PI, Instant.parse("2026-11-30T09:00:00Z"), fromStart = true)
        assertEquals(listOf(SpokenEvent.Text("新的回复")), cursor.poll())
    }
}
