package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.session.MAX_SESSION_TAGS
import com.github.izerui.imux.session.SessionMetadata
import com.github.izerui.imux.session.SessionUpdate
import com.github.izerui.imux.session.normalizeTags
import com.github.izerui.imux.terminal.SessionDecorations
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidator
import com.intellij.openapi.ui.Messages
import com.intellij.terminal.frontend.view.TerminalView

class EditSessionTagsAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.text = ImuxBundle.message("action.session.tags")
        event.presentation.isEnabledAndVisible = key(event) != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        editSessionTags(project, key(event) ?: return)
    }

    private fun key(event: AnActionEvent): String? {
        val project = event.project ?: return null
        val view = event.getData(TerminalView.DATA_KEY) ?: return null
        return TerminalHost.getInstance(project).sessionKeyFor(view)
    }
}

internal fun editSessionTags(project: Project, key: String) {
    val store = SessionMetadata.getInstance(project)
    val host = TerminalHost.getInstance(project)
    val pending = if (key.startsWith("pending-")) host.openTerminalFiles().firstOrNull { it.sessionKey == key } ?: return else null
    fun parse(text: String) = normalizeTags(text.split(',', '，').filter(String::isNotBlank))
    val text = Messages.showInputDialog(
        project, ImuxBundle.message("session.tags.prompt", MAX_SESSION_TAGS), ImuxBundle.message("action.session.tags"),
        null, store[pending?.tagKey ?: key].joinToString(", "),
        object : InputValidator {
            override fun checkInput(inputString: String) = parse(inputString) != null
            override fun canClose(inputString: String) = checkInput(inputString)
        },
    ) ?: return
    if (project.isDisposed || (pending != null && pending !in host.openTerminalFiles())) return
    store.update(pending?.tagKey ?: key, SessionUpdate(tags = parse(text) ?: return))
    SessionDecorations.changed()
}
