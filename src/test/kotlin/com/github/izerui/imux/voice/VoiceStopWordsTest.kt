package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** 朗读时只认停止口令：喇叭念到的那一处过滤掉，用户喊的才算。 */
class VoiceStopWordsTest {
    private val spoken = listOf("我先看一下这个文件的结构，", "然后把发送后停止听写的逻辑改成轮流对话。")

    @Test
    fun `没有口令时为 -1`() {
        assertEquals(-1, VoiceStopWords.find("我先看一下这个文件的结构", spoken))
    }

    @Test
    fun `用户接在喇叭声后面喊的口令算，位置在口令末尾`() {
        // 「我先看一下这个文件的结构」12 个字 + 「暂停」
        assertEquals(14, VoiceStopWords.find("我先看一下这个文件的结构暂停", spoken))
        assertEquals(14, VoiceStopWords.find("我先看一下这个文件的结构，暂停，帮我看看日志", spoken))
    }

    @Test
    fun `喇叭念到的口令词按前后的字认出来过滤掉`() {
        assertEquals(-1, VoiceStopWords.find("然后把发送后停止听写的逻辑", spoken))
        // 后面的字还没识别出来时，按前一个字认
        assertEquals(-1, VoiceStopWords.find("然后把发送后停止", spoken))
    }

    @Test
    fun `原文里有这个词，用户喊的那一处照样算`() {
        // 喇叭念过「停止听写」，用户在别处喊「停止」
        val heard = "然后把发送后停止听写的逻辑改成停止，换个做法"
        assertEquals(VoiceStopWords.countChars("然后把发送后停止听写的逻辑改成停止"), VoiceStopWords.find(heard, spoken))
    }

    @Test
    fun `只喊了口令、没在念时都算`() {
        assertEquals(2, VoiceStopWords.find("停下。", spoken))
        assertEquals(2, VoiceStopWords.find("暂停", emptyList()))
        assertEquals(4, VoiceStopWords.find("Stop!", emptyList()))
    }

    @Test
    fun `一句里有几处口令时以最后一处为准，之后的才是要求`() {
        val heard = "暂停，等一下，帮我看看日志"
        assertEquals(VoiceStopWords.countChars("暂停等一下"), VoiceStopWords.find(heard, spoken))
    }

    @Test
    fun `切口切掉口令和之前的字，只留要求；出了整句从头再记`() {
        val cut = VoiceReadingCut()
        cut.skip(VoiceStopWords.find("我先看一下这个文件的结构，暂停，帮我看看", spoken))
        assertEquals("帮我看看", cut.apply("我先看一下这个文件的结构，暂停，帮我看看"))
        // 识别后来补了标点：只数字母数字，切口不变
        assertEquals("帮我看看日志", cut.apply("我先看一下，这个文件的结构。暂停。帮我看看日志"))
        cut.sentenceEnded()
        assertEquals("再跑一遍测试", cut.apply("再跑一遍测试"))
    }

    @Test
    fun `朗读期间没喊停的整句全部切掉`() {
        val cut = VoiceReadingCut()
        val heard = "我先看一下这个文件的结构"
        cut.skip(VoiceStopWords.countChars(heard))
        assertEquals("", cut.apply(heard))
    }
}
