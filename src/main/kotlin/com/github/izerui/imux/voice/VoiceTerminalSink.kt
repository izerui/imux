package com.github.izerui.imux.voice

import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import org.jetbrains.plugins.terminal.view.TerminalSendTextBuilder

sealed interface VoiceDeliveryResult {
    data object SentToTerminal : VoiceDeliveryResult

    /** 录音所在的会话已关闭或不在运行，一个字都没写进去。 */
    data object NoTerminal : VoiceDeliveryResult

    /** 终端在但括号粘贴未就绪，一个字都没写进去。 */
    data object NotReady : VoiceDeliveryResult
}

/**
 * 一轮听写锁定的会话：开始录音时选中的那个会话标签。
 * 这一轮说的话只进这里，中途切到别的会话也不跟着走，避免把话发进别的会话。
 */
data class VoiceTarget(
    val project: Project,
    val file: AgentTerminalVirtualFile,
)

/** 与终端打交道的窄端口，平台交互集中在真实实现里；[T] 是会话的标识，测试里可用任意值代替。 */
interface VoiceTerminalPutter<T> {
    /** 当前焦点窗口里选中的会话；没有选中会话时为 null。 */
    fun currentTarget(): T?

    /** [target] 这个会话还在不在（标签没关、工程没关）；拖动标签先拆后建时仍算在。 */
    fun isOpen(target: T): Boolean

    /** [target] 是否仍是它所在窗口里选中的标签（用户还在看着它）。 */
    fun isSelected(target: T): Boolean

    fun put(
        target: T,
        text: String,
        execute: Boolean,
    ): VoicePutResult
}

enum class VoicePutResult {
    /** 已写入终端。 */
    SENT,

    /** 会话已关闭或不在运行。 */
    NO_TERMINAL,

    /** 终端在但括号粘贴未就绪，一个字节都没写进去。 */
    NOT_READY,
}

/**
 * 识别文字的投递决策：只进锁定会话的输入行，由调用方按 [VoiceDeliveryResult]
 * 决定发送失败时怎么告知用户——文字不改走剪贴板，也不改投别的会话。
 * 所有方法必须在 EDT 调用。
 */
class VoiceTerminalSink<T>(
    private val putter: VoiceTerminalPutter<T>,
) {
    fun currentTarget(): T? = putter.currentTarget()

    fun isSelected(target: T?): Boolean = target != null && putter.isSelected(target)

    fun isOpen(target: T?): Boolean = target != null && putter.isOpen(target)

    fun deliver(
        target: T?,
        text: String,
        execute: Boolean,
    ): VoiceDeliveryResult {
        if (target == null) return VoiceDeliveryResult.NoTerminal
        return when (putter.put(target, text, execute)) {
            VoicePutResult.SENT -> VoiceDeliveryResult.SentToTerminal
            VoicePutResult.NO_TERMINAL -> VoiceDeliveryResult.NoTerminal
            VoicePutResult.NOT_READY -> VoiceDeliveryResult.NotReady
        }
    }
}

/**
 * 真实终端适配器：用与手机消息提交相同的 [TerminalSendTextBuilder] 发送。必须在 EDT 调用。
 */
internal object ActiveTerminalPutter : VoiceTerminalPutter<VoiceTarget> {
    override fun currentTarget(): VoiceTarget? {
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
        return VoiceTarget(project, selected)
    }

    override fun isOpen(target: VoiceTarget): Boolean =
        !target.project.isDisposed &&
            target.project.serviceIfCreated<TerminalHost>()?.terminalViewOf(target.file.sessionKey) != null

    override fun isSelected(target: VoiceTarget): Boolean {
        if (target.project.isDisposed) return false
        return FileEditorManager.getInstance(target.project).selectedFiles.any { sameSession(it, target.file) }
    }

    override fun put(
        target: VoiceTarget,
        text: String,
        execute: Boolean,
    ): VoicePutResult {
        if (target.project.isDisposed) return VoicePutResult.NO_TERMINAL
        // 经 host 记账按会话 key 取 view：标签可能已重建，file 上的旧引用会失效。
        val view =
            target.project.serviceIfCreated<TerminalHost>()?.terminalViewOf(target.file.sessionKey)
                ?: return VoicePutResult.NO_TERMINAL
        if (view.sessionState.value !is TerminalViewSessionState.Running) return VoicePutResult.NO_TERMINAL
        val builder = view.createSendTextBuilder().requireBracketedPasteMode()
        val withExecute = if (execute) builder.shouldExecute() else builder
        return if (withExecute.trySend(text)) VoicePutResult.SENT else VoicePutResult.NOT_READY
    }

    private fun sameSession(
        candidate: Any,
        file: AgentTerminalVirtualFile,
    ): Boolean = candidate === file || (candidate is AgentTerminalVirtualFile && candidate.sessionKey == file.sessionKey)
}
