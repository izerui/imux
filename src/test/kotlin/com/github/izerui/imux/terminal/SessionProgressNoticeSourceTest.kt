package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionProgressNoticeSourceTest {
    @Test
    fun `信息弹窗不订阅或显示本轮进度`() {
        val panel = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoPanel.kt").normalized
        val tool = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoTool.kt").normalized
        assertFalse(panel.contains("SessionProgressPanel"))
        assertFalse(panel.contains("updateProgress"))
        assertFalse(tool.contains("TurnProgressStore"))
    }

    @Test
    fun `本轮进度进入顶部提示区且换会话后重读`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt")
        val code = source.normalized
        assertTrue(code.contains("noticeOverlay.sink(NoticeSource.PROGRESS)"))
        assertTrue(code.contains("progressNotices.persistent(notice)"))
        assertTrue(code.contains("progressKey.collectLatest { key -> combine(progressStore.state(key), running, languageVersion)"))
        assertTrue(code.contains("addSessionKeyMigratedListener(this) { _, _ -> progressKey.value = virtualFile.sessionKey }"))
        assertFalse(code.contains("progressBar"))
        assertFalse(code.contains("refreshProgressVisibility"))
    }

    @Test
    fun `进度条由进度记录与标签图标运行态两个状态流合成且随编辑器释放取消`() {
        val code = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt").normalized
        // 判据与标签图标同源：AgentTerminalFileIconProvider 也读 runningIds
        assertTrue(code.contains("val running = SessionMonitor.getInstance(project).runningFlow"))
        assertTrue(code.contains("sessionProgressNotice(key, snapshot, running = key in runningIds)"))
        // 开着模态对话框也照常刷新
        assertTrue(code.contains("Dispatchers.EDT + ModalityState.any().asContextElement()"))
        assertTrue(code.contains("progressJob?.cancel()"))
        // 不再有手写监听与每秒兜底刷新
        assertFalse(code.contains("updateProgress"))
        assertFalse(code.contains("SessionMonitor.getInstance(project).addListener"))
    }

    @Test
    fun `进度记录与运行态都以状态流发布`() {
        val store = SourceCode("src/main/kotlin/com/github/izerui/imux/progress/TurnProgressStore.kt").normalized
        assertFalse(store.contains("notificationPending"))
        assertFalse(store.contains("invokeLater"))
        assertFalse(store.contains("fun listen("))
        assertTrue(store.contains("states[sessionId]?.value = record.snapshot()"))
        val monitor = SourceCode("src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt").normalized
        assertTrue(monitor.contains("get() = runningState.value private set(value) { runningState.value = value }"))
        assertTrue(monitor.contains("val runningFlow: StateFlow<Set<String>> = runningState.asStateFlow()"))
        val codex = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/CodexInputWaiting.kt").normalized
        assertTrue(codex.contains("sessionKey.collectLatest { key -> store.state(key).collect { refresh.trySend(Unit) } }"))
    }
}
