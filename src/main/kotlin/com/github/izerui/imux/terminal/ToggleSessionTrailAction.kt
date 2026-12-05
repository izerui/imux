package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.overview.ProgressOverviewService
import com.github.izerui.imux.overview.TrailState
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.terminal.frontend.view.TerminalView

/** 切换当前标签页轨迹面板的展开状态，不触发生成。默认不绑定快捷键，用户可在 Keymap 中自行设置。 */
class ToggleSessionTrailAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.text = ImuxBundle.message("action.overview.toggle.text")
        event.presentation.description = ImuxBundle.message("action.overview.toggle.description")
        val file = trailSessionFile(event)
        val project = event.project
        event.presentation.isVisible = file != null
        if (file == null || project == null) {
            event.presentation.isEnabled = false
            return
        }
        event.presentation.isEnabled = trailToggleAllowed(file.trailExpanded, trailStateOf(project, file))
    }

    override fun actionPerformed(event: AnActionEvent) {
        val file = trailSessionFile(event) ?: return
        val project = event.project ?: return
        if (!trailToggleAllowed(file.trailExpanded, trailStateOf(project, file))) return
        file.trailExpanded = !file.trailExpanded
        ProgressOverviewService.getInstance(project).trailStore.notifyChanged(file.sessionKey)
    }
}

/**
 * 快捷键能不能切换轨迹面板：与右上角按钮一致，轨迹还不可用（会话尚未落盘）时不能展开；
 * 已经展开的总能收起，免得卡片收不回去。
 */
internal fun trailToggleAllowed(
    expanded: Boolean,
    state: TrailState,
): Boolean = expanded || state !is TrailState.Unavailable

private fun trailStateOf(
    project: com.intellij.openapi.project.Project,
    file: AgentTerminalVirtualFile,
): TrailState = ProgressOverviewService.getInstance(project).trailStore.state(file.sessionKey)

private fun trailSessionFile(event: AnActionEvent): AgentTerminalVirtualFile? {
    val project = event.project ?: return null
    event.getData(TerminalView.DATA_KEY)?.let { return TerminalHost.getInstance(project).fileFor(it) }
    // 快捷键在面板卡片上触发时，焦点不在终端里，从当前编辑器取会话
    return event.getData(com.intellij.openapi.actionSystem.CommonDataKeys.VIRTUAL_FILE) as? AgentTerminalVirtualFile
}
