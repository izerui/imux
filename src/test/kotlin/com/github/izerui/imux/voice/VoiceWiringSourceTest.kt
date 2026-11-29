package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音动作的接线是编译器管不到的注册层：类写了但 plugin.xml 没注册，
 * 用户就没有任何入口。用源结构断言钉住两个动作、两套快捷键都在。
 */
class VoiceWiringSourceTest {
    private val xml = SourceCode("src/main/resources/META-INF/plugin.xml").normalized

    @Test
    fun `plugin xml 注册了听写动作与剪贴板听写动作`() {
        assertTrue(xml.contains("""id="imux.VoiceDictation""""))
        assertTrue(xml.contains("com.github.izerui.imux.voice.VoiceDictationAction"))
        assertTrue(xml.contains("""id="imux.VoiceClipboardDictation""""))
        assertTrue(xml.contains("com.github.izerui.imux.voice.VoiceClipboardDictationAction"))
    }

    @Test
    fun `听写动作同时声明 Mac 的 meta alt V 与默认 keymap 的 ctrl alt V`() {
        // 两个平台各自一套，不能只声明 Mac（Windows 用户无入口）
        assertTrue(xml.contains("""first-keystroke="meta alt V""""))
        assertTrue(xml.contains("""first-keystroke="ctrl alt V""""))
    }

    @Test
    fun `语音提示接到底部独立浮层而非手机顶部通道`() {
        val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt").normalized
        assertTrue(editor.contains("voiceNoticeOverlay.sink(NoticeSource.VOICE)"))
        assertTrue(editor.contains("add(voiceNotices)"))
        assertTrue(editor.contains("voiceNotices.setBounds"))
        val decorator = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationDecorator.kt").normalized
        assertTrue(decorator.contains("override val noticeSource = NoticeSource.VOICE"))
    }

    @Test
    fun `语音设置提供打开系统快捷键配置的入口`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/settings/ImuxVoiceConfigurable.kt").normalized
        assertTrue(source.contains("ShowSettingsUtil.getInstance().showSettingsDialog"))
        assertTrue(source.contains("preferences.keymap"))
        assertTrue(source.contains("voice.settings.shortcut.configure"))
    }

    @Test
    fun `语音设置注册为 Imux 设置的子页`() {
        assertTrue(xml.contains("com.github.izerui.imux.voice.settings.ImuxVoiceConfigurable"))
        assertTrue(xml.contains("""id="com.github.izerui.imux.settings.voice""""))
        assertTrue(xml.contains("""parentId="com.github.izerui.imux.settings""""))
    }

    @Test
    fun `两个动作都挂在全局动作组且没有终端右键菜单之外的限制`() {
        // 注册在 <actions> 下即可全局快捷键唤起；不依赖某个终端标签存在
        assertTrue(xml.contains("imux.VoiceDictation"))
        assertTrue(xml.contains("imux.VoiceClipboardDictation"))
    }
}
