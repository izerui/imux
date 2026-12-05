package com.github.izerui.imux.code.design

import org.junit.Assert.assertEquals
import org.junit.Test

class DesignNudgeTextTest {
    @Test fun `中英文提醒都带文件名设计名同类数和工具名`() {
        val hit = DesignHit("contract:Handler", "Handler", 7, "src/Example.kt")
        assertEquals(
            "你刚改的 src/Example.kt 属于「Handler」这套设计（工程内 7 个同类）。继续之前先用 design_brief 领一份设计交底，按已有方式扩展，不要用条件分支绕过。",
            designNudgeText(true, hit),
        )
        assertEquals(
            "The file you just changed, src/Example.kt, belongs to the \"Handler\" design (7 siblings in this project). Before continuing, call design_brief to get the design brief and extend it the existing way instead of adding conditional branches.",
            designNudgeText(false, hit),
        )
    }
}
