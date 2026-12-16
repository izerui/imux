package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语音听写设置页的源结构断言：页面与其它设置页同在 `settings` 包，入口和折行规则一起守住。 */
class ImuxVoiceUiSourceTest {
    private val source =
        SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxVoiceConfigurable.kt").normalized

    /** 跳到 Keymap 定位动作的逻辑与主设置页「新建会话快捷键」共用，在这个文件里。 */
    private val shortcutLink =
        SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ShortcutSettingsLink.kt").normalized

    @Test
    fun `自定义快捷键在当前设置窗口定位听写动作`() {
        assertTrue(source.contains("""link(ImuxBundle.message("voice.settings.shortcut.configure")) { openShortcutSettings(it.source as Component, "imux.VoiceDictation") }"""))
        assertTrue(shortcutLink.contains("Settings.KEY.getData(context)"))
        assertTrue(shortcutLink.contains("settings?.find(KeymapPanel::class.java)"))
        assertTrue(
            "先初始化页面并清除筛选，再选中听写动作",
            shortcutLink.contains("""settings.select(keymap).doWhenDone { settings.getConfigurableWithInitializedUiComponent("preferences.keymap", true) clearKeymapFilters(keymap) keymap.selectAction(actionId) }"""),
        )
    }

    @Test
    fun `定位听写动作前关闭平台原生的系统冲突筛选`() {
        val body = SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ShortcutSettingsLink.kt")
            .bodyAfter("private fun clearKeymapFilters(keymap: KeymapPanel)", '{')
        assertTrue(body.contains("filter(ActionToolbar::class.java)"))
        assertTrue(body.contains("""it.place == "KeymapEdit""""))
        assertTrue(body.contains("it.actionGroup as? DefaultActionGroup"))
        assertTrue(body.contains("it.childActionsOrStubs.asIterable()"))
        assertTrue(body.contains("filterIsInstance<ToggleAction>()"))
        assertTrue(body.contains("it.templatePresentation.icon == AllIcons.General.ShowWarning"))
        assertTrue(body.contains("if (action.isSelected(event)) action.setSelected(event, false)"))
        assertTrue(body.contains("""keymap.showOption("")"""))
    }

    @Test
    fun `没有当前设置窗口时按配置类打开并选中听写动作`() {
        assertTrue(
            shortcutLink.contains(
                """ShowSettingsUtil.getInstance().showSettingsDialog(CommonDataKeys.PROJECT.getData(context), KeymapPanel::class.java) { it.selectAction(actionId) }""",
            ),
        )
        assertFalse("设置页 ID 不能作为显示名称传入", shortcutLink.contains("""showSettingsDialog(null, "preferences.keymap")"""))
    }

    @Test
    fun `自动发送提供可调的等待时间`() {
        assertTrue(source.contains("voice.settings.autosubmit.delay"))
        assertTrue(source.contains("bindIntText"))
        assertTrue(source.contains("autoSubmitDelaySeconds"))
        assertTrue("停顿可设 0 秒（不等待，一句一发）到 10 秒", source.contains("intTextField(0..10)"))
        assertTrue("停顿时长只在开着自动发送时出现，关掉就藏起", source.contains(".visibleIf(autoSubmitToggle.selected)"))
        assertFalse(source.contains(".enabledIf(autoSubmitToggle.selected)"))
        assertTrue(source.contains("checkBox(ImuxBundle.message(\"voice.settings.continuous\"))"))
        assertTrue(source.contains(".bindSelected({ !settings.state.stopAfterSend }"))
        assertTrue(
            "持续听写与自动发送平级，不随自动发送隐藏",
            source.contains("{ v -> settings.update { it.copy(stopAfterSend = !v) } }) .comment( ImuxBundle.message(\"voice.settings.continuous.comment\"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP, ) }"),
        )
        assertFalse(
            source.contains("ImuxBundle.message(\"voice.settings.continuous.comment\"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP, ) }.visibleIf"),
        )
    }

    /**
     * 设置页开着时，用户可能经由 AI 或手机改了「持续听写」（continuous_dictation 工具）。复选框若停在旧值，
     * 就会因为和当前值不一致被判为已修改，点 OK 把刚改的偏好覆盖回去。所以复选框要跟着偏好变，
     * 监听要随设置页释放而摘掉。
     */
    @Test
    fun `设置页开着时外部改了持续听写，复选框跟着变，关页时摘掉监听`() {
        assertTrue(source.contains("continuousBox = checkBox(ImuxBundle.message(\"voice.settings.continuous\"))"))
        assertTrue(source.contains("if (state.stopAfterSend == shownStopAfterSend) return@listener"))
        assertTrue(source.contains("continuousBox?.component?.isSelected = !state.stopAfterSend"))
        assertTrue("刷新要在模态设置窗口里也能执行", source.contains("}, ModalityState.any())"))
        assertTrue(source.contains("settings.addListener(listener)"))
        assertTrue("关页时摘掉监听", source.contains("settingsListener?.let { VoiceSettings.getInstance().removeListener(it) }"))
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
        assertTrue("没找到时显示（不支持听写的系统除外）", source.contains("sogouInstallRow?.visible(dictationSupportedOnThisPlatform)"))
    }

    @Test
    fun `下载链接按平台分别指向搜狗输入法 Mac 版与 Windows 版`() {
        assertEquals("https://pinyin.sogou.com/mac/", sogouDownloadUrl(windows = false))
        assertEquals("https://pinyin.sogou.com/", sogouDownloadUrl(windows = true))
    }
}
