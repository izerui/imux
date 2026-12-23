package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionInfoToolSourceTest {
    private val source = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoTool.kt")
    private val code = source.normalized

    @Test
    fun `弹窗实际入口将当前智能体和会话快照交给统一分类`() {
        assertTrue(code.contains("val catalogs = host.toolCatalogs(file.tabId)"))
        assertTrue(code.contains("val sections = sessionInfoPages(file.agentType, usage, pi, services, catalogs, descriptions)"))
        assertTrue(code.contains("panel.display(header, sections)"))
        assertFalse(code.contains("if (file.agentType == AgentType.PI)"))
    }

    @Test
    fun `更新标题之前关闭已换会话的弹窗`() {
        val refresh = source.bodyAfter("fun refreshView()", '{')
        source.assertSameCode(
            "先拒绝旧会话的刷新，再更新标题和内容",
            """
            {
                if (popup.isDisposed) return
                if (file.sessionKey != key) {
                    popup.cancel(); return
                }
                panel.updateTitle(file.tabTitle)
                render(snapshot.usage, snapshot.branch)
                if (snapshot.readFailed) panel.readFailed()
            }
            """.trimIndent(),
            refresh,
        )
    }

    @Test
    fun `会话迁移通知关闭旧弹窗且监听随弹窗释放`() {
        assertTrue(code.contains(
            "host.addSessionKeyMigratedListener(contentLifetime) { oldKey, _ -> " +
                "if (oldKey == key) popup.cancel() }"
        ))
        assertTrue(code.contains("Disposer.register(popup, contentLifetime)"))
        assertTrue(code.contains("Disposer.register(popup, Disposable { job?.cancel() })"))
        assertTrue(code.contains("if (event.oldFile === file && event.newFile !== file) popup.cancel()"))
    }

    @Test
    fun `打开弹窗立即读取并保留手动刷新入口`() {
        val perform = source.bodyAfter("override fun perform(anchor: JComponent)", '{')
        assertTrue(source.compact(perform).contains(
            "file.agentType,::reload,{popup.cancel()}"
        ))
        assertTrue(source.compact(perform).endsWith(
            "popup.show(com.intellij.ui.awt.RelativePoint(strip,offset))reload()}"
        ))
        val reload = source.bodyAfter("fun reload()", '{')
        assertTrue(reload.contains("if (popup.isDisposed) return"))
        assertTrue(reload.contains("panel.reading()"))
        assertTrue(reload.contains("val selection = file.piCapabilitiesFor(key)?.branch"))
        assertTrue(reload.contains("val modelEnv = file.modelEnvironmentFor(key)"))
        assertTrue(reload.contains("readSessionUsage(file.agentType, transcript, selection, modelEnv) { ensureActive() }"))
    }

    @Test
    fun `弹窗打开时把焦点交给面板指定的搜索框`() {
        assertTrue(code.contains("createComponentPopupBuilder(panel, panel.preferredFocus)"))
    }

    @Test
    fun `弹窗不再定时读取或订阅内容变化`() {
        val perform = source.bodyAfter("override fun perform(anchor: JComponent)", '{')
        assertFalse(perform.contains("delay("))
        assertFalse(perform.contains("sessionInfoFingerprint("))
        assertFalse(perform.contains("monitor.addListener("))
        assertFalse(perform.contains("coordinator.addStateListener("))
        assertFalse(perform.contains("addSessionInfoChangedListener("))
        assertFalse(perform.contains("SessionDecorationsListener"))
        assertFalse(perform.contains("TurnProgressStore"))
    }

    @Test
    fun `压缩上下文只在有这条命令、终端运行时往本会话终端发送 compact 命令，发出后关闭弹窗`() {
        assertEquals("/compact", COMPACT_COMMAND)
        val compact = source.bodyAfter("fun compact(): Boolean", '{')
        source.assertSameCode(
            "先确认弹窗、会话还在，再经共用的发送函数发出，发出后才关弹窗",
            """
            {
                if (popup.isDisposed || file.sessionKey != key || !sendCompact(file)) return false
                popup.cancel()
                return true
            }
            """.trimIndent(),
            compact,
        )
        source.assertSameCode(
            "这家有压缩命令、终端在运行，才用括号粘贴发出命令",
            """
            {
                if (!file.agentType.hasCompactCommand) return false
                if (file.terminalView.sessionState.value !is TerminalViewSessionState.Running) return false
                return submitPromptText(file.terminalView.createSendTextBuilder(), COMPACT_COMMAND)
            }
            """.trimIndent(),
            source.bodyAfter("internal fun sendCompact(file: AgentTerminalVirtualFile): Boolean", '{'),
        )
        assertTrue(code.contains("compactable = file.agentType.hasCompactCommand && terminalRunning()"))
        assertTrue(source.compact(source.bodyAfter("override fun perform(anchor: JComponent)", '{')).contains(
            "file.agentType,::reload,{popup.cancel()},::compact)"
        ))
    }
}
