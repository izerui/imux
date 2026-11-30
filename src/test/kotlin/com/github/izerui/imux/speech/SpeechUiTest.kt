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
    fun `喇叭在本会话开着时是按下状态，点它调用同一个开关`() {
        var toggles = 0
        val on = tool(SpeechSnapshot(self, speaking = false, error = null)) { toggles++ }
        assertTrue(on.state().selected)
        assertEquals("speech.state.listening", on.state().title)
        assertEquals("speech.action.stop", on.state().description)
        on.perform(JPanel())
        assertEquals(1, toggles)
        val off = tool(SpeechSnapshot(other, speaking = true, error = null))
        assertFalse("开在别的会话上，这里不是按下状态", off.state().selected)
        assertEquals("speech.action.start", off.state().title)
    }

    @Test
    fun `正在念与失败各有不同的样子`() {
        assertEquals("speech.state.speaking", tool(SpeechSnapshot(self, speaking = true, error = null)).state().title)
        val failed = tool(SpeechSnapshot(self, speaking = false, error = "HTTP 500")).state()
        assertEquals("speech.state.failed", failed.title)
        assertEquals(NoticeTone.WARNING, failed.tone)
    }

    @Test
    fun `听写录音时暂停朗读看得到：按钮和提示条都说明，且能直接关掉`() {
        assertEquals("speech.state.paused", tool(SpeechSnapshot(self, false, null, paused = true)).state().title)
        val sink = Sink()
        notice(sink).render(SpeechSnapshot(self, speaking = false, error = null, paused = true))
        assertEquals("speech.state.paused", sink.persistent!!.text)
        assertEquals(listOf("speech.action.stop"), sink.persistent!!.actions.map { it.text })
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
    fun `开、关各闪一条结果；首次渲染不闪`() {
        val sink = Sink()
        val notice = notice(sink)
        notice.render(SpeechSnapshot(null, false, null))
        assertTrue(sink.flashes.isEmpty())
        notice.render(SpeechSnapshot(self, false, null))
        assertEquals("speech.notice.enabled", sink.flashes.last().text)
        notice.render(SpeechSnapshot(other, false, null))
        assertEquals("转到别的会话也算本会话关闭", "speech.notice.disabled", sink.flashes.last().text)
        assertEquals(2, sink.flashes.size)
    }

    @Test
    fun `正在念时常驻一条可跳过可关闭，失败时显示原因可重试可关闭，别的会话不显示`() {
        val sink = Sink()
        val notice = notice(sink)
        notice.render(SpeechSnapshot(self, speaking = true, error = null))
        assertEquals(listOf("speech.action.skip", "speech.action.stop"), sink.persistent!!.actions.map { it.text })
        notice.render(SpeechSnapshot(self, speaking = false, error = "HTTP 500"))
        assertEquals("speech.notice.failed:HTTP 500", sink.persistent!!.text)
        assertEquals(NoticeTone.WARNING, sink.persistent!!.tone)
        assertEquals(listOf("speech.action.retry", "speech.action.stop"), sink.persistent!!.actions.map { it.text })
        notice.render(SpeechSnapshot(self, speaking = false, error = null))
        assertNull("开着但没在念时不占提示条", sink.persistent)
        notice.render(SpeechSnapshot(other, speaking = true, error = null))
        assertNull(sink.persistent)
    }
}
