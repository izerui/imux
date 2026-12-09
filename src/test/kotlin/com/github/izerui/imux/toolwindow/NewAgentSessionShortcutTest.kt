package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 双击 ⌘ / Alt 新建会话只活在 plugin.xml 里：动作没登记、少声明一个 keymap、手势写错，
 * 编译和其它单测都发现不了，用户看到的只是「连按两下没反应」。
 */
class NewAgentSessionShortcutTest {
    private val actionTag: String by lazy {
        val xml = File("src/main/resources/META-INF/plugin.xml").readText()
        Regex("""<action\s[^>]*id="imux\.NewAgentSession"[\s\S]*?</action>""").find(xml)?.value
            ?: error("plugin.xml 未注册 imux.NewAgentSession")
    }

    private fun gesture(
        keystroke: String,
        keymap: String,
    ) = """<keyboard-gesture-shortcut keystroke="$keystroke" modifier="dblClick" keymap="$keymap"/>"""

    @Test
    fun `新建会话动作指向正确的类`() {
        assertTrue(actionTag, actionTag.contains("""class="${NewAgentSessionAction::class.java.name}""""))
    }

    @Test
    fun `两个 Mac 基础键位都绑了双击 Command`() {
        assertTrue("Mac OS X 10.5+（新版 macOS 默认键位）未绑双击 ⌘", actionTag.contains(gesture("meta META", "Mac OS X 10.5+")))
        assertTrue("Mac OS X（旧版 macOS 键位）未绑双击 ⌘", actionTag.contains(gesture("meta META", "Mac OS X")))
    }

    @Test
    fun `Windows 根键位改为双击 Ctrl`() {
        assertTrue(actionTag.contains(gesture("control CONTROL", "\$default")))
        org.junit.Assert.assertFalse(actionTag.contains(gesture("alt ALT", "\$default")))
    }

    @Test
    fun `Linux 基础键位保留双击 Alt`() {
        for (keymap in listOf("Default for XWin", "Default for GNOME", "Default for KDE")) {
            assertTrue("$keymap 未保留双击 Alt", actionTag.contains(gesture("alt ALT", keymap)))
        }
    }

    @Test
    fun `菜单在窗口正中弹出`() {
        val action =
            SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/NewAgentSessionAction.kt").normalized
        assertTrue("快捷键应调用居中弹出", action.contains("NewSessionPopup.showCentered("))
        val centered =
            SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/NewSessionPopup.kt").normalized
                .substringAfter("fun showCentered(").substringBefore("private fun create(")
        assertTrue("双击快捷键应弹出启动器", centered.contains("NewSessionLauncher.show("))
        assertTrue("启动器应带「新建会话」标题", centered.contains("ImuxBundle.message(\"action.new.session.text\")"))
        val launcher =
            SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/NewSessionLauncher.kt").normalized
                .substringAfter("fun show(").substringBefore("internal class LauncherView(")
        assertTrue("启动器应使用平台的 showCenteredInCurrentWindow", launcher.contains("popup.showCenteredInCurrentWindow(project)"))
    }

    @Test
    fun `启动器的上下键、回车、数字键都以弹窗为生命周期注册`() {
        val launcher =
            SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/NewSessionLauncher.kt").normalized
                .substringAfter("fun show(").substringBefore("internal class LauncherView(")
        for (key in listOf("VK_UP", "VK_DOWN", "VK_ENTER")) {
            assertTrue("$key 没有绑定", launcher.contains("bind(KeyEvent.$key"))
        }
        assertTrue("数字键 1–9 没有绑定", launcher.contains("bind(KeyEvent.VK_0 + digit, KeyEvent.VK_NUMPAD0 + digit)"))
        assertTrue("快捷键应以 popup 为 parent Disposable，弹窗关了随之注销", launcher.contains("root, popup, )"))
    }

    @Test
    fun `管理智能体按的设置页名字与 plugin xml 登记的一致`() {
        val xml = File("src/main/resources/META-INF/plugin.xml").readText()
        val popup = SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/NewSessionPopup.kt").normalized
        val name = Regex("""IMUX_SETTINGS_DISPLAY_NAME = "([^"]+)"""").find(popup)?.groupValues?.get(1)
            ?: error("NewSessionPopup 未声明 IMUX_SETTINGS_DISPLAY_NAME")
        assertTrue(
            "plugin.xml 里 ImuxSettingsConfigurable 的 displayName 不是 $name，点「管理智能体…」会打不开 imux 设置页",
            Regex("""instance="com\.github\.izerui\.imux\.settings\.ui\.ImuxSettingsConfigurable"[^/]*displayName="${Regex.escape(name)}"""").containsMatchIn(xml),
        )
    }
}
