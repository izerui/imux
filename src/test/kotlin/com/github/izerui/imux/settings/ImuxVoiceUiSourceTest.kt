package com.github.izerui.imux.settings

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音听写设置页的源结构断言：页面与其它设置页同在 `settings` 包，入口和折行规则一起守住。 */
class ImuxVoiceUiSourceTest {
    private val source =
        SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ImuxVoiceConfigurable.kt").normalized

    @Test
    fun `语音设置提供打开系统快捷键配置的入口`() {
        assertTrue(source.contains("ShowSettingsUtil.getInstance().showSettingsDialog"))
        assertTrue(source.contains("preferences.keymap"))
        assertTrue(source.contains("voice.settings.shortcut.configure"))
    }

    @Test
    fun `自动发送提供可调的等待时间`() {
        assertTrue(source.contains("voice.settings.autosubmit.delay"))
        assertTrue(source.contains("bindIntText"))
        assertTrue(source.contains("autoSubmitDelaySeconds"))
        assertTrue("等待时间只在自动发送开启时可调", source.contains(".enabledIf(autoSubmitToggle.selected)"))
    }

    @Test
    fun `语音设置的每一处控件说明都按页面宽度折行`() {
        val cellComments = Regex("""\.comment\((.*)""").findAll(source).map { it.groupValues[1] }.toList()
        assertTrue("找不到控件说明，这条断言会恒真", cellComments.isNotEmpty())
        cellComments.forEach { call ->
            assertTrue("控件说明没按页宽折行：$call", call.contains("maxLineLength = MAX_LINE_LENGTH_WORD_WRAP"))
        }
    }

    @Test
    fun `没找到搜狗时显示安装指导而找到后隐藏`() {
        assertTrue(source.contains("""browserLink(ImuxBundle.message("voice.settings.sogou.install.link"), sogouDownloadUrl())"""))
        assertTrue(source.contains("voice.settings.sogou.install.hint"))
        assertTrue("初始隐藏，检测完再决定", source.contains("}.visible(false)"))
        assertTrue("找到搜狗后隐藏", source.contains("sogouInstallRow?.visible(false)"))
        assertTrue("没找到时显示（Linux 除外）", source.contains("sogouInstallRow?.visible(!SystemInfo.isLinux)"))
    }

    @Test
    fun `下载链接按平台分别指向搜狗输入法 Mac 版与 Windows 版`() {
        assertEquals("https://pinyin.sogou.com/mac/", sogouDownloadUrl(windows = false))
        assertEquals("https://pinyin.sogou.com/", sogouDownloadUrl(windows = true))
    }
}
