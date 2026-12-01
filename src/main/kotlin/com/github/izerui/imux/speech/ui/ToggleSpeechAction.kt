package com.github.izerui.imux.speech.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.speech.SpeechService
import com.github.izerui.imux.speech.SpeechSettings
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.view.TerminalView

/**
 * 终端右键菜单与 Keymap 里的「朗读这个会话 / 停止朗读」，与右上角喇叭走同一个开关。
 *
 * 在终端里按：作用于这个终端的会话。别处按快捷键：作用于当前选中的会话；
 * 没有选中会话、但朗读开着时直接关掉——开了一定关得掉。
 */
class ToggleSpeechAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        val service = SpeechService.getInstance()
        val project = event.project
        val file = project?.let { fileOf(event, it) }
        val on = if (file != null) service.isTarget(project, file.tabId) else service.snapshot.target != null
        event.presentation.icon = if (on) AgentIcons.speakerActive else AgentIcons.speaker
        event.presentation.text = ImuxBundle.message(if (on) "speech.action.stop" else "speech.action.start")
        event.presentation.description = ImuxBundle.message(if (on) "speech.action.stop" else "speech.action.start.description")
        event.presentation.isEnabledAndVisible = on || (file != null && SpeechSettings.getInstance().state.enabled)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val service = SpeechService.getInstance()
        val project = event.project
        val file = project?.let { fileOf(event, it) }
        if (file == null) {
            service.disable()
            return
        }
        service.toggle(speechTargetOf(project, file))
    }

    private fun fileOf(
        event: AnActionEvent,
        project: Project,
    ): AgentTerminalVirtualFile? {
        event.getData(TerminalView.DATA_KEY)?.let { view ->
            return TerminalHost.getInstance(project).fileFor(view)
        }
        return FileEditorManager.getInstance(project).selectedFiles.filterIsInstance<AgentTerminalVirtualFile>().firstOrNull()
    }
}
