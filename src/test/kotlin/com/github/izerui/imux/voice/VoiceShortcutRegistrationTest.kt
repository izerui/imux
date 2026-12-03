package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import com.intellij.openapi.util.JDOMUtil
import com.intellij.terminal.frontend.view.TerminalAllowedActionsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceShortcutRegistrationTest {
    @Test
    fun `听写动作通过已注册的扩展允许在终端响应快捷键`() {
        val xml = JDOMUtil.load(SourceCode("src/main/resources/META-INF/plugin.xml").source)
        val providers = xml.getChildren("extensions")
            .filter { it.getAttributeValue("defaultExtensionNs") == "org.jetbrains.plugins.terminal" }
            .flatMap { it.getChildren("allowedActionsProvider") }
        assertEquals("必须向终端注册快捷键允许列表，仅注册 AnAction 不够", 1, providers.size)

        val provider = Class.forName(providers.single().getAttributeValue("implementation"))
            .getDeclaredConstructor().newInstance() as TerminalAllowedActionsProvider
        assertEquals(listOf("imux.VoiceDictation"), provider.getActionIds())
        val registeredActions = xml.getChildren("actions").flatMap { it.getChildren("action") }
        assertTrue("允许列表必须指向实际注册的听写动作", registeredActions.any {
            it.getAttributeValue("id") == "imux.VoiceDictation" &&
                it.getAttributeValue("class") == "com.github.izerui.imux.voice.ui.VoiceDictationAction"
        })
    }
}
