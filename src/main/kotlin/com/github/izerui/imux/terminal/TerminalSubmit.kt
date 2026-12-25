package com.github.izerui.imux.terminal

import org.jetbrains.plugins.terminal.view.TerminalSendTextBuilder

/**
 * 把一段文字粘贴进会话终端的输入框（可选再回车）：语音听写、手动压缩直接用；结对审查意见、手机发来的话、会话传话、先聊再做的结论
 * 先走 CLI 自己的收件接口（[deliverMessage]），接不上时才退到这里——粘贴会把输入框里没发出去的草稿一起提交。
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
