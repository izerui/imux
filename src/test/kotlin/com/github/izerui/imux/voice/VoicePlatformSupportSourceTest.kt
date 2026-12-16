package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这个系统能不能语音听写」只在 [dictationSupportedOnThisPlatform] 一处定义。曾经设置页判断两次、大麦克风按钮又判断一次，
 * 各写各的系统判断：哪天搜狗出了 Linux 版，改了一处漏了另一处，设置页说能用、大按钮却不出来。
 */
class VoicePlatformSupportSourceTest {
    private val settingsPage = SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxVoiceConfigurable.kt").normalized
    private val decorator = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized

    @Test
    fun `设置页的不支持说明、下载引导和大麦克风按钮都按同一处判断，各处不再自己判断系统`() {
        assertTrue("设置页的不支持说明", settingsPage.contains("if (!dictationSupportedOnThisPlatform) {"))
        assertTrue("设置页的下载引导", settingsPage.contains("sogouInstallRow?.visible(dictationSupportedOnThisPlatform)"))
        assertTrue("大麦克风按钮", decorator.contains("hoverButton = { dictationSupportedOnThisPlatform && VoiceSettings.getInstance().state.hoverButton }"))
        assertFalse("设置页不再自己判断 Linux", settingsPage.contains("SystemInfo.isLinux"))
        assertFalse("大麦克风按钮不再自己判断 Linux", decorator.contains("SystemInfo.isLinux"))
    }
}
