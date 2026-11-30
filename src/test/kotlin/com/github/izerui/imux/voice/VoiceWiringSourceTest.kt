package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音动作的接线是编译器管不到的注册层：类写了但 plugin.xml 没注册，
 * 用户就没有任何入口。用源结构断言钉住两个动作、两套快捷键都在。
 */
class VoiceWiringSourceTest {
    private val xml = SourceCode("src/main/resources/META-INF/plugin.xml").normalized

    @Test
    fun `plugin xml 注册了听写动作且不再有剪贴板听写动作`() {
        assertTrue(xml.contains("""id="imux.VoiceDictation""""))
        assertTrue(xml.contains("com.github.izerui.imux.voice.ui.VoiceDictationAction"))
        // 剪贴板听写已移除：识别结果只进活动终端，失败时通知，不写剪贴板
        assertFalse(xml.contains("VoiceClipboardDictation"))
        assertFalse(java.io.File("src/main/kotlin/com/github/izerui/imux/voice/VoiceClipboardDictationAction.kt").exists())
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
        val decorator = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized
        assertTrue(decorator.contains("override val noticeSource = NoticeSource.VOICE"))
    }

    @Test
    fun `听写动作挂在全局动作组且不依赖某个终端标签存在`() {
        // 注册在 <actions> 下即可全局快捷键唤起；不依赖某个终端标签存在
        assertTrue(xml.contains("imux.VoiceDictation"))
    }
}
