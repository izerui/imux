package com.github.izerui.imux.voice

import com.github.izerui.imux.terminal.ShortcutPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 设置里存的大麦克风按钮位置：没拖过、或存的值不像样时用默认位置，拖到的位置原样存取，恢复默认清掉。 */
class VoiceHoverButtonPositionTest {
    @Test
    fun `没拖过、存的值出界时都用默认位置，拖到的位置原样存取，恢复默认后回到没拖过`() {
        assertNull("没拖过", VoiceSettingsState().hoverButtonPosition())
        assertNull("横向出界", VoiceSettingsState(hoverButtonX = 1.5, hoverButtonY = 0.5).hoverButtonPosition())
        assertNull("纵向出界", VoiceSettingsState(hoverButtonX = 0.5, hoverButtonY = -0.1).hoverButtonPosition())
        val moved = VoiceSettingsState().withHoverButtonPosition(ShortcutPosition(0.3, 0.8))
        assertEquals(ShortcutPosition(0.3, 0.8), moved.hoverButtonPosition())
        assertNull("恢复默认", moved.withHoverButtonPosition(null).hoverButtonPosition())
    }
}
