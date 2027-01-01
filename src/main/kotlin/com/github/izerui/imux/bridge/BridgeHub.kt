package com.github.izerui.imux.bridge

import com.github.izerui.imux.bridge.channel.ConnectionStatus
import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.control.IdeMobileOperations
import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.BindingRegistry
import com.github.izerui.imux.bridge.core.BridgeRouter
import com.github.izerui.imux.bridge.core.ChannelAdapter
import com.github.izerui.imux.bridge.core.DeliveryResult
import com.github.izerui.imux.bridge.core.InboundSink
import com.github.izerui.imux.bridge.core.OutboundMessage
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.bridge.core.RobotOwner
import com.github.izerui.imux.bridge.robot.RobotStore
import com.github.izerui.imux.bridge.robot.bindingsToSave
import com.github.izerui.imux.bridge.robot.restoredTarget
import com.github.izerui.imux.bridge.terminal.ImuxTerminalSessionPort
import com.github.izerui.imux.bridge.terminal.ProjectAttachmentStore
import com.github.izerui.imux.terminal.SessionDecorations
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 全应用唯一的桥接中枢：绑定表、路由器、已注册的渠道，以及界面刷新信号。
 *
 * 机器人连接与绑定都是全应用一份，多个项目窗口共用，避免同一机器人被重复连接而互踢。
 * 入站消息按机器人分队列处理：同一机器人按到达顺序提交到终端，不同机器人互不阻塞。
 * 绑定表在这里恢复与持久化：表一有改动就落盘，调用方不用各自同步。
 */
@Service(Service.Level.APP)
class BridgeHub(parentScope: CoroutineScope) {
    private val scope = isolatedScope(parentScope, LOG, "桥接任务")
    private val channels = ConcurrentHashMap<RobotId, ChannelAdapter>()
    private val owners = ConcurrentHashMap<RobotId, RobotOwner>()
    val bindings = BindingRegistry()
    val router =
        BridgeRouter(
            bindings,
            owners::get,
            ImuxTerminalSessionPort(),
            channels::get,
            BundleBridgeTexts,
            onDelivery = ::logDelivery,
            reviewDeliveryScope = scope,
            attachmentStore = ProjectAttachmentStore(),
            onWarning = { LOG.warn(it) },
            awaitOnline = { id ->
                revision.first {
                    RobotManager.getInstance().statusOf(id) == ConnectionStatus.Online &&
                        channels.containsKey(id) && owners.containsKey(id)
                }
            },
            sessionLabelOf = SessionTitles::label,
            sessionNameOf = { binding, title -> SessionTitles.label(binding, title) },
        )

    private val _revision = MutableStateFlow(0L)

    /** 机器人、连接状态或绑定任何变化时加一；标签、会话树、提示条、状态栏与设置页据此刷新。 */
    val revision: StateFlow<Long> = _revision

    internal fun mediaChannel(id: RobotId): ChannelAdapter? = channels[id]
    internal fun mediaOwner(id: RobotId): RobotOwner? = owners[id]

    private val control = router.installControl(scope, IdeMobileOperations(bindings)) { ImuxBundle.message(it) }
    private val inbound =
        RobotInboundQueues(scope, onFailure = { LOG.warn("处理入站消息失败", it) }, handle = { router.onInbound(it) })

    /** 渠道收到消息后入队，由路由器校验本人和当前绑定。 */
    val inboundSink = InboundSink { message -> inbound.offer(message) }

    init {
        val store = RobotStore.getInstance()
        store.book().bindings.forEach { saved ->
            restoredTarget(saved)?.let {
                bindings.bind(
                    RobotId(saved.robotId),
                    it
                )
            }
        }
        bindings.onChanged = {
            control.bindingsChanged()
            store.update { it.withBindings(bindingsToSave(bindings.snapshot())) }
            changed()
        }
        scope.launch {
            revision.collect {
                ApplicationManager.getApplication().invokeLater({ SessionDecorations.changed() }, ModalityState.any())
            }
        }
    }

    /** 通知界面刷新。 */
    fun changed() {
        _revision.update { it + 1 }
    }

    /** 由机器人管理在启动连接前登记；[owner] 为 null 表示尚未配对，消息一律忽略。 */
    fun registerRobot(
        adapter: ChannelAdapter,
        owner: RobotOwner?,
    ) {
        connectionLost(adapter.robotId)
        channels[adapter.robotId] = adapter
        if (owner != null) owners[adapter.robotId] = owner else owners.remove(adapter.robotId)
    }

    /**
     * 删除机器人：摘掉渠道与本人，解绑并做与断开相同的清理（[BridgeRouter.onReleased]）——推给这台手机还没答的确认交还电脑，
     * 否则 CLI 一直等一台已经不存在的手机作答；标签的轮次状态也一并清掉。
     * 先摘渠道再清理：机器人都删了，不再给它的手机发「已断开」。
     */
    fun unregisterRobot(robotId: RobotId) {
        connectionLost(robotId)
        channels.remove(robotId)
        owners.remove(robotId)
        releaseDeletedRobot(robotId, bindings) { released -> scope.launch { router.onReleased(released, "") } }
    }

    /** 停止连接时调用：摘除渠道与本人，但保留绑定，重新连接后继续生效。 */
    fun detachRobot(robotId: RobotId) {
        connectionLost(robotId)
        channels.remove(robotId)
        owners.remove(robotId)
    }

    internal fun connectionLost(id: RobotId) = control.connectionLost(id)

    internal fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)

    companion object {
        private val LOG = logger<BridgeHub>()

        fun getInstance(): BridgeHub = ApplicationManager.getApplication().getService(BridgeHub::class.java)
    }
}

/** 删除机器人时解绑；原先确有绑定才交给 [release] 做断开的清理（见 [BridgeHub.unregisterRobot]）。 */
internal fun releaseDeletedRobot(
    robotId: RobotId,
    bindings: BindingRegistry,
    release: (Binding) -> Unit,
) {
    bindings.unbind(robotId)?.let(release)
}

/** 一条出站结果的日志。[warn] 为 false 时记 INFO。 */
internal class DeliveryLog(
    val warn: Boolean,
    val text: String,
)

/**
 * 被拒或结果不明的出站要留痕（例如超过每会话 30 条/分钟被丢弃），成功的不记。
 * 只记机器人 id 与原因，不记正文与对端 id。
 */
internal fun deliveryLog(
    message: OutboundMessage,
    result: DeliveryResult,
): DeliveryLog? =
    when (result) {
        DeliveryResult.Accepted -> null
        is DeliveryResult.Rejected -> DeliveryLog(
            true,
            "出站消息被拒绝：robot=${message.robotId.value} reason=${result.reason}"
        )

        is DeliveryResult.Unknown -> DeliveryLog(true, "出站消息结果不明：robot=${message.robotId.value} reason=${result.reason}")
        is DeliveryResult.RetryRemaining -> DeliveryLog(true, "出站消息部分已发送，剩余文本被限频：robot=${message.robotId.value}")
    }

private val DELIVERY_LOG = logger<BridgeHub>()

private fun logDelivery(
    message: OutboundMessage,
    result: DeliveryResult,
) {
    val log = deliveryLog(message, result) ?: return
    if (log.warn) DELIVERY_LOG.warn(log.text) else DELIVERY_LOG.info(log.text)
}
