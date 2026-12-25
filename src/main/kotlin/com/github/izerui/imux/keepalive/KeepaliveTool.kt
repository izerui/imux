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
import com.intellij.openapi.actionSystem.Toggleable
import com.intellij.ide.DataManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.JComponent

/** 保温按钮下拉里的一项。 */
internal sealed interface KeepaliveMenuItem {
    /** 选这个保温时长；[checked] 是这个会话当前的时长（保温中的，或暂停后会恢复的）。 */
    data class Choose(val span: Duration, val checked: Boolean) : KeepaliveMenuItem
    data object Off : KeepaliveMenuItem
}

/**
 * 下拉的内容：列比当前缓存档位更长的时长（[keepaliveOptions]；第一轮还没读到档位时按 5 分钟档列），当前时长打勾；
 * 只要这个会话有保温时长（保温中，或等下一轮结束开始、闲置暂停后等着恢复），末尾就有「关闭保温」，不必等它开起来才能关；
 * 不能选时没有选项。选任何一项都是「从现在起保温这么久，之后每轮顺延」，没有单独的「延长」。
 */
internal fun keepaliveMenuItems(view: KeepaliveView, tier: KeepaliveTier?): List<KeepaliveMenuItem> {
    val options = keepaliveOptions(tier ?: KeepaliveTier.FIVE_MINUTES)
    val current = when (view) {
        is KeepaliveView.Blocked -> return emptyList()
        is KeepaliveView.On -> view.span
        is KeepaliveView.Off -> view.resumeSpan
    }
    val choices = options.map { KeepaliveMenuItem.Choose(it, checked = it == current) }
    // 保温中都能关，包括只在任务进行中续、没有时长的（1 小时档）。
    return if (current != null || view is KeepaliveView.On) choices + KeepaliveMenuItem.Off else choices
}

/**
 * 按钮此刻的样子（方案第 4.1 节）：保温中（缓存有效）绿色写剩余时间；选了时长而缓存暂时不能续时写时长、不着色；没有时长只有图标；不能开置灰写原因。
 * [texts] 是这家点名的两句（说明、续问器没报到），见 [KeepaliveFormat.texts]。
 */
internal fun keepaliveToolState(
    view: KeepaliveView,
    now: Instant,
    texts: KeepaliveTexts,
    zone: ZoneId = ZoneId.systemDefault(),
    message: PairMessages = pluginMessages,
): ToolState {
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
            val (key, args) = hintKey(view.block, texts)
            val stopped = view.stopReason?.let { stoppedLine(it, message) }
            ToolState(AllIcons.General.RefreshAuto, title, listOfNotNull(message(key, args), stopped).joinToString("\n"), enabled = false)
        }
        // 选了时长、缓存暂时不能续（停下、闲置到点暂停）：没有倒计时，写出选的时长，看得出选了什么。
        is KeepaliveView.Off -> ToolState(
            AllIcons.General.RefreshAuto,
            title,
            keepaliveStatusLine(view, zone, message) ?: message(texts.description, emptyList()),
            // 上下文不到设置里的起步值：选了时长也不续，按钮上直接写明，免得看着「保温 30 分钟」以为保温失效（重启后的说法优先，与悬停说明一致）。
            // 没有可续的缓存（新会话还没发过消息、已过期）时只有图标：写着「保温 30 分钟」像是在保温；悬停说明仍写下一次请求后开始。
            // 重启后旧缓存还活着（carriedUntil）的照常写选的时长。
            label = view.resumeSpan?.takeUnless { view.noCache && view.carriedUntil == null }?.let {
                if (view.smallBelow != null && view.carriedUntil == null) message("keepalive.tool.small", listOf(view.smallBelow / 1000))
                else message("keepalive.menu.start", listOf(spanText(it, message)))
            },
        )
    }
}

private fun hintKey(block: KeepaliveBlock, texts: KeepaliveTexts): Pair<String, List<Any>> = when (block) {
    KeepaliveBlock.NotRunning -> "keepalive.hint.notRunning" to emptyList()
    is KeepaliveBlock.OtherWarmer -> "keepalive.hint.otherWarmer" to listOf(block.name)
    KeepaliveBlock.NotLoaded -> texts.notLoaded to emptyList()
    KeepaliveBlock.Unsupported -> "keepalive.hint.unsupported" to emptyList()
    KeepaliveBlock.IdleCompaction -> "keepalive.hint.idleCompaction" to emptyList()
    KeepaliveBlock.NoCache -> "keepalive.hint.noCache" to emptyList()
    // 暂时的原因按关着显示（见 keepaliveView），走不到这里；列全是为了 when 穷举。
    KeepaliveBlock.Small -> "keepalive.hint.noCache" to emptyList()
}

private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** 「上次续缓存：18:04」：这份缓存最近一次续的发出时刻；没续过为 null。 */
private fun lastWarmLine(at: java.time.Instant?, zone: ZoneId, message: PairMessages): String? =
    at?.let { message("keepalive.status.lastWarm", listOf(LocalTime.ofInstant(it, zone).format(CLOCK))) }

private fun stoppedLine(reason: String, message: PairMessages): String =
    message("keepalive.status.stopped", listOf(message("keepalive.reason.$reason", emptyList())))

/**
 * 状态说明：保温中「每轮结束后保温 30 分钟，至 18:30」，续过时下一行「上次续缓存：18:04」（关着时也写在最后一行）；关着时依次写停止原因「保温已停止：原因」、手动关过「这个会话已手动关闭，
 * 不再自动保温」、有保温时长时「每轮结束后保温 30 分钟，下一轮结束后开始」（各占一行）；都没有时 null。小表悬停说明也用它。
 */
internal fun keepaliveStatusLine(view: KeepaliveView, zone: ZoneId, message: PairMessages = pluginMessages): String? = when (view) {
    is KeepaliveView.On -> listOfNotNull(
        view.span?.let {
            message(
                if (view.compactAtEnd) "keepalive.status.on.compact" else "keepalive.status.on",
                listOf(spanText(it, message), LocalTime.ofInstant(view.until, zone).format(CLOCK)),
            )
        } ?: message("keepalive.status.working", listOf(LocalTime.ofInstant(view.until, zone).format(CLOCK))),
        lastWarmLine(view.lastWarm, zone, message),
    ).joinToString("\n")
    is KeepaliveView.Off -> listOfNotNull(
        view.stopReason?.let { stoppedLine(it, message) },
        message("keepalive.status.closedByUser", emptyList()).takeIf { view.closedByUser },
        // 上下文不够时不写「下一轮结束后开始」：那一轮结束时仍可能不够。
        view.resumeSpan?.let {
            // 重启后还没发消息：选了时长也续不了重启前的缓存，写明它几点过期、要先发一条消息。
            if (view.carriedUntil != null) message("keepalive.status.restarted", listOf(spanText(it, message), LocalTime.ofInstant(view.carriedUntil, zone).format(CLOCK)))
            else if (view.smallBelow != null) message("keepalive.status.small", listOf(spanText(it, message), view.smallBelow / 1000))
            else message("keepalive.status.waiting", listOf(spanText(it, message)))
        },
        lastWarmLine(view.lastWarm, zone, message),
    ).joinToString("\n").ifEmpty { null }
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
internal fun durationText(duration: Duration): String = spanText(duration, pluginMessages)

private fun spanText(duration: Duration, message: PairMessages): String =
    if (duration.toMinutes() < 60) message("keepalive.duration.minutes", listOf(duration.toMinutes()))
    else message("keepalive.duration.hours", listOf(duration.toHours()))

/**
 * 下拉里的菜单项，和结对编程的下拉一样：点完就关弹窗，选了什么由按钮显示（缓存有效时写倒计时，暂时不能续时写时长）。
 * 时长项是普通动作，另外实现 [Toggleable] 并在模板外观上标好选中，菜单照原来的样子画平台自带的勾。不用开关式动作：
 * 它在平台默认设置下点完不关弹窗（`ToggleAction` 把模板的 `keepPopupOnPerform` 设为 `IfPreferred`），
 * 而这里的勾是建弹窗时定下的，弹窗不关就会勾在旧时长上，让人以为没选上再点一次（每点一次都从现在起重新计时）。
 * 改这个默认值要用 `KeepPopupOnPerform`，它在 262 是实验性 API，所以绕开开关式动作，而不是改它的默认值。
 */
internal fun keepaliveMenuActions(items: List<KeepaliveMenuItem>, enable: (Duration) -> Unit, disable: () -> Unit): List<AnAction> = buildList {
    for (item in items) {
        when (item) {
            // 打勾的是这个会话当前的保温时长；选任何一项都从现在起按它保温，之后每轮顺延。
            is KeepaliveMenuItem.Choose -> add(object : DumbAwareAction(ImuxBundle.message("keepalive.menu.start", durationText(item.span))), Toggleable {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT

                init {
                    // 弹窗每次展示都从模板复制外观，勾写在模板上即可；动作建一次只用于这一次弹窗。
                    Toggleable.setSelected(templatePresentation, item.checked)
                }

                override fun actionPerformed(e: AnActionEvent) = enable(item.span)
            })
            KeepaliveMenuItem.Off -> {
                add(Separator.getInstance())
                add(object : DumbAwareAction(ImuxBundle.message("keepalive.menu.off")) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT

                    override fun actionPerformed(e: AnActionEvent) = disable()
                })
            }
        }
    }
}

/**
 * 图标组里的保温按钮（支持保温的智能体的标签有）。[view]、[tier] 由编辑器每次刷新时现取（按标签 id）；选了时长调 [enable]，关闭调 [disable]；
 * [texts] 是这家点名的两句（见 [KeepaliveFormat.texts]）。
 */
internal class KeepaliveTool(
    private val texts: KeepaliveTexts,
    private val view: () -> KeepaliveView,
    private val tier: () -> KeepaliveTier?,
    private val enable: (Duration) -> Unit,
    private val disable: () -> Unit,
) : SessionTool {
    override fun state(): ToolState = keepaliveToolState(view(), Instant.now(), texts)

    override fun perform(anchor: JComponent) {
        val items = keepaliveMenuItems(view(), tier())
        if (items.isEmpty()) return
        val group = DefaultActionGroup()
        group.add(Separator.create(ImuxBundle.message(texts.description)))
        group.addAll(keepaliveMenuActions(items, enable, disable))
        JBPopupFactory.getInstance()
            .createActionGroupPopup(null, group, DataManager.getInstance().getDataContext(anchor), JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
            .showUnderneathOf(anchor)
    }
}

