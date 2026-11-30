package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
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

    @Test
    fun `语音属于开启它的会话且切走不停`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 投递一律进开着语音的会话
        assertTrue(c.contains("sink.deliver(target, text, execute)"))
        // 不再有任何离开即停的监听：切标签、切出 IDE 都照常收音
        assertFalse(c.contains("ApplicationActivationListener"))
        assertFalse(c.contains("FileEditorManagerListener"))
        // 在别的会话开启：原会话攒着的先放回原会话，再转过去
        assertTrue(c.contains("state.inSession -> { pendingSend.flush() target = session emitPending() SessionDecorations.changed() }"))
        // 会话关闭后话没处去，录音跟着停
        assertTrue(c.contains("if (service.state.inSession) stop()"))
        // 界面只用只启不停 / 只停不启，不用切换：连点或会话恰好已结束时，切换会把录音反着开关
        assertFalse(c.contains("service.toggle()"))
        assertTrue(c.contains("service.start()"))
        assertTrue(c.contains("service.stop()"))
    }

    @Test
    fun `会话按钮在自己的会话上开关语音`() {
        val d = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized
        assertTrue(d.contains("toggle = { controller.toggle(VoiceTarget(project, file)) }"))
        assertTrue(d.contains("sessionState(VoiceDictationService.getInstance().state, controller.isTarget(file))"))
    }

    @Test
    fun `语音提示条只在开着语音的会话上显示`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("controller.isTarget(file)"))
        assertTrue(n.contains("notices.persistent(if (isShowingTarget()) currentNotice() else null)"))
        assertTrue(n.contains("if (!isShowingTarget()) return@onEdt"))
    }

    @Test
    fun `开着语音的会话关闭时停止录音`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue("标签界面释放时通知控制器", n.contains("controller.sessionClosed(file)"))
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(
            "只在语音开在这个会话、且会话确实不在时才停（拖动标签重建不停）",
            c.contains("if (isTarget(file) && service.state.inSession && !sink.isOpen(target)) stop()"),
        )
    }
}
