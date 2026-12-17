package com.github.izerui.imux.terminal

import com.github.izerui.imux.icons.NoticeTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectionNoticeTest {
    @Test
    fun `全部生效时不挂提示`() {
        assertNull(injectionNotice("Freehand", emptyList()))
    }

    @Test
    fun `有没生效的项时挂一条警告，写明是哪个智能体的哪几项`() {
        val notice = injectionNotice("Freehand", listOf("skills", "keepalive"))!!
        assertEquals(NoticeTone.WARNING, notice.tone)
        assertTrue(notice.text, notice.text.contains("Freehand"))
        assertTrue(notice.text, notice.text.contains("~/.agents/skills"))   // 全局技能那一项的文案
        assertTrue("可以按 × 收起", notice.closable)
    }

    @Test
    fun `收起后同样几项不再出来，多出新的一项时重新出来`() {
        val stack = NoticeStack()
        val first = injectionNotice("Freehand", listOf("skills"))!!
        stack.setPersistent(NoticeSource.INJECTION, first)
        stack.dismiss(NoticeSource.INJECTION)

        stack.setPersistent(NoticeSource.INJECTION, injectionNotice("Freehand", listOf("skills")))
        assertTrue("同样这一项：收起后不再出来", stack.visible().none { it.source == NoticeSource.INJECTION })

        val more = injectionNotice("Freehand", listOf("skills", "env"))!!
        assertNotEquals(first.key, more.key)
        stack.setPersistent(NoticeSource.INJECTION, more)
        assertTrue("多了一项：重新出来", stack.visible().any { it.source == NoticeSource.INJECTION })
    }

    @Test
    fun `同样几项顺序不同算同一条提示`() {
        assertEquals(injectionNotice("Freehand", listOf("env", "skills"))!!.key, injectionNotice("Freehand", listOf("skills", "env"))!!.key)
    }
}
