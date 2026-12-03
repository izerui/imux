package com.github.izerui.imux.progress

private const val MAX_ACTION_LENGTH = 80

/** 进度条「刚才：…」里的动作文字：有说明（如 Bash 的 description）用说明，否则用工具名；MCP 工具去掉服务前缀。不含参数内容。 */
internal fun progressActionLabel(tool: String, description: String?): String {
    description?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(MAX_ACTION_LENGTH) }
    val name = if (tool.startsWith("mcp__")) tool.substringAfterLast("__") else tool
    return name.take(MAX_ACTION_LENGTH)
}
