package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.settings.PluginLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 重命名窗口的新文案：头部副标题、框下说明、「保存」与「生成中…」。窗口本身要 IDE 才打得开，这里只核对文案。 */
class RenameSessionTitleTextTest {
    @Test
    fun `每种语言的副标题都写出是哪个智能体的会话`() {
        for (language in PluginLanguage.entries) {
            val subtitle = ImuxBundle.message(language, "dialog.rename.title.subtitle", "Codex")
            assertTrue("$language 副标题缺智能体：$subtitle", "Codex" in subtitle)
            assertFalse("$language 副标题里的撇号被吃掉或残留成对：$subtitle", "''" in subtitle || "{" in subtitle)
        }
    }

    @Test
    fun `每种语言的说明都点名智能体，并引用与按钮上一致的「自动生成」字样`() {
        for (language in PluginLanguage.entries) {
            val button = ImuxBundle.message(language, "action.generate.title.text")
            val hint = ImuxBundle.message(language, "dialog.rename.title.hint", "Pi", button)
            assertTrue("$language 说明缺智能体：$hint", "Pi" in hint)
            assertTrue("$language 说明里的按钮名与按钮不一致：$hint", button in hint)
            assertFalse("$language 说明里的撇号被吃掉或残留成对：$hint", "''" in hint || "{" in hint)
        }
    }

    @Test
    fun `每种语言的说明都提到「保存」按钮上的字`() {
        for (language in PluginLanguage.entries) {
            val save = ImuxBundle.message(language, "dialog.rename.title.save")
            val hint = ImuxBundle.message(language, "dialog.rename.title.hint", "Pi", "x")
            assertTrue("$language 说明里没提「$save」：$hint", save in hint)
        }
    }

    @Test
    fun `每种语言都有生成中的按钮文字，且与平时的不同`() {
        for (language in PluginLanguage.entries) {
            val running = ImuxBundle.message(language, "action.generate.title.running")
            assertTrue("$language 缺生成中文字", running.isNotBlank())
            assertFalse("$language 生成中与平时同字", running == ImuxBundle.message(language, "action.generate.title.text"))
        }
    }

    @Test
    fun `中文的副标题和说明`() {
        val zh = PluginLanguage.SIMPLIFIED_CHINESE
        assertEquals("Claude Code 会话 · 改名会写回 CLI，在 CLI 里也能看到", ImuxBundle.message(zh, "dialog.rename.title.subtitle", "Claude Code"))
        assertEquals(
            "「自动生成」让 Claude Code 根据对话内容拟一个标题，只填进输入框，可以再改，按保存才生效。",
            ImuxBundle.message(zh, "dialog.rename.title.hint", "Claude Code", ImuxBundle.message(zh, "action.generate.title.text")),
        )
    }
}
