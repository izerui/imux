package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.BridgeHub
import com.github.izerui.imux.bridge.RobotManager
import com.github.izerui.imux.bridge.channel.ChannelKind
import com.github.izerui.imux.bridge.channel.ConnectionStatus
import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.bridge.robot.RobotRecord
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeAction
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.SessionDecorationsListener
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ToolPill
import com.github.izerui.imux.terminal.ToolState
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ScreenUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.JBUI
import java.awt.Point
import java.awt.Rectangle
import javax.swing.JComponent
import kotlin.coroutines.cancellation.CancellationException

private val LOG = logger<PhoneTool>()

data class PhoneBindingModel(
    val robotId: RobotId,
    val channel: String,
    val robotName: String,
    val problem: String?,
    /** 正在连接：不算问题，顶部给一条蓝色的“正在连接”，不能收起。 */
    val connecting: Boolean = false,
    /**
     * 问题的种类（Failed、Retrying、Kicked…），用作顶部提示的身份。不用 [problem]：它是本地化文字、还带失败原因，
     * 切换语言或重试原因一变就成了“新问题”，用户收起的提示会反复冒出来。
     */
    val problemKind: String? = null,
)

fun phoneBindingModel(
    enabled: Boolean,
    binding: Binding?,
    robot: RobotRecord?,
    status: ConnectionStatus?,
    channel: (ChannelKind) -> String,
    statusText: (ConnectionStatus?) -> String,
): PhoneBindingModel? {
    if (!enabled || binding == null || robot == null) return null
    // 与设置页状态圆点同一判断：黄点即异常；连接中单独算，它会自己好
    val connecting = status == ConnectionStatus.Connecting
    val problem = if (!connecting && needsAttention(status)) statusText(status) else null
    return PhoneBindingModel(
        robot.id,
        channel(robot.kind),
        robot.name,
        problem,
        connecting,
        problem?.let { status?.let { s -> s::class.simpleName } })
}

/** 手机按钮显示什么。开关关着也显示（未连接），点开菜单时再引导去设置里开启。 */
sealed interface PhoneSegmentState {
    data class Unbound(val bridgeEnabled: Boolean) : PhoneSegmentState

    data class Bound(val model: PhoneBindingModel) : PhoneSegmentState
}

fun phoneSegmentState(
    bridgeEnabled: Boolean,
    model: PhoneBindingModel?,
): PhoneSegmentState =
    if (bridgeEnabled && model != null) PhoneSegmentState.Bound(model) else PhoneSegmentState.Unbound(bridgeEnabled)

/** 顶部要显示的手机提示。连上时（含重连成功、换绑）发一次性提示，见 [PhoneTool]。 */
sealed interface PhoneNoticeState {
    data object None : PhoneNoticeState

    data class Connecting(val model: PhoneBindingModel) : PhoneNoticeState

    data class Problem(val model: PhoneBindingModel, val problem: String) : PhoneNoticeState

    data class Online(val model: PhoneBindingModel) : PhoneNoticeState
}

fun phoneNoticeState(state: PhoneSegmentState): PhoneNoticeState {
    val model = (state as? PhoneSegmentState.Bound)?.model ?: return PhoneNoticeState.None
    val problem = model.problem
    return when {
        model.connecting -> PhoneNoticeState.Connecting(model)
        problem != null -> PhoneNoticeState.Problem(model, problem)
        else -> PhoneNoticeState.Online(model)
    }
}

/**
 * 终端右上角浮动图标组里的手机按钮：在线时显示机器人名（绿），连接中转圈显示「连接中」（蓝），出问题显示「连接异常」（黄），
 * 说明、换绑、重连、断开都在点开的菜单里。未连接时点开就是可选的机器人；通讯桥接开关关着时，菜单引导去设置里开启。
 *
 * 断线这类要处理的事在终端顶部发常驻提示（带「重连」「换绑」）；连上时不提示，手机按钮变绿并显示机器人名就说明了。
 */
class PhoneTool(
    private val project: Project,
    private val file: AgentTerminalVirtualFile,
    parent: Disposable,
    private val notices: NoticeSink,
) : SessionTool {

    init {
        val listener =
            SessionDecorationsListener {
                try {
                    refresh()
                } catch (e: Throwable) {
                    if (e is CancellationException || e is ControlFlowException || e is VirtualMachineError) throw e
                    LOG.warn("手机提示刷新出错，已忽略", e)
                }
            }
        ApplicationManager.getApplication().messageBus.connect(parent)
            .subscribe(SessionDecorationsListener.TOPIC, listener)
        ImuxSettings.getInstance().addLanguageListener(parent) { listener.decorationsChanged() }
        refresh()
    }

    override fun state(): ToolState {
        val title = ImuxBundle.message("bridge.tool.title")
        // 没连上和已连上时都附上一句：会话能把图片、视频、文件发到手机，用户多半不知道
        val mediaHint = ImuxBundle.message("bridge.tool.media.hint")
        return when (val notice = phoneNoticeState(segment())) {
            PhoneNoticeState.None -> ToolState(AgentIcons.phone, title, ImuxBundle.message("bridge.tool.unbound") + " · " + mediaHint)
            is PhoneNoticeState.Connecting ->
                ToolState(
                    // 手机图标自己的动画（信号一格一格跳），不换成通用转圈
                    AgentIcons.phoneBusy, title,
                    ImuxBundle.message("bridge.notice.connecting", robotLabel(notice.model)),
                    label = ImuxBundle.message("bridge.tool.connecting"),
                    tone = NoticeTone.INFO,
                )

            is PhoneNoticeState.Problem ->
                ToolState(
                    AgentIcons.tinted(AgentIcons.phone, NoticeTone.WARNING), title,
                    robotLabel(notice.model) + " · " + notice.problem,
                    label = ImuxBundle.message("bridge.tool.problem"),
                    tone = NoticeTone.WARNING,
                )

            is PhoneNoticeState.Online ->
                ToolState(
                    AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS), title,
                    ImuxBundle.message("bridge.banner.connected", notice.model.channel, notice.model.robotName) + " · " + mediaHint,
                    label = "${notice.model.channel} · ${notice.model.robotName}",
                    tone = NoticeTone.SUCCESS,
                )
        }
    }

    override fun perform(anchor: JComponent) {
        // 已连接、未连接打开的是同一个弹窗，内容由弹窗按当前绑定自己取
        showPanel(anchor)
    }

    private fun segment(): PhoneSegmentState {
        val binding = BridgeHub.getInstance().bindings.bindingForTab(file.tabId)
        val manager = RobotManager.getInstance()
        val robot = binding?.let { manager.robot(it.robotId) }
        val model = phoneBindingModel(
            true,
            binding,
            robot,
            robot?.let { manager.statusOf(it.id) },
            ::shortChannelLabel
        ) { statusLabel(it, paired = true) }
        return phoneSegmentState(true, model)
    }

    private fun refresh() {
        val current = phoneNoticeState(segment())
        notices.persistent(
            when (current) {
                is PhoneNoticeState.Connecting ->
                    Notice(
                        key = "phone:connecting",
                        tone = NoticeTone.INFO,
                        text = ImuxBundle.message("bridge.notice.connecting", robotLabel(current.model)),
                        icon = AgentIcons.phoneBusy,
                        closable = false,
                    )

                is PhoneNoticeState.Problem ->
                    Notice(
                        key = "phone:problem:${current.model.robotId.value}:${current.model.problemKind}",
                        tone = NoticeTone.WARNING,
                        text = ImuxBundle.message("bridge.notice.problem", robotLabel(current.model), current.problem),
                        actions = buildList {
                            // 收发受阻（SendFailing）重连解决不了，不提供重新连接
                            if (current.model.problemKind != ConnectionStatus.SendFailing::class.simpleName) {
                                add(NoticeAction(ImuxBundle.message("bridge.settings.reconnect")) {
                                    RobotManager.getInstance().reconnect(current.model.robotId)
                                })
                            }
                            // 提示上的「换绑」打开同一个弹窗，机器人列表就在连接卡下面
                            add(NoticeAction(ImuxBundle.message("bridge.banner.rebind")) { anchor ->
                                showPanel(anchor)
                            })
                        },
                    )

                else -> null
            },
        )
    }

    private fun robotLabel(model: PhoneBindingModel): String =
        ImuxBundle.message("bridge.banner.robot", model.channel, model.robotName)

    /**
     * 内容刷新后按新内容重新算大小，并保持右上角不动（打开时是右对齐在手机按钮下方的）；
     * 变高或变宽后若超出屏幕，挪回屏幕内。
     */
    private fun refit(popup: JBPopup) {
        // 还没真正显示出来时取不到屏幕位置，跳过；下一次变化再对齐。
        if (!popup.content.isShowing) return
        val before = popup.locationOnScreen
        val oldWidth = popup.size.width
        popup.pack(true, true)
        val size = popup.size
        val bounds = Rectangle(before.x + oldWidth - size.width, before.y, size.width, size.height)
        ScreenUtil.moveRectangleToFitTheScreen(bounds)
        popup.setLocation(bounds.location)
    }

    /**
     * 三个入口共用一个弹窗：已连接、未连接时点手机按钮，以及顶部异常提示上的「换绑」。
     *
     * 开着期间订阅装饰变化：机器人、连接状态、绑定一变就按当前情况重取内容（见 [PhoneMenuHost]），
     * 卡片不会停在打开那一刻。「重新连接」「断开」执行时现查这个会话此刻连着的机器人，
     * 不用打开时记下的那个：弹窗开着时机器人被改连到别的会话，再点断开也不会断掉那个会话。
     * 点了任何一项先关弹窗，再把操作排进 IDE 事件队列（换绑可能弹确认框）。
     */
    private fun showPanel(anchor: JComponent) {
        fun load() = phoneMenuContent(
            (segment() as? PhoneSegmentState.Bound)?.model,
            phoneMenuFor(file.tabId),
            onlineText = ImuxBundle.message("bridge.robot.status.online"),
            connectingText = ImuxBundle.message("bridge.robot.status.connecting"),
        )
        fun boundRobot(): RobotId? = BridgeHub.getInstance().bindings.bindingForTab(file.tabId)?.robotId
        lateinit var popup: JBPopup
        val lifetime = Disposer.newDisposable()
        // 先关弹窗，再把操作排进 IDE 事件队列：等弹窗收干净再弹确认框或设置页，且执行时带着 IDE 要求的读写环境，
        // 与原来从原生菜单项执行时一致。
        fun then(action: () -> Unit) {
            popup.cancel()
            ApplicationManager.getApplication().invokeLater({ if (!project.isDisposed) action() }, ModalityState.nonModal())
        }
        val handler = object : PhoneMenuHandler {
            override fun bind(robotId: RobotId) = then { PhoneOperations.bind(project, file, robotId) }
            override fun reconnect() = then { boundRobot()?.let { RobotManager.getInstance().reconnect(it) } }
            override fun disconnect() = then { boundRobot()?.let { PhoneOperations.disconnect(project, it) } }
            override fun help() = then { PhoneHelpDialog(project, file.agentType, load().card).show() }
            override fun manage() = then { showRobotSettings(project) }
            override fun add() = then { AddRobotDialog(project).show() }
        }
        val host = PhoneMenuHost(::load) { content -> PhoneMenuPanel(content, file.agentType, handler) }
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(host, host.panel.preferredFocus)
            .setRequestFocus(true)
            .createPopup()
        Disposer.register(popup, lifetime)
        // 装饰变化按约定在 EDT 上发布（SessionDecorations.changed()），与 init 里的监听一样直接刷新。
        ApplicationManager.getApplication().messageBus.connect(lifetime)
            .subscribe(SessionDecorationsListener.TOPIC, SessionDecorationsListener {
                if (!popup.isDisposed && host.refresh()) refit(popup)
            })
        // Tool pills are direct children of the strip. Notice actions have their
        // own anchor and should keep their popup next to the notice.
        val strip = (anchor as? ToolPill)?.parent as? JComponent
        if (strip == null) {
            popup.showUnderneathOf(anchor)
        } else {
            popup.show(RelativePoint(strip, Point(
                strip.width - host.preferredSize.width,
                strip.height + JBUI.scale(4),
            )))
        }
    }
}
