package com.github.izerui.imux.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTextTest {
    private val placeholders = SpeechPlaceholders(code = "[代码]", table = "[表格]", link = "[链接]")

    private fun clean(text: String) = SpeechTextCleaner.clean(text, placeholders)

    @Test
    fun `代码块整段换成一句占位，不念里面的代码`() {
        val out = clean("先看这里：\n```kotlin\nval x = foo(bar)\nprintln(x)\n```\n改完了。")
        assertEquals("先看这里：\n[代码]\n改完了。", out)
        assertFalse(out.contains("println"))
    }

    @Test
    fun `连续的表格行只占一句`() {
        val out = clean("结果如下\n| a | b |\n|---|---|\n| 1 | 2 |\n以上。")
        assertEquals("结果如下\n[表格]\n以上。", out)
    }

    @Test
    fun `标题、列表、引用、加粗的符号去掉，文字保留`() {
        val out = clean("## 结论\n- **可以**做\n1. 第一步\n> 注意 `x`")
        assertEquals("结论\n可以做\n1. 第一步\n注意 x", out)
    }

    @Test
    fun `链接念文字，裸网址念成占位，长的行内代码不念`() {
        val out = clean("见[文档](https://a.b/c)，或 https://x.y/z?q=1 ，命令 `./gradlew test --tests com.github.izerui.imux.speech.SpeechTextTest`")
        assertEquals("见文档，或 [链接] ，命令 [代码]", out)
    }

    @Test
    fun `公式原样交给服务端转读法`() {
        assertEquals("面积是 \$\\frac{1}{2}ab\$", clean("面积是 \$\\frac{1}{2}ab\$"))
    }

    @Test
    fun `第一段凑够一句就发，后面的句子合并到上限以内`() {
        val chunks = SpeechChunker.split("好的。我先看一下文件。然后改代码。最后跑测试。", first = 10, max = 12)
        assertEquals(listOf("好的。", "我先看一下文件。", "然后改代码。最后跑测试。"), chunks)
    }

    @Test
    fun `切段不丢字`() {
        val text = "这是一段很长的话，" .repeat(30) + "结束。Short English sentence! Another one?"
        val chunks = SpeechChunker.split(text, first = 20, max = 60)
        assertEquals(text.filterNot(Char::isWhitespace), chunks.joinToString("").filterNot(Char::isWhitespace))
        assertTrue("第一段要短，尽早出声", chunks.first().length <= 20)
        assertTrue(chunks.all { it.length <= 60 })
    }

    @Test
    fun `没有标点的长句在上限处硬切，不劈开emoji`() {
        val text = "a".repeat(9) + "😀" + "b".repeat(20)
        val chunks = SpeechChunker.split(text, first = 10, max = 10)
        assertEquals(text, chunks.joinToString(""))
        assertTrue(chunks.none { it.isNotEmpty() && Character.isHighSurrogate(it.last()) })
    }

    @Test
    fun `英文按句号断句，版本号和路径里的点不断开`() {
        val chunks = SpeechChunker.split("Done. Updated v1.2 in a.b and ran tests. All green.", first = 10, max = 40)
        assertEquals(listOf("Done.", "Updated v1.2 in a.b and ran tests.", "All green."), chunks)
    }

    @Test
    fun `空白文字不产生任何段`() {
        assertEquals(emptyList<String>(), SpeechChunker.split("  \n\n "))
    }
}
