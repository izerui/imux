package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.BridgeHub
import com.github.izerui.imux.bridge.RobotManager
import com.github.izerui.imux.bridge.terminal.bindingSessionAvailable
import com.github.izerui.imux.terminal.SessionDecorationsListener
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import java.awt.Component
import java.awt.event.MouseEvent

fun statusBarText(
    enabled: Boolean,
    robotCount: Int,
    boundCount: Int,
    connected: (Int) -> String,
    idle: String,
    attentionCount: Int = 0,
    attentionText: String = "",
): String =
    when {
        !enabled || robotCount == 0 -> ""
        // 连着会话的机器人掉线、失败或被接管：先说异常，不能只报“已连接”
        attentionCount > 0 -> attentionText
        boundCount > 0 -> connected(boundCount)
        else -> idle
    }

class PhoneStatusWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = ID

    override fun getDisplayName(): String = ImuxBundle.message("bridge.statusbar.name")

    override fun isAvailable(project: Project): Boolean = true

    override fun createWidget(project: Project): StatusBarWidget = PhoneStatusWidget(project)

    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true

    companion object {
        const val ID = "imux.phoneBridge"
    }
}

private class PhoneStatusWidget(
    private val project: Project,
) : StatusBarWidget, StatusBarWidget.TextPresentation {
    override fun ID(): String = PhoneStatusWidgetFactory.ID

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(SessionDecorationsListener.TOPIC, SessionDecorationsListener { statusBar.updateWidget(ID()) })
    }

    override fun getText(): String {
        val openTabIds = TerminalHost.getInstance(project).openTabsByTabId().keys
        val manager = RobotManager.getInstance()
        // 标签开着但 CLI 已退出的会话离线，不算已连接
        val bound = BridgeHub.getInstance().bindings.snapshot().filter { it.target.tabId in openTabIds && bindingSessionAvailable(it) }
        // 与标签右上角图标组、设置页同一判断
        val attentionCount = bound.count { needsAttention(manager.statusOf(it.robotId)) }
        return statusBarText(
            true,
            manager.robots().size,
            bound.size,
            connected = { ImuxBundle.message("bridge.statusbar.connected", it) },
            idle = ImuxBundle.message("bridge.statusbar.idle"),
            attentionCount = attentionCount,
            attentionText = ImuxBundle.message("bridge.statusbar.problem"),
        )
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getTooltipText(): String = ImuxBundle.message("bridge.statusbar.tooltip")

    override fun getClickConsumer(): Consumer<MouseEvent> =
        Consumer { showRobotSettings(project) }

    override fun dispose() {
    }
}
