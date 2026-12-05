package com.github.izerui.imux.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NearbySymbolTest {
    private fun lines(count: Int, vararg named: Pair<Int, String>): List<String> {
        val map = named.toMap()
        return List(count) { map[it] ?: "val x = $it" }
    }

    @Test fun `给定行有名字时就用给定行`() {
        assertEquals(10, nearestLineWithSymbol(lines(30, 10 to "fun run() {}", 12 to "run()"), 10, "run"))
    }

    @Test fun `名字下移时找到最近的下方行`() {
        assertEquals(14, nearestLineWithSymbol(lines(40, 14 to "fun run() {}", 30 to "run()"), 10, "run"))
    }

    @Test fun `名字上移时找到最近的上方行`() {
        assertEquals(7, nearestLineWithSymbol(lines(40, 7 to "fun run() {}", 20 to "run()"), 10, "run"))
    }

    @Test fun `超出窗口返回空`() {
        assertNull(nearestLineWithSymbol(lines(200, 100 to "fun run() {}"), 10, "run"))
        assertNull(nearestLineWithSymbol(lines(200, 70 to "fun run() {}"), 10, "run", window = 50))
    }

    @Test fun `给定行超出文件末尾时仍在窗口内找`() {
        assertEquals(19, nearestLineWithSymbol(lines(20, 19 to "fun run() {}"), 25, "run"))
    }

    @Test fun `只认整词不认子串`() {
        assertNull(nearestLineWithSymbol(lines(30, 10 to "class FooBar"), 10, "Foo"))
        assertEquals(12, nearestLineWithSymbol(lines(30, 10 to "class FooBar", 12 to "class Foo"), 10, "Foo"))
    }
}
