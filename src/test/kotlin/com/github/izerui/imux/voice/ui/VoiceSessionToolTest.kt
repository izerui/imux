package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.voice.VoiceState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JPanel

class VoiceSessionToolTest {
    @Test
    fun `点击麦克风调用共享启停入口`() {
        var calls = 0
        val tool = VoiceSessionTool({ VoiceState.IDLE }, { true }, { calls++ }, { it })
        tool.perform(JPanel())
        assertEquals(1, calls)
    }

    @Test
    fun `录音按钮显示停止且关闭设置仍允许停止`() {
        val tool = VoiceSessionTool({ VoiceState.RECORDING }, { false }, {}, { it })
        assertEquals("voice.action.stop", tool.state().title)
        assertTrue(tool.state().enabled)
        assertFalse(tool.state().selected)
    }

    @Test
    fun `收尾期间禁止重复点击`() {
        var calls = 0
        val tool = VoiceSessionTool({ VoiceState.STOPPING }, { true }, { calls++ }, { it })
        assertFalse(tool.state().enabled)
        tool.perform(JPanel())
        assertEquals(0, calls)
    }

    @Test
    fun `语音各状态只显示图标不展开文字，录音中加红框，其余没有框`() {
        for (state in VoiceState.entries) {
            val tool = VoiceSessionTool({ state }, { true }, {}, { it })
            val presentation = tool.state()
            org.junit.Assert.assertNull("$state 不应展开文字", presentation.label)
            assertFalse("$state 不应常驻按下背景", presentation.selected)
            val recording = state == VoiceState.STARTING || state == VoiceState.RECORDING
            assertEquals(
                "$state：" + if (recording) "录音中红框" else "没有框",
                if (recording) com.github.izerui.imux.icons.NoticeTone.LIVE else null,
                presentation.tone,
            )
        }
    }

    @Test
    fun `空闲且关闭功能时按钮不可点击`() {
        val tool = VoiceSessionTool({ VoiceState.IDLE }, { false }, {}, { it })
        assertFalse(tool.state().enabled)
    }

    @Test
    fun `功能关闭且空闲时整个按钮不占位显示`() {
        assertFalse(VoiceSessionTool({ VoiceState.IDLE }, { false }, {}, { it }).visible())
        assertTrue(VoiceSessionTool({ VoiceState.IDLE }, { true }, {}, { it }).visible())
        // 录音进行中即便设置刚被关掉，仍要显示，让用户能停止
        assertTrue(VoiceSessionTool({ VoiceState.RECORDING }, { false }, {}, { it }).visible())
        assertTrue(VoiceSessionTool({ VoiceState.STARTING }, { false }, {}, { it }).visible())
        assertTrue(VoiceSessionTool({ VoiceState.STOPPING }, { false }, {}, { it }).visible())
    }

    @Test
    fun `语音开在别的会话时本会话按钮显示开始而开着语音的会话显示停止`() {
        assertEquals(VoiceState.IDLE, sessionState(VoiceState.RECORDING, ownsVoice = false))
        assertEquals(VoiceState.IDLE, sessionState(VoiceState.STARTING, ownsVoice = false))
        assertEquals(VoiceState.RECORDING, sessionState(VoiceState.RECORDING, ownsVoice = true))
        val other = VoiceSessionTool({ sessionState(VoiceState.RECORDING, ownsVoice = false) }, { true }, {}, { it })
        assertEquals("voice.action.start", other.state().title)
        assertTrue("别的会话可点，点了把语音转过来", other.state().enabled)
    }

    @Test
    fun `原会话收尾最后一句时别的会话按钮也不可点`() {
        assertEquals(VoiceState.STOPPING, sessionState(VoiceState.STOPPING, ownsVoice = false))
    }

    @Test
    fun `没有会话在录音时各会话如实显示全局状态`() {
        for (state in listOf(VoiceState.IDLE, VoiceState.ERROR, VoiceState.UNAVAILABLE)) {
            assertEquals(state, sessionState(state, ownsVoice = false))
        }
    }

    @Test
    fun `大麦克风按钮在录音的各个阶段都钉住，空闲、出错、不可用时不钉住`() {
        for (state in VoiceState.entries) {
            val tool = VoiceSessionTool({ state }, { true }, {}, { it })
            assertEquals("$state", state.inSession, tool.shortcutPinned())
        }
        assertTrue(VoiceSessionTool({ VoiceState.STARTING }, { true }, {}, { it }).shortcutPinned())
        assertTrue(VoiceSessionTool({ VoiceState.RECORDING }, { true }, {}, { it }).shortcutPinned())
        assertTrue(VoiceSessionTool({ VoiceState.STOPPING }, { true }, {}, { it }).shortcutPinned())
        assertFalse(VoiceSessionTool({ VoiceState.IDLE }, { true }, {}, { it }).shortcutPinned())
    }

    @Test
    fun `大麦克风按钮显不显示跟着设置走`() {
        var on = true
        val tool = VoiceSessionTool({ VoiceState.IDLE }, { true }, {}, { it }, hoverButton = { on })
        assertTrue(tool.shortcutEnabled())
        on = false
        assertFalse(tool.shortcutEnabled())
    }

    @Test
    fun `大麦克风按钮的位置读写都交给设置`() {
        var saved: com.github.izerui.imux.terminal.ShortcutPosition? = com.github.izerui.imux.terminal.ShortcutPosition(0.2, 0.3)
        val tool = VoiceSessionTool({ VoiceState.IDLE }, { true }, {}, { it }, hoverPosition = { saved }, moveHoverButton = { saved = it })
        assertEquals(com.github.izerui.imux.terminal.ShortcutPosition(0.2, 0.3), tool.shortcutPosition())
        tool.moveShortcut(null)
        org.junit.Assert.assertNull("恢复默认位置", saved)
    }
}
