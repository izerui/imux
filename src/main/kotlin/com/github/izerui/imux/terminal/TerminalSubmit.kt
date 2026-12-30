package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.progress.TurnProgressStore
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jetbrains.plugins.terminal.view.TerminalContentChangeEvent
import org.jetbrains.plugins.terminal.view.TerminalOutputModelListener
import org.jetbrains.plugins.terminal.view.TerminalSendTextBuilder

/** 只在有待发消息时监听。拖动标签重建编辑器不影响终端的队列。 */
internal fun AgentTerminalVirtualFile.watchPrompts(project: Project) {
    val view = terminalView
    view.coroutineScope.launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
        try {
            prompts.pending.map { it.firstOrNull() }.distinctUntilChanged().collectLatest { head ->
                if (head != null) drainPrompts(project)
            }
        } finally {
            prompts.discard()
        }
    }
}

private suspend fun AgentTerminalVirtualFile.drainPrompts(project: Project) = coroutineScope {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val lifetime = Disposer.newDisposable()
    val view = terminalView
    fun changed() { changes.trySend(Unit) }
    try {
        if (!agentType.detectsInputWaiting) {
            val key = MutableStateFlow(sessionKey)
            TerminalHost.getInstance(project).addSessionKeyMigratedListener(lifetime) { _, _ -> key.value = sessionKey }
            launch {
                key.collectLatest { id ->
                    TurnProgressStore.getInstance(project).state(id).collect { changed() }
                }
            }
        }
        launch { view.sessionState.collect { changed() } }
        if (agentType.detectsInputWaiting || agentType.hasReviewMenu) {
            val models = view.outputModels
            val listener = object : TerminalOutputModelListener {
                override fun afterContentChanged(event: TerminalContentChangeEvent) = changed()
            }
            models.regular.addListener(lifetime, listener)
            models.alternative.addListener(lifetime, listener)
            launch { models.active.collect { changed() } }
        }
        prompts.drain { changes.receive() }
    } finally {
        coroutineContext.cancelChildren()
        Disposer.dispose(lifetime)
        changes.close()
    }
}

/** 手机普通消息、手动命令由各自入口处理未就绪，不在终端恢复后补发。 */
internal fun AgentTerminalVirtualFile.tryPromptNow(project: Project, text: String): PromptSubmission =
    prompts.tryNow { submitGuardedPrompt(project, terminalView, text) }

internal fun AgentTerminalVirtualFile.enqueuePrompt(
    project: Project,
    source: String,
    text: String,
    execute: () -> Boolean = { true },
    valid: () -> Boolean = { true },
    beforeWrite: () -> Unit = {},
    senderTabId: String? = null,
    onFinished: (PromptSubmission) -> Unit = {},
): PromptQueue.Ticket = prompts.offer(source, {
    if (!valid()) PromptSubmission.CANCELLED else submitGuardedPrompt(project, terminalView, text, execute(), beforeWrite)
}, onFinished, senderTabId)

/** 在 EDT 上每次重试都重新检查。允许粘贴不代表回车会提交正文，确认框和菜单也可能接收回车。 */
private fun submitGuardedPrompt(project: Project, view: TerminalView, text: String, execute: Boolean = true, beforeWrite: () -> Unit = {}): PromptSubmission {
    if (project.isDisposed) return PromptSubmission.OFFLINE
    val state = view.sessionState.value
    if (state is TerminalViewSessionState.NotStarted) return PromptSubmission.NOT_READY
    if (state !is TerminalViewSessionState.Running) return PromptSubmission.OFFLINE
    val host = TerminalHost.getInstance(project)
    val file = host.fileFor(view) ?: return PromptSubmission.OFFLINE
    return submitIfReady(
        agent = file.agentType,
        reportedWaiting = { TurnProgressStore.getInstance(project).snapshot(file.sessionKey).waiting },
        screen = { host.codexInputState(view) },
        submit = {
            beforeWrite()
            submitPromptText(view.createSendTextBuilder(), text, execute)
        },
    )
}

/** 用屏幕识别交互框的 CLI 当场看屏幕，其余使用原生等待信号。进度显示可能晚于界面。 */
internal inline fun submitIfReady(
    agent: AgentType,
    reportedWaiting: () -> Boolean,
    screen: () -> CodexInput,
    submit: () -> Boolean,
): PromptSubmission {
    val current = if (agent.detectsInputWaiting || agent.hasReviewMenu) screen() else null
    val waiting = if (agent.detectsInputWaiting) current == CodexInput.QUESTION else reportedWaiting()
    return when {
        agent.hasReviewMenu && current == CodexInput.MENU -> PromptSubmission.MENU_OPEN
        waiting -> PromptSubmission.WAITING
        submit() -> PromptSubmission.SENT
        else -> PromptSubmission.NOT_READY
    }
}

/**
 * 会话传话、结对审查、手机消息、语音听写、先聊再做和手动压缩共用终端输入框。
 * 为了和手动回车一样及时提交，不走后台队列，输入框里已有的草稿也会一起送出。
 *
 * 必须用 require 而不是 use：`useBracketedPasteMode()` 只是尽力而为，终端没开 `?2004h` 时
 * 会静默退化成裸发整段文本。裸发会命中 Claude Code 的 byte-run 启发式被当成一次粘贴，
 * 连末尾回车一起并进粘贴内容，于是文字完整停在输入框、永远不提交，调用方却以为成功了。
 *
 * require 在模式未开启时一个字节都不写并返回 false，由调用方决定重试或如实报告未送出。
 * [execute] 为 true 时回车与正文同一次 trySend 发出：平台生成的是 `ESC[200~ 正文 ESC[201~ \r`，
 * 回车落在括号外，是抓包验证过可提交的形态；拆成两次发送只会多出取消窗口。
 * [execute] 为 false 时只把文字放进输入框，不提交（语音听写关闭自动发送时）。
 */
internal fun submitPromptText(
    builder: TerminalSendTextBuilder,
    text: String,
    execute: Boolean = true,
): Boolean {
    val bracketed = builder.requireBracketedPasteMode()
    val withExecute = if (execute) bracketed.shouldExecute() else bracketed
    return withExecute.trySend(text)
}
