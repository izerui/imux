package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.voice.VoiceDictationController
import com.github.izerui.imux.voice.VoiceDictationService
import com.github.izerui.imux.voice.VoiceSettings
import com.github.izerui.imux.voice.VoiceState
import com.github.izerui.imux.voice.VoiceTarget
import com.github.izerui.imux.voice.ContinuousDictationMenuResult
import com.github.izerui.imux.voice.changeContinuousDictationFromMenu
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.ui.LayeredIcon
import com.intellij.util.IconUtil
import com.intellij.util.ui.EmptyIcon
import javax.swing.Icon

/** 共用全局模式；从右键开启时同时启动所点会话的听写，关闭模式不立即中断录音。 */
class ContinuousDictationAction(
    private val tabId: String? = null,
    private val fromSessionList: Boolean = false,
) : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun actionPerformed(event: AnActionEvent) {
        val result = changeContinuousDictationFromMenu(
            settings = VoiceSettings.getInstance(),
            target = { targetOf(event) },
            state = { VoiceDictationService.getInstance().state },
            startRecording = { VoiceDictationController.getInstance().start(it) },
        )
        val project = event.project ?: return
        when (result) {
            ContinuousDictationMenuResult.FEATURE_DISABLED ->
                notify(project, ImuxBundle.message("voice.continuous.disabled"), openSettings = true)
            ContinuousDictationMenuResult.NO_SESSION ->
                notify(project, ImuxBundle.message("voice.continuous.no.session"))
            else -> Unit
        }
    }

    override fun update(event: AnActionEvent) {
        // 用图标上的对号表示模式，避免 ToggleAction 在菜单里清图标或加选中底框。
        event.presentation.icon = if (VoiceSettings.getInstance().state.stopAfterSend) offIcon else onIcon
        event.presentation.text = ImuxBundle.message("voice.settings.continuous")
        event.presentation.description = ImuxBundle.message("voice.continuous.menu.description")
        event.presentation.isVisible = event.project != null && (fromSessionList || targetOf(event) != null)
        event.presentation.isEnabled = event.presentation.isVisible &&
            VoiceDictationService.getInstance().state != VoiceState.STOPPING
    }

    private fun targetOf(event: AnActionEvent): VoiceTarget? {
        val project = event.project ?: return null
        val host = TerminalHost.getInstance(project)
        // 菜单打开期间 pending 或 /clear 可能重绑；tabId 不变，点击时再取当前会话 key。
        // 列表行已关闭时不能回退到编辑器里另一个会话。
        val view = if (fromSessionList) {
            val key = tabId?.let { host.openTabsByTabId()[it] } ?: return null
            host.terminalViewOf(key)
        } else {
            event.getData(TerminalView.DATA_KEY)
        }
        val file = view?.let(host::fileFor) ?: return null
        return VoiceTarget(project, file)
    }

    private fun notify(project: Project, message: String, openSettings: Boolean = false) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("imux.voice")
            .createNotification(ImuxBundle.message("voice.notification.title"), message, NotificationType.INFORMATION)
        if (openSettings) {
            notification.addAction(NotificationAction.createSimpleExpiring(ImuxBundle.message("voice.settings.displayName")) {
                // 按 plugin.xml 里登记的页面 id 打开，听写不必认识设置页的类（设置页在上层，见 PackageLayeringSourceTest）
                ShowSettingsUtil.getInstance().showSettingsDialog(
                    project,
                    java.util.function.Predicate { (it as? com.intellij.openapi.options.SearchableConfigurable)?.id == VOICE_SETTINGS_ID },
                    null as java.util.function.Consumer<com.intellij.openapi.options.Configurable>?,
                )
            })
        }
        notification.notify(project)
    }

    private companion object {
        /** plugin.xml 里语音听写设置页的 id。 */
        const val VOICE_SETTINGS_ID = "com.github.izerui.imux.settings.voice"
        val offIcon: Icon by lazy { modeIcon(false) }
        val onIcon: Icon by lazy { modeIcon(true) }

        fun modeIcon(enabled: Boolean): Icon = LayeredIcon(if (enabled) 3 else 2).apply {
            // 与其它菜单图标统一为 16×16；对号不能把图标列和文字向右撑开。
            setIcon(EmptyIcon.create(16), 0)
            setIcon(IconUtil.scale(AllIcons.CodeWithMe.CwmMicOn, null, 0.875f), 1)
            if (enabled) setIcon(IconUtil.scale(AllIcons.General.GreenCheckmark, null, 0.5f), 2, 8, 8)
        }
    }
}
