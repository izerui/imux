package com.github.izerui.imux.speech.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.speech.SpeechService
import com.github.izerui.imux.speech.SpeechSettings
import com.github.izerui.imux.speech.SpeechSnapshot
import com.github.izerui.imux.speech.SpeechTarget
import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.Notice
import com.github.izerui.imux.terminal.NoticeAction
import com.github.izerui.imux.terminal.NoticeSink
import com.github.izerui.imux.terminal.NoticeSource
import com.github.izerui.imux.terminal.NoticeTone
import com.github.izerui.imux.terminal.SessionDecorator
import com.github.izerui.imux.terminal.SessionTool
import com.github.izerui.imux.terminal.ToolState
import com.github.izerui.imux.terminal.ToolVisibility
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import javax.swing.JComponent

internal fun speechTargetOf(
    project: Project,
    file: AgentTerminalVirtualFile,
) = SpeechTarget(project, file.tabId, file.agentType)

/**
 * 朗读接入会话标签：右上角图标组里的喇叭按钮，加终端顶部的朗读提示条。
 *
 * 同一时刻只念一个会话：只有那个会话的喇叭是按下状态，别的会话点喇叭就把朗读转过来。
 */
class SpeechDecorator : SessionDecorator {
    override val noticeSource = NoticeSource.SPEECH

    /** 与麦克风同属「声音」，紧跟在麦克风后面；先后由 plugin.xml 的 order="after voice" 固定。 */
    override val leading = true

    override fun isPhoneConnected(
        project: Project,
        tabId: String,
    ): Boolean = false

    override fun createTool(
        project: Project,
        file: AgentTerminalVirtualFile,
        parent: Disposable,
        notices: NoticeSink,
    ): SessionTool {
        val service = SpeechService.getInstance()
        val notice = SpeechTerminalNotice(project, file.tabId, notices)
        service.addListener(parent) { notice.render(it) }
        notice.render(service.snapshot)
        Disposer.register(parent) { service.tabReleased(project, file.tabId) }
        return SpeechSessionTool(
            snapshot = { service.snapshot },
            isTarget = { service.isTarget(project, file.tabId) },
            enabled = { SpeechSettings.getInstance().state.enabled },
            toggle = { service.toggle(speechTargetOf(project, file)) },
        )
    }
}

/** 右上角的喇叭。按下状态表示正在朗读这个会话；再点一次就关。 */
internal class SpeechSessionTool(
    private val snapshot: () -> SpeechSnapshot,
    private val isTarget: () -> Boolean,
    private val enabled: () -> Boolean,
    private val toggle: () -> Unit,
    private val text: (String) -> String = { ImuxBundle.message(it) },
) : SessionTool,
    ToolVisibility {
    /** 总开关关掉时不占位；但正开着朗读的会话始终显示，保证关得掉。 */
    override fun visible(): Boolean = enabled() || isTarget()

    override fun state(): ToolState {
        val on = isTarget()
        val current = snapshot()
        val key =
            when {
                !on -> "speech.action.start"
                current.error != null -> "speech.state.failed"
                current.paused -> "speech.state.paused"
                current.speaking -> "speech.state.speaking"
                else -> "speech.state.listening"
            }
        return ToolState(
            icon = AgentIcons.speaker,
            title = text(key),
            description = text(if (on) "speech.action.stop" else "speech.action.start.description"),
            tone = if (on && current.error != null) NoticeTone.WARNING else null,
            selected = on,
            enabled = on || enabled(),
        )
    }

    override fun perform(anchor: JComponent) {
        if (state().enabled) toggle()
    }
}

/**
 * 一个会话标签顶部的朗读提示条：只在朗读开在本会话上时出现。
 * 正在念时常驻一条，可以跳过这一段或关闭朗读；没念出来时显示原因，可以重试或关闭；开、关各闪一条结果。
 */
internal class SpeechTerminalNotice(
    private val project: Project,
    private val tabId: String,
    private val notices: NoticeSink,
    private val service: () -> SpeechService = { SpeechService.getInstance() },
    private val text: (String, Array<out Any>) -> String = { key, args -> ImuxBundle.message(key, *args) },
) {
    private var wasTarget: Boolean? = null

    fun render(snapshot: SpeechSnapshot) {
        val target = snapshot.target?.let { it.project == project && it.tabId == tabId } == true
        val previous = wasTarget
        wasTarget = target
        if (previous != null && previous != target) {
            notices.flash(
                Notice(
                    key = if (target) "speech.on" else "speech.off",
                    tone = NoticeTone.INFO,
                    text = text(if (target) "speech.notice.enabled" else "speech.notice.disabled", emptyArray()),
                    icon = AgentIcons.speaker,
                ),
            )
        }
        notices.persistent(if (target) persistentNotice(snapshot) else null)
    }

    private fun persistentNotice(snapshot: SpeechSnapshot): Notice? {
        val off = NoticeAction(text("speech.action.stop", emptyArray())) { service().disable() }
        snapshot.error?.let { error ->
            return Notice(
                key = "speech.failed:$error",
                tone = NoticeTone.WARNING,
                text = text("speech.notice.failed", arrayOf(error)),
                icon = AllIcons.General.Warning,
                actions = listOf(NoticeAction(text("speech.action.retry", emptyArray())) { service().retry() }, off),
            )
        }
        if (snapshot.paused) {
            return Notice(
                key = "speech.paused",
                tone = NoticeTone.INFO,
                text = text("speech.state.paused", emptyArray()),
                icon = AgentIcons.speaker,
                actions = listOf(off),
            )
        }
        if (!snapshot.speaking) return null
        return Notice(
            key = "speech.speaking",
            tone = NoticeTone.INFO,
            text = text("speech.state.speaking", emptyArray()),
            icon = AgentIcons.speaker,
            actions = listOf(NoticeAction(text("speech.action.skip", emptyArray())) { service().skip() }, off),
        )
    }
}
