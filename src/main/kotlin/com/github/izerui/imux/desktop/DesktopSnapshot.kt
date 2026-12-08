package com.github.izerui.imux.desktop

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.progress.ProgressSnapshot
import com.github.izerui.imux.progress.TurnProgressStore
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir

/** 一个打开着的标签此刻的事实；全部取自插件已有状态，这里不做新的判断。 */
internal data class TabFacts(
    val tabId: String,
    val key: String,
    val agent: AgentType,
    val title: String?,
    val running: Boolean,
    val unread: Boolean,
    val progress: ProgressSnapshot,
)

internal fun sessionViewOf(
    f: TabFacts,
    defaultTitle: (shortKey: String) -> String = { ImuxBundle.message("session.default", it) },
): DesktopSessionView = DesktopSessionView(
    tabId = f.tabId,
    key = f.key,
    agent = f.agent.cli,
    title = f.title?.takeIf { it.isNotBlank() } ?: defaultTitle(f.key.take(8)),
    // running 与 IDE 标签转圈同源（SessionMonitor.runningIds，含后台任务），见设计文档「状态映射」
    state = desktopStateOf(waiting = f.progress.waiting, running = f.running),
    lastTurn = lastTurnWire(f.progress.endReason),
    percent = f.progress.progress?.percent,
    message = f.progress.progress?.message,
    reportedAt = f.progress.reportedAt,
    unread = f.unread,
)

/** 收集一个工程里所有打开着的标签。须在 EDT 调用：标签表与运行集合都只在 EDT 上写。 */
internal fun collectProject(project: Project): DesktopProjectView {
    val host = TerminalHost.getInstance(project)
    val monitor = SessionMonitor.getInstance(project)
    val progress = TurnProgressStore.getInstance(project)
    val running = monitor.runningIds
    val sessions = host.openTabsByTabId().mapNotNull { (tabId, key) ->
        val agent = host.agentTypeOfTab(tabId) ?: return@mapNotNull null
        sessionViewOf(
            TabFacts(
                tabId = tabId,
                key = key,
                agent = agent,
                title = host.tabTitleOf(tabId),
                running = key in running,
                unread = monitor.isUnread(key),
                progress = progress.snapshot(key),
            ),
        )
    }
    return DesktopProjectView(
        id = project.locationHash,
        name = project.name,
        path = project.basePath ?: project.guessProjectDir()?.path,
        sessions = sessions,
    )
}
