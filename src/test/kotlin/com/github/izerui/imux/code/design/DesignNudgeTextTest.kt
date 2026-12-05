package com.github.izerui.imux.code.design

import org.junit.Assert.assertEquals
import org.junit.Test

class DesignNudgeTextTest {
    @Test fun `中英文提醒都带文件名设计名同类数和工具名`() {
        val hit = DesignHit("contract:Handler", "Handler", 7, "src/Example.kt")
        assertEquals(
            "你刚改的 src/Example.kt 属于「Handler」这套设计（工程内 7 个同类）。继续之前先用 design_brief 领一份设计交底，按已有方式扩展，不要用条件分支绕过。",
            designNudgeText(true, listOf(hit)),
        )
        assertEquals(
            "The file you just changed, src/Example.kt, belongs to the \"Handler\" design (7 siblings in this project). Before continuing, call design_brief to get the design brief and extend it the existing way instead of adding conditional branches.",
            designNudgeText(false, listOf(hit)),
        )
    }

    @Test fun `中英文提醒都把同一文件的多套设计合成一条并列出各自同类数`() {
        val handler = DesignHit("contract:Handler", "Handler", 7, "src/Example.kt")
        val base = DesignHit("contract:AbstractHandler", "AbstractHandler", 3, "src/Example.kt")
        assertEquals(
            "你刚改的 src/Example.kt 属于 2 套设计：「Handler」（工程内 7 个同类）、「AbstractHandler」（工程内 3 个同类）。继续之前先用 design_brief 逐套领一份设计交底，按已有方式扩展，不要用条件分支绕过。",
            designNudgeText(true, listOf(handler, base)),
        )
        assertEquals(
            "The file you just changed, src/Example.kt, belongs to 2 designs: \"Handler\" (7 siblings in this project), \"AbstractHandler\" (3 siblings in this project). Before continuing, call design_brief for each design to get its brief and extend it the existing way instead of adding conditional branches.",
            designNudgeText(false, listOf(handler, base)),
        )
    }

    @Test fun `中英文提醒都列出多套设计涉及的每个文件`() {
        val handler = DesignHit("contract:Handler", "Handler", 7, "src/A.kt")
        val naming = DesignHit("naming:src/*Step", "*Step", 4, "src/B.kt")
        assertEquals(
            "你刚改的 src/A.kt、src/B.kt 属于 2 套设计：「Handler」（工程内 7 个同类）、「*Step」（工程内 4 个同类）。继续之前先用 design_brief 逐套领一份设计交底，按已有方式扩展，不要用条件分支绕过。",
            designNudgeText(true, listOf(handler, naming)),
        )
        assertEquals(
            "The files you just changed, src/A.kt, src/B.kt, belong to 2 designs: \"Handler\" (7 siblings in this project), \"*Step\" (4 siblings in this project). Before continuing, call design_brief for each design to get its brief and extend it the existing way instead of adding conditional branches.",
            designNudgeText(false, listOf(handler, naming)),
        )
    }
}
