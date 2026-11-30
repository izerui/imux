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
    fun `语音各状态只显示图标且没有常驻背景`() {
        for (state in VoiceState.entries) {
            val tool = VoiceSessionTool({ state }, { true }, {}, { it })
            val presentation = tool.state()
            org.junit.Assert.assertNull("$state 不应展开文字", presentation.label)
            org.junit.Assert.assertNull("$state 不应使用提示条底色", presentation.tone)
            assertFalse("$state 不应常驻按下背景", presentation.selected)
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
}
