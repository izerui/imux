package com.github.izerui.imux.terminal

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import java.util.EventListener
import kotlin.coroutines.cancellation.CancellationException

/**
 * 其它功能给终端会话加的装饰：标签与会话树上的标记、终端右上角浮动图标组里的一个按钮。
 *
 * 现有代码只认这个接口，不认识具体功能；实现通过扩展点
 * `com.github.izerui.imux.sessionDecorator` 注册。实现必须很快返回，
 * 因为标签图标和会话树会频繁询问。
 */
interface SessionDecorator {
    /** 各功能独立的提示通道，不能互相清除或覆盖。 */
    val noticeSource: NoticeSource get() = NoticeSource.PHONE

    /**
     * 按钮放在右上角图标组最前面（true），还是排在结对、先聊再做、轨迹之后的原位（false）。
     * 只有声音类按钮排最前：语音听写第一、朗读紧随其后（顺序由 plugin.xml 的 order 固定）；
     * 其余装饰（连接手机）保持原位，不能被挤动。
     */
    val leading: Boolean get() = false

    fun isPhoneConnected(
        project: Project,
        tabId: String,
    ): Boolean

    /**
     * 放进终端右上角浮动图标组的按钮；不需要时返回 null。
     * 按钮的样子由 [SessionTool.state] 按当前状态算出；装饰变化时编辑器会重新询问。
     * 需要用户注意的事（断线、重连中、刚连上）通过 [notices] 发到终端顶部。随 [parent] 一起释放。
     */
    fun createTool(
        project: Project,
        file: AgentTerminalVirtualFile,
        parent: Disposable,
        notices: NoticeSink,
    ): SessionTool?
}

/** 装饰变化。只在 EDT 上发布，订阅方可直接操作 Swing。 */
fun interface SessionDecorationsListener : EventListener {
    fun decorationsChanged()

    companion object {
        @JvmField
        @Topic.AppLevel
        val TOPIC: Topic<SessionDecorationsListener> =
            Topic(SessionDecorationsListener::class.java, Topic.BroadcastDirection.NONE)
    }
}

/** 现有代码访问装饰的唯一入口。任何实现出错都不影响标签、会话树和终端。 */
object SessionDecorations {
    private val EP_NAME = ExtensionPointName<SessionDecorator>("com.github.izerui.imux.sessionDecorator")

    fun phoneConnected(
        project: Project,
        tabId: String,
    ): Boolean = collectSafely(EP_NAME.extensionList, false) { it.isPhoneConnected(project, tabId) }.any { it }

    fun tools(
        project: Project,
        file: AgentTerminalVirtualFile,
        parent: Disposable,
        notices: (NoticeSource) -> NoticeSink,
        leading: Boolean,
    ): List<SessionTool> = collectSafely(EP_NAME.extensionList.filter { it.leading == leading }, null) {
        it.createTool(project, file, parent, notices(it.noticeSource))?.let { tool -> GuardedSessionTool(tool, it.javaClass.name) }
    }.filterNotNull()

    /** 由装饰实现在 EDT 上调用。 */
    fun changed() {
        val application = ApplicationManager.getApplication()
        if (application.isDisposed) return
        application.messageBus.syncPublisher(SessionDecorationsListener.TOPIC).decorationsChanged()
    }
}

/**
 * 挂件按钮的保护层：[collectSafely] 只管得到「创建按钮」这一步，之后图标组构造时问状态、刷新时再问、
 * 点击时执行，这些调用不经过它。任何一处抛异常都会让终端标签打不开或后面的按钮停更，
 * 所以每个挂件按钮交给图标组之前都包一层：出错时记日志，状态退回上一次的样子；
 * 一次正常状态都没有过的按钮不占位。取消与平台控制流异常照常往外抛。
 */
internal class GuardedSessionTool(
    private val delegate: SessionTool,
    private val owner: String,
) : SessionTool, ToolVisibility {
    private var lastGood: ToolState? = null
    private var neverWorked = false

    override fun state(): ToolState {
        guard("state") { delegate.state() }?.let { lastGood = it; neverWorked = false; return it }
        neverWorked = lastGood == null
        return lastGood ?: PLACEHOLDER
    }

    override fun visible(): Boolean =
        !neverWorked && (guard("visible") { (delegate as? ToolVisibility)?.visible() ?: true } ?: false)

    override fun perform(anchor: javax.swing.JComponent) {
        guard("perform") { delegate.perform(anchor) }
    }

    /** 被包的按钮声明了大号副本时，给出同样受保护的副本开关；出错时当作不显示。 */
    fun hoverShortcut(): HoverShortcut? {
        val shortcut = delegate as? HoverShortcut ?: return null
        return object : HoverShortcut {
            override fun shortcutEnabled() = guard("shortcutEnabled") { shortcut.shortcutEnabled() } ?: false

            override fun shortcutPinned() = guard("shortcutPinned") { shortcut.shortcutPinned() } ?: false

            override fun shortcutPosition() = guard("shortcutPosition") { shortcut.shortcutPosition() }

            override fun moveShortcut(position: ShortcutPosition?) {
                guard("moveShortcut") { shortcut.moveShortcut(position) }
            }
        }
    }

    private fun <T> guard(what: String, call: () -> T): T? =
        try {
            call()
        } catch (e: Throwable) {
            if (e is CancellationException || e is ControlFlowException || e is VirtualMachineError) throw e
            LOG.warn("会话装饰 $owner 的按钮 $what 出错，已忽略", e)
            null
        }

    private companion object {
        val PLACEHOLDER = ToolState(com.intellij.util.ui.EmptyIcon.ICON_16, "", "", enabled = false)
    }
}

internal fun <R> collectSafely(
    decorators: List<SessionDecorator>,
    fallback: R,
    call: (SessionDecorator) -> R,
): List<R> =
    decorators.map { decorator ->
        try {
            call(decorator)
        } catch (e: Throwable) {
            if (e is CancellationException || e is ControlFlowException || e is VirtualMachineError) throw e
            LOG.warn("会话装饰 ${decorator.javaClass.name} 出错，已忽略", e)
            fallback
        }
    }

private val LOG = logger<SessionDecorator>()
