package com.github.izerui.imux.code.design

import com.github.izerui.imux.code.CodeQuery
import com.google.gson.JsonObject

/** 会话钩子里与设计交底提醒有关的两类工具完成事件。 */
internal sealed interface DesignHookEvent {
    /** 改动了一个文件（路径照 CLI 原样，可能是绝对路径或相对路径）。 */
    data class Edited(val file: String) : DesignHookEvent
    /** 领了一份设计交底，定位参数与 `design_brief` 工具一致。 */
    data class BriefFetched(val query: CodeQuery) : DesignHookEvent
}

/** 各 CLI 编辑类工具名 → 参数里放改动文件的字段。 */
private val EDIT_TOOL_PATH_FIELD = mapOf(
    // Claude Code
    "Edit" to "file_path", "Write" to "file_path", "MultiEdit" to "file_path", "NotebookEdit" to "notebook_path",
    // Pi
    "edit" to "path", "write" to "path",
)

/** 钩子参数里要保留的字段：只有定位用的这些，其余（如 Write 的整段正文）在读取钩子时就丢掉。 */
internal val DESIGN_HOOK_INPUT_FIELDS: Set<String> =
    EDIT_TOOL_PATH_FIELD.values.toSet() + setOf("file", "line", "column", "symbol")

/**
 * 把一次工具完成翻译成设计提醒事件；与提醒无关的工具返回 null。
 * 非代码文件不在这里过滤：designHitsOfFile 对没有类型的文件返回空，自然不提醒。
 * 领交底按工具名后缀认：Claude 是 `mcp__imux_code__design_brief`，其它 CLI 的前缀不同，但都以它结尾。
 */
internal fun designHookEvent(tool: String, input: JsonObject?): DesignHookEvent? {
    if (input == null) return null
    EDIT_TOOL_PATH_FIELD[tool]?.let { field -> return input.string(field)?.let(DesignHookEvent::Edited) }
    if (!tool.endsWith("design_brief")) return null
    val file = input.string("file") ?: return null
    val line = input.int("line")?.takeIf { it > 0 } ?: return null
    return DesignHookEvent.BriefFetched(CodeQuery(file, line, input.int("column")?.takeIf { it > 0 }, input.string("symbol")))
}

private fun JsonObject.string(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

private fun JsonObject.int(key: String): Int? {
    val value = get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return null
    return when {
        value.isNumber -> runCatching { value.asBigDecimal.intValueExact() }.getOrNull()
        value.isString -> value.asString.toIntOrNull()
        else -> null
    }
}
