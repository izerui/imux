package com.github.izerui.imux.terminal

import com.github.izerui.imux.progress.TurnProgressStore
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.editor.VisualPosition
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.frontend.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.jetbrains.plugins.terminal.view.TerminalContentChangeEvent
import org.jetbrains.plugins.terminal.view.TerminalOutputModelListener

internal enum class CodexInput { READY, QUESTION, MENU }

// 只拦截当前交互提示。后台标签的输入位置和草稿格式都不是发送条件。
internal fun codexInput(screen: String): CodexInput {
    var end = screen.trimEnd().length
    var controls = ""
    var approvalRows = true
    while (end > 0) {
        val start = screen.lastIndexOf('\n', end - 1) + 1
        val row = ANSI_STYLE.replace(screen.substring(start, end), "").trim()
        if (row.isEmpty()) break
        if (row.startsWith('›') || row.startsWith('❯')) {
            // 底栏被裁掉时仍保护审批选项，普通编号草稿照常提交。
            return if (approvalRows && APPROVAL_OPTION.containsMatchIn(row)) {
                CodexInput.QUESTION
            } else CodexInput.READY
        }
        controls = row.filterNot { it.isWhitespace() }.lowercase() + controls
        approvalRows = approvalRows && (APPROVAL_OPTION.containsMatchIn(row) || row.startsWith("Press enter"))
        // 只认独立的按键操作。附加快捷键的数量与排列不影响确认或菜单的含义。
        val keys = controls.split('·', '|')
        if (keys.any { it == "enterselect" || it == "entersubmit" } && "escback" in keys) return CodexInput.MENU
        if (keys.any { INPUT_ACTION.matches(it) }) return CodexInput.QUESTION
        if (controls.length >= 512) break
        end = start - 1
    }
    return CodexInput.READY
}

private val ANSI_STYLE = Regex("""\x1b\[[0-9;:]*m""")
private val APPROVAL_OPTION = Regex("""^[›❯]?\s*\d+[.)]\s+(?:Yes|No)\b""")
private val INPUT_ACTION = Regex("""(?:press)?(?:enter|↵)(?:to)?(?:confirm|continue|submit(?:all)?answers?)(?:(?:or)?esc(?:to)?cancel)?""")

/** 进度提示和实际写入读取同一块活动屏幕。终端尚未取得网格尺寸时，按行取底栏。 */
internal fun TerminalHost.codexInputState(view: TerminalView): CodexInput {
    val models = view.outputModels
    val model = models.active.value
    val rows = view.gridSize?.rows?.takeIf { it > 0 }
    val editor = if (rows != null) currentTerminalEditor(view) else null
    val start = if (model === models.alternative) model.startOffset
    else if (rows != null && editor != null && !editor.isDisposed && editor.document.textLength == model.textLength) {
        val bottom = editor.offsetToVisualPosition(model.textLength).line
        val top = VisualPosition((bottom - rows + 1).coerceAtLeast(0), 0)
        model.startOffset + editor.visualPositionToOffset(top).toLong()
    } else {
        model.getStartOfLine(model.firstLineIndex + (model.lineCount - (rows ?: 40)).coerceAtLeast(0).toLong())
    }
    return codexInput(model.getText(start, model.endOffset).toString())
}

/** Uses the public output-model events and follows alternate-buffer switches with the editor lifetime. */
internal class CodexInputWaiting(
    project: Project,
    file: AgentTerminalVirtualFile,
    parent: Disposable,
) {
    init {
        val store = TurnProgressStore.getInstance(project)
        val refresh = Channel<Unit>(Channel.CONFLATED)
        // 换 key 后改订新 key 的进度；进度一变就重扫屏幕
        val sessionKey = MutableStateFlow(file.sessionKey)
        val view = file.terminalView
        val job = view.coroutineScope.launch(Dispatchers.EDT) {
            coroutineScope {
                val binding = OutputModelBinding(object : TerminalOutputModelListener {
                    override fun afterContentChanged(event: TerminalContentChangeEvent) {
                        refresh.trySend(Unit)
                    }
                })
                launch {
                    sessionKey.collectLatest { key -> store.state(key).collect { refresh.trySend(Unit) } }
                }
                launch {
                    view.outputModels.active.collect {
                        binding.activeModelChanged(it)
                        refresh.trySend(Unit)
                    }
                }
                try {
                    for (signal in refresh) {
                        val input = TerminalHost.getInstance(project).codexInputState(view)
                        store.setWaiting(file.sessionKey, input == CodexInput.QUESTION)
                    }
                } finally {
                    binding.unbind()
                    refresh.close()
                }
            }
        }
        TerminalHost.getInstance(project).addSessionKeyMigratedListener(parent) { _, _ ->
            sessionKey.value = file.sessionKey
            refresh.trySend(Unit)
        }
        Disposer.register(parent, Disposable { job.cancel() })
    }
}
