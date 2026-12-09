package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.bridge.core.HookDecision
import com.github.izerui.imux.bridge.core.HookReplies
import com.github.izerui.imux.bridge.core.TerminalKeys
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/** 手机端使用说明：两个菜单都能打开，各语言的说明与实际认的词对得上。 */
class PhoneHelpTest {
    @Test
    fun `已连接和未连接的弹窗都有使用说明入口，点了打开说明`() {
        val opened = mutableListOf<String>()
        val handler = object : PhoneMenuHandler {
            override fun bind(robotId: com.github.izerui.imux.bridge.core.RobotId) = Unit
            override fun reconnect() = Unit
            override fun disconnect() = Unit
            override fun help() { opened += "help" }
            override fun manage() = Unit
            override fun add() = Unit
        }
        val bound = PhoneBindingModel(com.github.izerui.imux.bridge.core.RobotId("r"), "飞书", "名", null)
        run {
            javax.swing.SwingUtilities.invokeAndWait {
                for ((name, model) in listOf("已连接" to bound, "未连接" to null)) {
                    val panel = PhoneMenuPanel(phoneMenuContent(model, emptyList(), "在线", "连接中"), com.github.izerui.imux.model.AgentType.CLAUDE, handler)
                    val help = panel.links.single { it.text == com.github.izerui.imux.ImuxBundle.message("bridge.help.menu") }
                    opened.clear()
                    help.doClick()
                    assertTrue("$name 时点使用说明应打开说明", opened == listOf("help"))
                }
            }
        }
    }

    @Test
    fun `每种语言写的词手机上都真的认`() {
        val bundles = File("src/main/resources/messages").listFiles { f -> f.name.startsWith("ImuxBundle") }!!
        assertTrue(bundles.size >= 10)
        bundles.forEach { file ->
            val props = Properties().apply { file.reader(Charsets.UTF_8).use(::load) }
            fun words(key: String) = props.getProperty(key).split('|').map(String::trim).filter(String::isNotEmpty)
            fun recognized(key: String, check: (String) -> Boolean) =
                words(key).also { assertTrue("${file.name} $key 为空", it.isNotEmpty()) }.forEach {
                    assertTrue("${file.name} $key 里的「$it」手机上不认", check(it))
                }

            recognized("bridge.help.stop.keys") { TerminalKeys.isStop(it) }
            recognized("bridge.help.permission.allow.keys") { HookReplies.permission(it) is HookDecision.Allow }
            recognized("bridge.help.permission.deny.keys") { HookReplies.permission(it) == HookReplies.permission("deny") }
            recognized("bridge.help.plan.deny.keys") { HookReplies.plan(it) == HookReplies.plan("no") }
            // 各语言共用的英文词必须都在
            assertTrue(words("bridge.help.stop.keys").containsAll(listOf("stop", "esc")))
            // 不带参数也可能经过 MessageFormat，花括号会被吃掉
            props.stringPropertyNames().filter { it.startsWith("bridge.help.") }.forEach {
                assertTrue("${file.name} $it 不能有花括号", '{' !in props.getProperty(it))
            }
        }
    }
}
