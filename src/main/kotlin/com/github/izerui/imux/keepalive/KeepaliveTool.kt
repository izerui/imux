package com.github.izerui.imux.keepalive

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.PairMessages
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.pluginMessages
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ToolState
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.ide.DataManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JComponent

/** 保温按钮下拉里的一项。 */
internal sealed interface KeepaliveMenuItem {
    data class Start(val duration: Duration) : KeepaliveMenuItem
    data class Extend(val duration: Duration) : KeepaliveMenuItem
    data object Off : KeepaliveMenuItem
}

/** 下拉的内容：关着时列当前档位的时长；保温中只列比剩余更长的「延长到 …」，再加「关闭保温」；不能开时没有选项。 */
internal fun keepaliveMenuItems(view: KeepaliveView, tier: KeepaliveTier?, now: Instant): List<KeepaliveMenuItem> {
    val options = tier?.let(::keepaliveOptions).orEmpty()
    return when (view) {
        is KeepaliveView.Blocked -> emptyList()
        is KeepaliveView.Off -> options.map { KeepaliveMenuItem.Start(it) }
        is KeepaliveView.On -> {
            val left = Duration.between(now, view.until)
            options.filter { it > left }.map { KeepaliveMenuItem.Extend(it) } + KeepaliveMenuItem.Off
        }
    }
}

/** 按钮此刻的样子（方案第 4.1 节）：保温中绿色写剩余时间；关着只有图标；不能开置灰写原因。 */
internal fun keepaliveToolState(view: KeepaliveView, now: Instant, zone: ZoneId = ZoneId.systemDefault(), message: PairMessages = pluginMessages): ToolState {
    val title = message("keepalive.tool.title", emptyList())
    return when (view) {
        is KeepaliveView.On -> ToolState(
            AgentIcons.tinted(AllIcons.General.RefreshAuto, NoticeTone.SUCCESS),
            title,
            keepaliveStatusLine(view, zone, message).orEmpty(),
            label = message("keepalive.tool.remaining", listOf(remainingText(Duration.between(now, view.until)))),
            tone = NoticeTone.SUCCESS,
            selected = true,
        )
        is KeepaliveView.Blocked -> {
            val (key, args) = hintKey(view.block)
            val stopped = view.stopReason?.let { stoppedLine(it, message) }
            ToolState(AllIcons.General.RefreshAuto, title, listOfNotNull(message(key, args), stopped).joinToString("\n"), enabled = false)
        }
        is KeepaliveView.Off -> ToolState(
            AllIcons.General.RefreshAuto,
            title,
            keepaliveStatusLine(view, zone, message) ?: message("keepalive.description", emptyList()),
        )
    }
}

private fun hintKey(block: KeepaliveBlock): Pair<String, List<Any>> = when (block) {
    KeepaliveBlock.NotRunning -> "keepalive.hint.notRunning" to emptyList()
    is KeepaliveBlock.OtherWarmer -> "keepalive.hint.otherWarmer" to listOf(block.name)
    KeepaliveBlock.NotLoaded -> "keepalive.hint.notLoaded" to emptyList()
    KeepaliveBlock.IdleCompaction -> "keepalive.hint.idleCompaction" to emptyList()
    KeepaliveBlock.NoCache -> "keepalive.hint.noCache" to emptyList()
}

private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

private fun stoppedLine(reason: String, message: PairMessages): String =
    message("keepalive.status.stopped", listOf(message("keepalive.reason.$reason", emptyList())))

/**
 * 一句状态：保温中「保温中，至 18:30」（自动开的写「自动保温中，至 18:30」）；停止过「保温已停止：原因」；
 * 手动关过「这个会话已手动关闭，不再自动保温」；别的情况 null。小表悬停说明也用它。
 */
internal fun keepaliveStatusLine(view: KeepaliveView, zone: ZoneId, message: PairMessages = pluginMessages): String? = when (view) {
    is KeepaliveView.On -> message(if (view.auto) "keepalive.status.auto" else "keepalive.status.on", listOf(LocalTime.ofInstant(view.until, zone).format(CLOCK)))
    is KeepaliveView.Off -> view.stopReason?.let { stoppedLine(it, message) } ?: message("keepalive.status.closedByUser", emptyList()).takeIf { view.closedByUser }
    is KeepaliveView.Blocked -> view.stopReason?.let { stoppedLine(it, message) }
}

/** 剩余时间：不到一小时写「28:10」，一小时以上写「2:03:04」。 */
private fun remainingText(left: Duration): String {
    val seconds = left.seconds.coerceAtLeast(0)
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** 下拉里时长的写法：15 分钟、1 小时。 */
internal fun durationText(duration: Duration): String =
    if (duration.toMinutes() < 60) ImuxBundle.message("keepalive.duration.minutes", duration.toMinutes())
    else ImuxBundle.message("keepalive.duration.hours", duration.toHours())

/**
 * 图标组里的保温按钮（只有 Claude 标签有）。[view]、[tier] 由编辑器每次刷新时现取（按标签 id）；选了时长调 [enable]，关闭调 [disable]。
 */
internal class KeepaliveTool(
    private val view: () -> KeepaliveView,
    private val tier: () -> KeepaliveTier?,
    private val enable: (Duration) -> Unit,
    private val disable: () -> Unit,
) : SessionTool {
    override fun state(): ToolState = keepaliveToolState(view(), Instant.now())

    override fun perform(anchor: JComponent) {
        val items = keepaliveMenuItems(view(), tier(), Instant.now())
        if (items.isEmpty()) return
        val group = DefaultActionGroup()
        group.add(Separator.create(ImuxBundle.message("keepalive.description")))
        for (item in items) {
            val text = when (item) {
                is KeepaliveMenuItem.Start -> ImuxBundle.message("keepalive.menu.start", durationText(item.duration))
                is KeepaliveMenuItem.Extend -> ImuxBundle.message("keepalive.menu.extend", durationText(item.duration))
                KeepaliveMenuItem.Off -> ImuxBundle.message("keepalive.menu.off")
            }
            if (item == KeepaliveMenuItem.Off) group.addSeparator()
            group.add(object : DumbAwareAction(text) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT

                override fun actionPerformed(e: AnActionEvent) = when (item) {
                    is KeepaliveMenuItem.Start -> enable(item.duration)
                    is KeepaliveMenuItem.Extend -> enable(item.duration)
                    KeepaliveMenuItem.Off -> disable()
                }
            })
        }
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
            .showUnderneathOf(anchor)
    }
}

