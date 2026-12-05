package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.overview.TrailState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 轨迹还没法生成时（例如会话还没落盘），右上角的轨迹按钮是禁用的、点了不展开；此前快捷键却能把空卡片
 * 展开出来，而且按钮不显示选中态。快捷键要与按钮一致：不可用时不能展开，但已展开的总能收起。
 */
class ToggleSessionTrailActionTest {
    @Test
    fun `不可用时不能展开`() = assertFalse(trailToggleAllowed(expanded = false, TrailState.Unavailable))

    @Test
    fun `已展开时总能收起，哪怕此刻不可用`() = assertTrue(trailToggleAllowed(expanded = true, TrailState.Unavailable))

    @Test
    fun `可用时照常展开`() = assertTrue(trailToggleAllowed(expanded = false, TrailState.Empty))

    @Test
    fun `快捷键的可用状态与执行都经过同一个判断`() {
        val action = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/ToggleSessionTrailAction.kt").normalized
        assertTrue("菜单与快捷键里灰掉", action.contains("event.presentation.isEnabled = trailToggleAllowed(file.trailExpanded, trailStateOf(project, file))"))
        assertTrue("执行前再判断一次", action.contains("if (!trailToggleAllowed(file.trailExpanded, trailStateOf(project, file))) return"))
    }
}
