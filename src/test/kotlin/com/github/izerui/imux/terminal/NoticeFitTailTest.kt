package com.github.izerui.imux.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

/** 一行放不下时从前面省略：能放多少放多少，保住末尾。用「字数」模拟宽度。 */
class NoticeFitTailTest {
    private fun width(limit: Int): (String) -> Boolean = { it.length <= limit }

    @Test
    fun `放得下时原样显示不加省略号`() {
        assertEquals("说完了。", fitTail("说完了。", width(10)))
    }

    @Test
    fun `放不下时保留能放下的最长末尾并在前面补省略号`() {
        assertEquals("…四五六七八九", fitTail("一二三四五六七八九", width(7)))
    }

    @Test
    fun `宽度变大时显示得更多`() {
        val text = "一二三四五六七八九十"
        assertEquals("…九十", fitTail(text, width(3)))
        assertEquals("…五六七八九十", fitTail(text, width(7)))
        assertEquals(text, fitTail(text, width(10)))
    }

    @Test
    fun `连省略号都放不下时只剩省略号`() {
        assertEquals("…", fitTail("一二三", width(0)))
    }
}
