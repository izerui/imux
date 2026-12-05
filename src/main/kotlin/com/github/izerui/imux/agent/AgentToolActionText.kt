package com.github.izerui.imux.agent

import com.github.izerui.imux.ImuxBundle

/**
 * 工具动作的显示文字。进度里的 subject 形如 `Read: /a/b/session.jsonl`、`Bash: rg -n ...`，
 * 换成“读取 session.jsonl”“执行命令 rg -n ...”；路径只留文件名，太长的由界面用省略号截断。
 */
internal fun toolActionText(subject: String): String {
    val name = subject.substringBefore(':').trim().ifBlank { "tool" }
    val detail = subject.substringAfter(':', "").trim().let(::shortenPathDetail)
    val key = when (name.lowercase()) {
        "read" -> "action.overview.progress.read"
        "grep", "search", "web search" -> "action.overview.progress.search"
        "glob", "find", "ls" -> "action.overview.progress.find"
        "bash", "shell" -> "action.overview.progress.command"
        else -> return ImuxBundle.message("action.overview.progress.tool", if (detail.isEmpty()) name else "$name $detail")
    }
    return ImuxBundle.message(key, detail).trim()
}

/** 不含空白的单个路径只显示文件名；命令、搜索词等原样保留。 */
private fun shortenPathDetail(detail: String): String {
    if (detail.isEmpty() || detail.any(Char::isWhitespace)) return detail
    val name = detail.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    return name.ifEmpty { detail }
}
