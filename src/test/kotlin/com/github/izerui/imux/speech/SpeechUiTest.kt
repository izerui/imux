package com.github.izerui.imux.speech

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.speech.ui.SpeechSessionTool
import com.github.izerui.imux.speech.ui.SpeechTerminalNotice
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeTone
import com.intellij.openapi.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import javax.swing.JPanel

class SpeechUiTest {
    private val project = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.get(0)
            "hashCode" -> 1
            "toString" -> "project"
            else -> null
        }
    } as Project
    private val self = SpeechTarget(project, "tab-1", AgentType.PI)
    private val other = SpeechTarget(project, "tab-2", AgentType.CLAUDE)

    private fun tool(
        snapshot: SpeechSnapshot,
        enabled: Boolean = true,
        onToggle: () -> Unit = {},
    ) = SpeechSessionTool({ snapshot }, { snapshot.target == self }, { enabled }, onToggle, { it })

    @Test
    fun `喇叭在本会话开着时染成红色且没有按下背景，点它调用同一个开关`() {
        var toggles = 0
        val on = tool(SpeechSnapshot(self, speaking = false, error = null)) { toggles++ }
        assertEquals(com.github.izerui.imux.icons.AgentIcons.speakerActive, on.state().icon)
        assertFalse("与麦克风一致，不用按下背景", on.state().selected)
        assertEquals("speech.state.listening", on.state().title)
        assertEquals("speech.action.stop", on.state().description)
        on.perform(JPanel())
        assertEquals(1, toggles)
        val off = tool(SpeechSnapshot(other, speaking = true, error = null))
        assertEquals("开在别的会话上，这里仍是喇叭", com.github.izerui.imux.icons.AgentIcons.speaker, off.state().icon)
        assertEquals("speech.action.start", off.state().title)
    }

    @Test
    fun `开着时加红框，失败换黄框，没开没有框`() {
        assertEquals("没开：没有框", null, tool(SpeechSnapshot(other, false, null)).state().tone)
        assertEquals("开着等新回复：红框", NoticeTone.LIVE, tool(SpeechSnapshot(self, false, null)).state().tone)
        assertEquals("听写时暂停：红框", NoticeTone.LIVE, tool(SpeechSnapshot(self, false, null, paused = true)).state().tone)
        assertEquals("正在出声：红框", NoticeTone.LIVE, tool(SpeechSnapshot(self, true, null)).state().tone)
        assertEquals("失败：黄框", NoticeTone.WARNING, tool(SpeechSnapshot(self, false, "HTTP 500")).state().tone)
    }

    @Test
    fun `正在念时红色声波跳动，开着没出声或失败时是静止的红喇叭`() {
        val icons = com.github.izerui.imux.icons.AgentIcons
        assertEquals("正在出声：声波跳动", icons.speakerSpeaking, tool(SpeechSnapshot(self, speaking = true, error = null)).state().icon)
        assertEquals("开着等新回复：静止红喇叭", icons.speakerActive, tool(SpeechSnapshot(self, speaking = false, error = null)).state().icon)
        assertEquals("失败：静止红喇叭", icons.speakerActive, tool(SpeechSnapshot(self, speaking = false, error = "HTTP 500")).state().icon)
        assertEquals("没开：灰喇叭", icons.speaker, tool(SpeechSnapshot(other, speaking = true, error = null)).state().icon)
    }

    @Test
    fun `正在念与失败各有不同的样子`() {
        assertEquals("speech.state.speaking", tool(SpeechSnapshot(self, speaking = true, error = null)).state().title)
        val failed = tool(SpeechSnapshot(self, speaking = false, error = "HTTP 500")).state()
        assertEquals("speech.state.failed", failed.title)
        assertEquals(NoticeTone.WARNING, failed.tone)
    }

    @Test
    fun `听写录音时暂停朗读体现在按钮的悬停说明上`() {
        assertEquals("speech.state.paused", tool(SpeechSnapshot(self, false, null, paused = true)).state().title)
    }

    @Test
    fun `总开关关着时不占位，但开着朗读的会话仍显示并可以关掉`() {
        assertFalse(tool(SpeechSnapshot(null, false, null), enabled = false).visible())
        val stillOn = tool(SpeechSnapshot(self, false, null), enabled = false)
        assertTrue(stillOn.visible())
        assertTrue(stillOn.state().enabled)
    }

    private class Sink : NoticeSink {
        var persistent: Notice? = null
        val flashes = mutableListOf<Notice>()

        override fun persistent(notice: Notice?) {
            persistent = notice
        }

        override fun flash(notice: Notice) {
            flashes += notice
        }
    }

    private fun notice(sink: Sink) = SpeechTerminalNotice(project, "tab-1", sink, text = { key, args -> (listOf(key) + args.map { it.toString() }).joinToString(":") })

    @Test
    fun `开、关、正在念、听写暂停都不弹提示`() {
        val sink = Sink()
        val notice = notice(sink)
        for (snapshot in listOf(
            SpeechSnapshot(null, false, null),
            SpeechSnapshot(self, speaking = false, error = null),
            SpeechSnapshot(self, speaking = true, error = null),
            SpeechSnapshot(self, speaking = false, error = null, paused = true),
            SpeechSnapshot(other, speaking = true, error = null),
            SpeechSnapshot(null, false, null),
        )) {
            notice.render(snapshot)
            assertNull("$snapshot 不应占提示条", sink.persistent)
        }
        assertTrue("任何开关都不闪提示", sink.flashes.isEmpty())
    }

    @Test
    fun `只有失败时提示原因，可重试可关闭；别的会话失败不在这里显示`() {
        val sink = Sink()
        val notice = notice(sink)
        notice.render(SpeechSnapshot(self, speaking = false, error = "HTTP 500"))
        assertEquals("speech.notice.failed:HTTP 500", sink.persistent!!.text)
        assertEquals(NoticeTone.WARNING, sink.persistent!!.tone)
        assertEquals(listOf("speech.action.retry", "speech.action.stop"), sink.persistent!!.actions.map { it.text })
        notice.render(SpeechSnapshot(other, speaking = false, error = "HTTP 500"))
        assertNull(sink.persistent)
    }
}
