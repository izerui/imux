package com.github.izerui.imux.terminal

import com.github.izerui.imux.settings.PluginLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PropertyResourceBundle

class SessionToolLabelsTest {
    @Test
    fun `无 IDE 时按英文查询并区分服务`() {
        assertEquals("IDE tools", sessionServerLabel("idea"))
        assertEquals("Send file", sessionToolLabel("mcp__imux_mobile__send_file")?.first)
        assertNull(sessionToolLabel("mcp__idea__send_file"))
        assertNull(sessionToolLabel("send_file"))
        assertNull(sessionToolLabel("mcp__idea__missing"))
        assertNull(sessionServerLabel("missing"))
    }

    @Test
    fun `内置工具兼容首字母大写和小写`() {
        for ((name, title) in mapOf("Bash" to "Run command", "Read" to "Read file", "Edit" to "Edit file", "Write" to "Write file")) {
            assertEquals(title, sessionToolLabel(name)?.first)
            assertEquals(title, sessionToolLabel(name.lowercase())?.first)
        }
    }

    @Test
    fun `简体中文服务和工具文案与原型一致`() {
        val labels = SessionToolLabels(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals("手机传送", labels.server("imux_mobile"))
        assertEquals("会话控制", labels.server("imux_session"))
        assertEquals("代码导航", labels.server("imux_code"))
        assertEquals("IDE 工具", labels.server("idea"))
        assertEquals("浏览器操作", labels.skill("agent-browser"))
        assertEquals("界面设计", labels.skill("huashu-design"))
        assertNull(labels.skill("custom-skill"))
        assertEquals("查找用法" to "查找引用位置和相关测试。", labels.tool("mcp__imux_code__find_references"))
        assertEquals("执行命令" to "在终端运行命令并读取输出。", labels.tool("bash"))
    }

    @Test
    fun `逐语言核对独立资源与查询结果避免缺失时回退英文`() {
        val keys = resources(PluginLanguage.ENGLISH).keySet()
        assertEquals(82, keys.count { it.startsWith("mcp__") })
        assertEquals(96, keys.size)
        assertTrue("mcp__imux_session__cancel_pending_message" !in keys)
        assertTrue("mcp__imux_session__close_session" in keys)
        assertTrue("mcp__imux_session__set_session_title" in keys)
        assertTrue("mcp__imux_session__set_session_tags" in keys)
        for (language in PluginLanguage.entries) {
            val bundle = resources(language)
            assertEquals(language.id, keys, bundle.keySet())
            val labels = SessionToolLabels(language)
            for (key in keys) {
                val text = bundle.getString(key)
                val context = "${language.id}: $key"
                assertTrue(context, text.isNotBlank())
                if (key.startsWith("server.")) {
                    assertEquals(context, text, labels.server(key.removePrefix("server.")))
                } else if (key.startsWith("skill.")) {
                    assertEquals(context, text, labels.skill(key.removePrefix("skill.")))
                } else {
                    val parts = text.split('|')
                    assertEquals(context, 2, parts.size)
                    assertTrue(context, parts.none { it.isBlank() })
                    assertEquals(context, parts[0] to parts[1], labels.tool(key))
                }
            }
        }
    }

    private fun resources(language: PluginLanguage): PropertyResourceBundle {
        val suffix = if (language == PluginLanguage.ENGLISH) "" else "_${language.locale}"
        val path = "/messages/SessionToolLabels$suffix.properties"
        return checkNotNull(javaClass.getResourceAsStream(path)) { path }.reader().use { PropertyResourceBundle(it) }
    }
}
