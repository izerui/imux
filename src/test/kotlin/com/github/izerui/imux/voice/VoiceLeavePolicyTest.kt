package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLeavePolicyTest {
    @Test
    fun `录音中切走标签或切出 IDE 都自动停止`() {
        assertTrue(shouldStopOnLeave(VoiceState.RECORDING, VoiceLeaveReason.TAB_SWITCHED))
        assertTrue(shouldStopOnLeave(VoiceState.RECORDING, VoiceLeaveReason.IDE_DEACTIVATED))
    }

    @Test
    fun `启动中切走标签取消但切出 IDE 不停以免打断系统麦克风授权框`() {
        assertTrue(shouldStopOnLeave(VoiceState.STARTING, VoiceLeaveReason.TAB_SWITCHED))
        assertFalse(shouldStopOnLeave(VoiceState.STARTING, VoiceLeaveReason.IDE_DEACTIVATED))
    }

    @Test
    fun `已在停止或已结束时离开不再重复处理`() {
        val idle = listOf(VoiceState.STOPPING, VoiceState.IDLE, VoiceState.ERROR, VoiceState.UNAVAILABLE)
        for (state in idle) {
            assertFalse("$state 切走标签", shouldStopOnLeave(state, VoiceLeaveReason.TAB_SWITCHED))
            assertFalse("$state 切出 IDE", shouldStopOnLeave(state, VoiceLeaveReason.IDE_DEACTIVATED))
        }
    }

    @Test
    fun `离开会话后文字只放进输入框不回车`() {
        assertEquals(true, shouldPressEnter(autoSubmit = true, leftTarget = false))
        assertEquals(false, shouldPressEnter(autoSubmit = true, leftTarget = true))
        assertEquals(false, shouldPressEnter(autoSubmit = false, leftTarget = false))
        assertEquals(false, shouldPressEnter(autoSubmit = false, leftTarget = true))
    }
}
