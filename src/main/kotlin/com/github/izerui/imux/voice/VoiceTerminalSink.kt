package com.github.izerui.imux.voice

import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import org.jetbrains.plugins.terminal.view.TerminalSendTextBuilder

sealed interface VoiceDeliveryResult {
    data object SentToTerminal : VoiceDeliveryResult

    /** 没有活动的运行中终端，一个字都没写进去。 */
    data object NoTerminal : VoiceDeliveryResult

    /** 终端在但括号粘贴未就绪，一个字都没写进去。 */
    data object NotReady : VoiceDeliveryResult
}

/** 向“当前活动终端”发送一段文字的窄端口，平台交互集中在真实实现里。 */
interface VoiceTerminalPutter {
    fun put(text: String, execute: Boolean): VoicePutResult

    fun hasActiveTerminal(): Boolean
}

enum class VoicePutResult {
    /** 已写入终端。 */
    SENT,

    /** 没有活动的运行中终端。 */
    NO_TERMINAL,

    /** 终端在但括号粘贴未就绪，一个字节都没写进去。 */
    NOT_READY,
}

/**
 * 识别文字的投递决策：只进活动终端输入行，由调用方按 [VoiceDeliveryResult]
 * 决定发送失败时怎么告知用户——文字不再改走剪贴板。
 */
class VoiceTerminalSink(
    private val putter: VoiceTerminalPutter = ActiveTerminalPutter,
) {
    /** 当前有没有能显示语音提示条的会话终端；没有时错误改用气泡。必须在 EDT 调用。 */
    fun hasActiveTerminal(): Boolean = putter.hasActiveTerminal()

    fun deliver(
        text: String,
        execute: Boolean,
    ): VoiceDeliveryResult =
        when (putter.put(text, execute)) {
            VoicePutResult.SENT -> VoiceDeliveryResult.SentToTerminal
            VoicePutResult.NO_TERMINAL -> VoiceDeliveryResult.NoTerminal
            VoicePutResult.NOT_READY -> VoiceDeliveryResult.NotReady
        }
}

/**
 * 真实终端适配器：取当前焦点项目中选中的 agent 会话终端，用与手机消息提交相同的
 * [TerminalSendTextBuilder] 发送。必须在 EDT 调用。
 */
internal object ActiveTerminalPutter : VoiceTerminalPutter {
    override fun put(text: String, execute: Boolean): VoicePutResult {
        val view = activeTerminalView() ?: return VoicePutResult.NO_TERMINAL
        if (view.sessionState.value !is TerminalViewSessionState.Running) return VoicePutResult.NO_TERMINAL
        val builder = view.createSendTextBuilder().requireBracketedPasteMode()
        val withExecute = if (execute) builder.shouldExecute() else builder
        return if (withExecute.trySend(text)) VoicePutResult.SENT else VoicePutResult.NOT_READY
    }

    override fun hasActiveTerminal(): Boolean = activeTerminalView() != null

    private fun activeTerminalView(): TerminalView? {
        val project =
            IdeFocusManager.getGlobalInstance().lastFocusedFrame?.project
                ?: ProjectManager.getInstance().openProjects.firstOrNull { !it.isDisposed && it.isOpen }
                ?: return null
        val selected =
            FileEditorManager.getInstance(project)
                .selectedFiles
                .filterIsInstance<AgentTerminalVirtualFile>()
                .firstOrNull()
                ?: return null
        // 经 host 记账取 view：标签可能已重建，直接持有 file 上的引用会失效。
        return project.serviceIfCreated<TerminalHost>()?.terminalViewOf(selected.sessionKey)
            ?: selected.terminalView
    }
}
