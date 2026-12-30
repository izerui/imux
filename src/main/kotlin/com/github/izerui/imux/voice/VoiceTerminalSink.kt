package com.github.izerui.imux.voice

import com.github.izerui.imux.terminal.AgentTerminalVirtualFile
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.terminal.PromptSubmission
import com.github.izerui.imux.terminal.enqueuePrompt
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.IdeFocusManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

sealed interface VoiceDeliveryResult {
    data object SentToTerminal : VoiceDeliveryResult

    /** 录音所在的会话已关闭或不在运行，一个字都没写进去。 */
    data object NoTerminal : VoiceDeliveryResult

    data object Cancelled : VoiceDeliveryResult
    data object Unknown : VoiceDeliveryResult
}

internal fun PromptSubmission.voiceResult(): VoiceDeliveryResult = when (this) {
    PromptSubmission.SENT -> VoiceDeliveryResult.SentToTerminal
    PromptSubmission.CANCELLED -> VoiceDeliveryResult.Cancelled
    PromptSubmission.OFFLINE -> VoiceDeliveryResult.NoTerminal
    PromptSubmission.UNKNOWN -> VoiceDeliveryResult.Unknown
    PromptSubmission.WAITING, PromptSubmission.MENU_OPEN, PromptSubmission.NOT_READY -> error("Pending delivery")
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

    suspend fun put(
        target: T,
        text: String,
        execute: Boolean,
    ): VoiceDeliveryResult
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

    suspend fun deliver(
        target: T?,
        text: String,
        execute: Boolean,
    ): VoiceDeliveryResult {
        if (target == null) return VoiceDeliveryResult.NoTerminal
        return putter.put(target, text, execute)
    }
}

/**
 * 真实终端适配器：等待期间仍绑定原标签。必须在 EDT 调用。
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

    override suspend fun put(
        target: VoiceTarget,
        text: String,
        execute: Boolean,
    ): VoiceDeliveryResult {
        if (!isOpen(target)) return VoiceDeliveryResult.NoTerminal
        val context = currentCoroutineContext()
        val settings = VoiceSettings.getInstance()
        val ticket = target.file.enqueuePrompt(target.project, ImuxBundle.message("voice.notification.title"), text,
            execute = { execute && settings.state.autoSubmit },
            valid = { context.isActive && settings.state.enabled })
        return ticket.await().voiceResult()
    }

    private fun sameSession(
        candidate: Any,
        file: AgentTerminalVirtualFile,
    ): Boolean = candidate === file || (candidate is AgentTerminalVirtualFile && candidate.sessionKey == file.sessionKey)
}
