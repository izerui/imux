package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.SourceCode
import com.intellij.openapi.util.JDOMUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class ContinuousDictationWiringTest {
    @Test
    fun `终端右键与会话列表右键引用同一个持续听写动作`() {
        val plugin = JDOMUtil.load(Path.of("src/main/resources/META-INF/plugin.xml"))
        val action = plugin.getChild("actions").getChildren("action")
            .single { it.getAttributeValue("id") == "imux.ContinuousDictation" }
        assertEquals("com.github.izerui.imux.voice.ui.ContinuousDictationAction", action.getAttributeValue("class"))
        assertEquals("Terminal.ReworkedTerminalContextMenu", action.getChild("add-to-group").getAttributeValue("group-id"))
        val tree = SourceCode("src/main/kotlin/com/github/izerui/imux/toolwindow/AgentSessionTree.kt")
        val popup = SourceCode.fromText(tree.bodyAfter("override fun invokePopup(", '{'))
        val key = popup.compact(popup.bodyAfter("fun currentKey()", '{'))
        assertTrue("已保存会话使用所点行的编号", key.contains("isNodeData.Session->data.id"))
        assertTrue("占位行换号后要找到当前打开的会话",
            key.contains("isNodeData.PendingSession->model.pendingTarget(data.pending,host.openTabKeys())"))
        val menu = popup.compact(popup.normalized)
        assertTrue(menu.contains("valsessionKey=currentKey()"))
        assertTrue(menu.contains("valtabId=host.openTabsByTabId().entries.firstOrNull{it.value==sessionKey}?.key"))
        assertTrue(menu.contains("actions.add(com.github.izerui.imux.voice.ui.ContinuousDictationAction(tabId,fromSessionList=true))"))
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/ContinuousDictationAction.kt")
        assertTrue("重绑后必须用稳定 tabId 重新查找，找不到不回退到其它会话",
            source.normalized.contains("val key = tabId?.let { host.openTabsByTabId()[it] } ?: return null host.terminalViewOf(key)"))
    }

    @Test
    fun `菜单启动只调用幂等开始入口而不是开关入口`() {
        val action = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/ContinuousDictationAction.kt")
        assertTrue(action.normalized.contains("VoiceDictationController.getInstance().start(it)"))
        assertFalse(action.normalized.contains("controller.toggle(target)"))
        val controller = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt")
        val start = controller.bodyAfter("fun start(session: VoiceTarget)", '{')
        assertFalse("启动入口不能在状态变化后反而停止", start.contains("stop()"))
        assertTrue(start.contains("state.inSession && isTarget(session.file) -> Unit"))
        assertTrue("必须在后台任务排队之前登记启动状态",
            start.contains("val begin = service.prepareStart() ?: return scope.launch(Dispatchers.IO) { begin() }"))
    }

    @Test
    fun `持续听写工具声明在模态窗口内也可调度偏好操作`() {
        val service = SourceCode("src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt")
        service.assertSameCode(
            "设置窗口打开时，偏好操作不应排到窗口关闭之后",
            """= withContext(Dispatchers.EDT + ModalityState.any().asContextElement()) {
                com.github.izerui.imux.voice.continuousDictationSettings(
                    com.github.izerui.imux.voice.VoiceSettings.getInstance(), enabled,
                )
            }""",
            service.bodyAfter("override suspend fun continuousDictation(enabled: Boolean?)", '{'),
        )
    }


    /** 通知里的「语音听写」按钮要打开的就是听写设置页：按 id 打开时，id 必须与 plugin.xml 登记的一致。 */
    @Test
    fun `通知按钮按插件描述文件登记的 id 打开听写设置页`() {
        val action = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/ContinuousDictationAction.kt").normalized
        val pluginXml = java.io.File("src/main/resources/META-INF/plugin.xml").readText()
        assertTrue(action.contains("const val VOICE_SETTINGS_ID = \"com.github.izerui.imux.settings.voice\""))
        assertTrue(action.contains("(it as? com.intellij.openapi.options.SearchableConfigurable)?.id == VOICE_SETTINGS_ID"))
        assertTrue(
            "plugin.xml 里听写设置页登记的就是这个 id",
            Regex("""instance="com\.github\.izerui\.imux\.settings\.ui\.ImuxVoiceConfigurable"\s+id="com\.github\.izerui\.imux\.settings\.voice"""").containsMatchIn(pluginXml),
        )
    }
}
