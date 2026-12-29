package com.github.izerui.imux.terminal

import com.github.izerui.imux.session.PiSessionReport
import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.fileEditor.FileEditorManagerKeys
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.ex.FakeFileType
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.testFramework.LightVirtualFile

/**
 * 承载一个终端会话的虚拟文件。结构参照 JetBrains 自己的
 * `com.intellij.terminal.frontend.editor.TerminalViewVirtualFile`。
 *
 * 平台的 `TerminalViewVirtualFile` / `TerminalViewFileEditor` /
 * `TerminalViewFileEditorProvider` 是 Kotlin `internal`，插件源码无法引用；因此 imux
 * 自己实现虚拟文件、编辑器和 provider，并由 [TerminalHost] 管理 [TerminalView] 的生命周期。
 *
 * @param sessionKey 该终端当前的记账 key。新建会话落盘前可能是 `pending-*`，绑定后会
 *   迁移为真实会话 id；用户在终端里 `/clear` 或 `/new` 后也会跟着迁移。
 * @param sessionId 可供用户复制的真实会话 id；尚未落盘且无法预分配时为 null。
 * @param tabId 终端自身的身份，一生不变。以 [com.github.izerui.imux.session.IMUX_TAB_ENV]
 *   注入给 CLI 进程，是把进程认回终端、进而发现 sessionKey 漂移的唯一依据。
 */
class AgentTerminalVirtualFile(
    name: String,
    val terminalView: TerminalView,
    var sessionKey: String,
    val agentType: AgentType,
    val tabId: String,
    var sessionId: String? = null,
) : LightVirtualFile(name, AgentTerminalFileType, "") {
    var tabTitle: String = name

    /** 启动时已分配的正式编号可以直接保存标签，无需等到会话列表扫到记录。 */
    internal val tagKey: String get() = sessionId ?: sessionKey

    /** 由另一个会话的 AI 开出来的（`open_session`）：它不能再开新的，免得一个接一个开下去。不存档，IDE 重启后恢复的标签按普通标签算。 */
    var openedByAgent: Boolean = false

    // 新会话的首报可能早于 sessionKey 迁移，旧报告也可能晚到；弹窗按发起查询时的 key 读取。
    private val piReports = java.util.concurrent.ConcurrentHashMap<String, PiSessionReport>()
    internal fun recordPiCapabilities(report: PiSessionReport) {
        piReports.compute(report.sessionId) { _, previous ->
            val last = previous?.timestampMillis
            val now = report.timestampMillis
            if (last != null && now != null && (now < last ||
                    (now == last && (report.sequence ?: 0) < (previous.sequence ?: 0)))) previous else report
        }
    }

    internal fun piCapabilitiesFor(key: String): PiSessionReport? = piReports[key]
    internal fun clearPiCapabilities() = piReports.clear()

    private var modelEnvironment: Pair<String, Map<String, String>>? = null

    internal fun recordModelEnvironment(session: String, env: Map<String, String>?) {
        modelEnvironment = env?.let { session to it }
    }

    internal fun modelEnvironmentFor(key: String): Map<String, String>? =
        modelEnvironment?.takeIf { it.first == key }?.second

    /** 右上角会话轨迹面板是否展开。放在会话上：拖动标签页重建编辑器后保持。 */
    var trailExpanded: Boolean = false

    /** 用户按 × 收起的提示（来源 → 提示的 key）。放在会话上：拖动标签页重建编辑器后不再冒出来。只在 EDT 上读写。 */
    internal val dismissedNotices: MutableMap<NoticeSource, String> = java.util.EnumMap(NoticeSource::class.java)

    init {
        // 一个会话只对应一个编辑器：终端组件只有一份，分屏出的第二个编辑器会把它挪走，
        // 让原分屏变空白；关掉任一分屏又会被当成关闭标签而结束会话。平台的分屏动作、
        // 「在右侧分屏打开」、在另一窗口再打开同一文件都认这个标记（工具窗口标签页同样这么做）。
        // 拖到边缘是移动而非复制，原编辑器带 CLOSING_TO_REOPEN 销毁，不受影响；
        // 标签右键的 Split and Move 不认这个标记，由 SessionSplitMoveBlocker 对会话隐藏。
        putUserData(FileEditorManagerKeys.FORBID_TAB_SPLIT, true)
    }

    val displayName: String
        get() = "${agentType.cli}: $tabTitle"

    override fun getFileType(): FileType = AgentTerminalFileType

    override fun isWritable(): Boolean = false
}

object AgentTerminalFileType : FakeFileType() {
    override fun getName(): String = "imuxTerminal"

    override fun getDescription(): String = "imux terminal session"

    override fun isMyFileType(file: VirtualFile): Boolean = file is AgentTerminalVirtualFile
}
