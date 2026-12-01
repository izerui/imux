package com.github.izerui.imux.speech.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.speech.SpeechService
import com.github.izerui.imux.speech.SpeechSettings
import com.github.izerui.imux.speech.SpeechTarget
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project

/**
 * 会话面板右键菜单里的朗读开关。只对开着标签的会话出现：朗读读的是正在进行的会话，
 * 没开标签的历史会话没有新内容可念。总开关关着时只给正在朗读的会话留「停止朗读」。
 */
fun speechToggleAction(
    project: Project,
    sessionId: String,
): AnAction? {
    val host = TerminalHost.getInstance(project)
    val tabId = host.openTabsByTabId().entries.firstOrNull { it.value == sessionId }?.key ?: return null
    val agentType: AgentType = host.agentTypeOfTab(tabId) ?: return null
    val service = SpeechService.getInstance()
    val on = service.isTarget(project, tabId)
    if (!on && !SpeechSettings.getInstance().state.enabled) return null
    return object : DumbAwareAction(
        ImuxBundle.message(if (on) "speech.action.stop" else "speech.action.start"),
        ImuxBundle.message(if (on) "speech.action.stop" else "speech.action.start.description"),
        if (on) AgentIcons.speakerActive else AgentIcons.speaker,
    ) {
        override fun actionPerformed(e: AnActionEvent) {
            service.toggle(SpeechTarget(project, tabId, agentType))
        }
    }
}
