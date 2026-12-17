package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.launch.AgentLaunchFormat
import com.github.izerui.imux.turn.TurnEventsListener
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer

/**
 * 启动注入有哪一项不能用了（多半是智能体升级改了内部写法）时，在这个会话的终端顶部挂一条提示，说清是哪几项、会话照常运行。
 *
 * 注入的结果由注入脚本写进状态文件：装的时候没装上、用的时候出了错都会记成没生效（见 `src/main/freehand/imux_wrap.py`）。
 * 打开标签时看一次，之后每轮结束或停下等确认时再看；全部生效时不挂。用户按 × 收起后，同样这几项不再出来，
 * 又有新的一项没生效时重新出来（提示的 key 是没生效的那几项）。没有启动注入的智能体
 * （[AgentLaunchFormat.injectionStatus] 为 null）什么也不挂。
 */
internal class InjectionNotice(
    private val project: Project,
    private val file: AgentTerminalVirtualFile,
    private val sink: NoticeSink,
    parent: Disposable,
) {
    @Volatile
    private var disposed = false

    init {
        Disposer.register(parent) { disposed = true }
        project.messageBus.connect(parent).subscribe(
            TurnEventsListener.TOPIC,
            object : TurnEventsListener {
                override fun turnCompleted(sessionId: String) {
                    if (sessionId == file.sessionKey) refresh()
                }

                override fun turnWaiting(sessionId: String, reason: String?) {
                    if (sessionId == file.sessionKey) refresh()
                }
            },
        )
        refresh()
    }

    private fun refresh() {
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            if (disposed) return@executeOnPooledThread
            val failed = runCatching { AgentLaunchFormat.forAgent(file.agentType).injectionStatus(file.tabId)?.failed }
                .getOrNull().orEmpty()
            val notice = injectionNotice(file.agentType.displayName, failed)
            app.invokeLater({ if (!disposed && !project.isDisposed) sink.persistent(notice) }, ModalityState.any())
        }
    }
}

/** 没生效的项（注入脚本里的名字）→ 顶部提示；全部生效为 null。 */
internal fun injectionNotice(agentName: String, failed: List<String>): Notice? {
    if (failed.isEmpty()) return null
    val steps = failed.distinct()
    return Notice(
        key = "injection:" + steps.sorted().joinToString(","),
        tone = NoticeTone.WARNING,
        text = ImuxBundle.message(
            "injection.failed.content", agentName,
            steps.joinToString(ImuxBundle.message("injection.failed.separator")) { ImuxBundle.message("session.info.injection.step.$it") },
        ),
        icon = AllIcons.General.Warning,
    )
}
