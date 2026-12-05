package com.github.izerui.imux.code

import com.github.izerui.imux.code.design.DESIGN_IMPLEMENTATION_LIMIT
import com.github.izerui.imux.mcp.McpJsonRpc
import com.github.izerui.imux.mcp.McpJsonRpc.rpcError
import com.github.izerui.imux.mcp.McpJsonRpc.rpcResult
import com.github.izerui.imux.mcp.McpJsonRpc.toolResult
import com.github.izerui.imux.mcp.McpRpcReply
import com.github.izerui.imux.mcp.text
import com.github.izerui.imux.settings.CODE_TOOLS_SERVER
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async

const val CODE_MCP_SERVER = CODE_TOOLS_SERVER

data class CodeToolResult(val value: JsonObject, val failed: Boolean = false)

/** 失败结果：原因代号和一句说明。查询后端、查代码引擎都用这一份，字段不会两边对不上。 */
internal fun codeFailure(reason: String, message: String) = CodeToolResult(JsonObject().apply {
    addProperty("reason", reason)
    addProperty("message", message)
}, failed = true)

data class CodeQuery(
    val file: String,
    val line: Int,
    val column: Int? = null,
    val symbol: String? = null,
    val includeLibraries: Boolean = false,
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_LIMIT = 200
        const val MAX_LIMIT = 1000
    }
}

enum class CallDirection(val id: String) { CALLERS("callers"), CALLEES("callees") }

enum class HierarchyDirection(val id: String) { SUPERS("supers"), IMPLEMENTATIONS("implementations") }

interface CodeToolsBackend {
    suspend fun references(query: CodeQuery): CodeToolResult
    suspend fun callHierarchy(query: CodeQuery, direction: CallDirection, depth: Int): CodeToolResult
    suspend fun typeHierarchy(query: CodeQuery, direction: HierarchyDirection): CodeToolResult

    /** 文件大纲：不定位符号，只要文件和条数上限。 */
    suspend fun fileOutline(file: String, limit: Int): CodeToolResult

    /** 设计交底：按位置定位，`limit` 是每套设计列出的同类个数。 */
    suspend fun designBrief(query: CodeQuery): CodeToolResult
}

/**
 * `imux_code` 服务：用 IDE 自己的引用索引查引用和调用链，按文件 + 行列定位符号，
 * 因此对 IDE 能解析的每一种语言都可用（包括 IDEA MCP `analyze_calls` 解析不了名字的 Go 等）。
 *
 * 工具说明里不提别的服务的工具（`analyze_calls`、`search_symbol`）：关掉 IDEA MCP 时智能体照样读得到这些说明，
 * 提到没挂的工具它会去调。和引导词的分工：结果里每个标记是什么意思写在这里（用到时才读），
 * 什么时候用、为什么用写在引导词里。
 */
class CodeMcpProtocol(private val backend: CodeToolsBackend, private val scope: CoroutineScope) {
    fun receive(root: JsonObject): McpRpcReply = McpJsonRpc.receive(root, CODE_MCP_SERVER, ::tools, call = ::call)

    private fun call(id: JsonElement, name: String, args: JsonObject): McpRpcReply {
        fun error(text: String) = McpJsonRpc.reply(rpcError(id, -32602, text))
        if (name == FILE_OUTLINE) {
            args.keySet().firstOrNull { it !in OUTLINE_ARGS }?.let { return error("Unsupported argument: $it") }
            val file = args.text("file")?.takeIf { it.isNotBlank() } ?: return error("file must be a non-empty string")
            val limit = if (args.has("max_results")) {
                args.positiveInt("max_results")?.coerceAtMost(CodeQuery.MAX_LIMIT)
                    ?: return error("max_results must be a positive integer")
            } else CodeQuery.MAX_LIMIT
            return async(id) { backend.fileOutline(file, limit) }
        }
        val allowed = when (name) {
            FIND_REFERENCES -> COMMON_ARGS
            CALL_HIERARCHY -> COMMON_ARGS + setOf("direction", "depth")
            TYPE_HIERARCHY -> COMMON_ARGS + setOf("direction")
            DESIGN_BRIEF -> BRIEF_ARGS
            else -> return error("Unknown tool")
        }
        args.keySet().firstOrNull { it !in allowed }?.let { return error("Unsupported argument: $it") }
        val file = args.text("file")?.takeIf { it.isNotBlank() } ?: return error("file must be a non-empty string")
        val line = args.positiveInt("line") ?: return error("line must be a positive integer")
        val column = if (args.has("column")) args.positiveInt("column") ?: return error("column must be a positive integer") else null
        val symbol = if (args.has("symbol")) args.text("symbol")?.takeIf { it.isNotBlank() } ?: return error("symbol must be a non-empty string") else null
        val includeLibraries = if (args.has("include_libraries")) args.bool("include_libraries") ?: return error("include_libraries must be a boolean") else false
        val defaultLimit = if (name == DESIGN_BRIEF) BRIEF_DEFAULT_LIMIT else CodeQuery.DEFAULT_LIMIT
        val limit = if (args.has("max_results")) args.positiveInt("max_results")?.coerceAtMost(CodeQuery.MAX_LIMIT) ?: return error("max_results must be a positive integer") else defaultLimit
        val query = CodeQuery(file, line, column, symbol, includeLibraries, limit)
        if (name == FIND_REFERENCES) return async(id) { backend.references(query) }
        if (name == DESIGN_BRIEF) return async(id) { backend.designBrief(query) }
        if (name == TYPE_HIERARCHY) {
            val hierarchy = when (args.text("direction")) {
                "supers" -> HierarchyDirection.SUPERS
                "implementations" -> HierarchyDirection.IMPLEMENTATIONS
                else -> return error("direction must be \"supers\" or \"implementations\"")
            }
            return async(id) { backend.typeHierarchy(query, hierarchy) }
        }
        val direction = when (args.text("direction")) {
            "callers" -> CallDirection.CALLERS
            "callees" -> CallDirection.CALLEES
            else -> return error("direction must be \"callers\" or \"callees\"")
        }
        val depth = if (args.has("depth")) args.positiveInt("depth")?.coerceAtMost(MAX_DEPTH) ?: return error("depth must be a positive integer") else defaultDepth(direction)
        return async(id) { backend.callHierarchy(query, direction, depth) }
    }

    private fun async(id: JsonElement, block: suspend () -> CodeToolResult) = McpRpcReply(200, scope.async {
        val result = block()
        rpcResult(id, toolResult(result.value, result.failed))
    })

    companion object {
        const val FIND_REFERENCES = "find_references"
        const val CALL_HIERARCHY = "call_hierarchy"
        const val TYPE_HIERARCHY = "type_hierarchy"
        const val FILE_OUTLINE = "file_outline"
        const val DESIGN_BRIEF = "design_brief"
        const val MAX_DEPTH = 6
        private val COMMON_ARGS = setOf("file", "line", "column", "symbol", "include_libraries", "max_results")
        /** 交底只在工程里找同类和登记处，不接受 include_libraries。 */
        private val BRIEF_ARGS = COMMON_ARGS - "include_libraries"
        /** 交底单每套设计默认列出的同类个数：交底单只要几百 token，列不下的照样给出数量。 */
        private const val BRIEF_DEFAULT_LIMIT = 10
        /** 交底单每套设计最多列出的同类个数，超过的按这个封顶（由 `CodeNavigator.designBrief` 执行）。 */
        internal const val BRIEF_MAX_LIMIT = 50
        private val OUTLINE_ARGS = setOf("file", "max_results")

        fun defaultDepth(direction: CallDirection) = if (direction == CallDirection.CALLERS) 3 else 1

        /** 按位置定位的工具（查引用、调用链、继承、设计交底）共用：怎么指定要查的符号。 */
        private const val LOCATE =
            "Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`. " +
                "Positions from search results or compiler errors can be passed as they are. "

        /**
         * 按位置定位的三个工具共用：下结论前要知道的边界。每一条都对应一种实测出现过的误判——
         * 空结果当成「没人用」、认不出库里的名字当成没有、语言不支持还硬查、重写关系没查全、没标测试就当正式代码。
         */
        private const val LIMITS =
            "Before concluding: only what the IDE resolves statically is shown — uses through reflection, names built from strings, and generated code are not, " +
                "so an empty result does not mean unused. `unresolved` usually means the IDE lacks that library's SDK or dependency; " +
                "`language_not_supported` means fall back to your own tools; `overrides_incomplete` means check the type's interfaces yourself; " +
                "an entry without `in_test` is not proven to be production code."

        /**
         * 五个工具的说明，写法约定：
         * - 固定四块，按顺序：什么时候用、比自带的办法强在哪 → 怎么定位 → 能拿到什么（只点 AI 要据此行动的标记，
         *   字段名一看就懂的不解释）→ 下结论前注意什么（只留防误判的要点）。实测里模型读完只讲结果格式的长说明，
         *   知道它能干什么，却想不起在哪个时刻该用它，转头就用了文字搜索；所以触发时刻和理由放最前，篇幅压短。
         * - 「强在哪」写实测里真正赢的地方：走 IDE 自己的索引，CLI 那边不用装语言服务器（CLI 自带的语言服务器
         *   工具在 Kotlin 等语言上常常起不来）、认得出每处指的是谁、标出注释和测试里的用法。
         * - 三个 CLI（Claude Code、Codex、Pi）共用同一份说明：只说「文字搜索」「从头读文件」这类通用办法，
         *   不点任何一家自带工具或扩展的名字；也不提别的 MCP 服务的工具（见 `CodeMcpProtocolTest`）。
         */
        fun tools(): JsonArray = JsonArray().apply {
            add(tool(
                FIND_REFERENCES,
                "Use it before changing a function, method, type, field, variable, or constant, and when reviewing or debugging code that uses it. " +
                    "Unlike text search, which only matches names that look alike, it resolves each usage to the symbol it really means through the IDE's Find Usages index; " +
                    "nothing needs to be installed on your side. " +
                    LOCATE +
                    "Returns each usage with its line text and the function or class it sits in, plus the related `tests` (and `tested_code` when it is itself a test). " +
                    "Marks: `in_comment`, `in_test`, `access` (read or write), `via_alias` (through a renaming import), and `references_via_overridden` " +
                    "(calls through an interface or base method it implements, which may run this code too). " +
                    "Framework calls are marked `implicit_usage` only where the IDE recognizes them, so a missing mark proves nothing. " +
                    "Mentions in files the IDE cannot analyze are listed as `unanalyzed_mentions`; check those yourself. " +
                    LIMITS,
            ))
            add(tool(
                CALL_HIERARCHY,
                "Use it before changing a function or method, and when tracing how a behavior is reached. " +
                    "Unlike text search, which only finds lines that mention the name, it follows real calls up (`direction: callers`, default 3 levels) " +
                    "or down (`callees`, default 1), including calls through interfaces, base methods, and renaming imports; nothing needs to be installed on your side. " +
                    LOCATE +
                    "Every node carries its file, line, and column, so any node can be queried again. " +
                    "Marks: `via` (called through an interface or base method — check which object is actually passed), " +
                    "`referenced_without_calling` (only passed as a value, such as a callback; not walked further), " +
                    "and `implicit_usage` (a framework calls it, so the chain may end there and still be in use). " +
                    "Callers in files the IDE cannot analyze are listed as `unanalyzed_mentions`; nodes marked `not_expanded` or `unanalyzed_not_checked` " +
                    "were cut off by time or size — query them again if they matter. " +
                    LIMITS,
            ) {
                add("direction", JsonObject().apply {
                    addProperty("type", "string")
                    add("enum", JsonArray().apply { add("callers"); add("callees") })
                    addProperty("description", "callers: who calls it; callees: what it calls and uses.")
                })
                add("depth", JsonObject().apply {
                    addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", MAX_DEPTH)
                    addProperty("description", "Levels to expand. Default 3 for callers, 1 for callees.")
                })
            })
            add(tool(
                TYPE_HIERARCHY,
                "Use it before changing a method signature, an interface, or a base class, and to find which implementation can actually run. " +
                    "A declaration names only its direct parents; this walks the whole inheritance through the IDE's index, " +
                    "up (`direction: supers`: what it overrides, implements, or extends) or down (`implementations`: what overrides, implements, or extends it). " +
                    "Members that override or implement each other must change together. " +
                    LOCATE +
                    LIMITS,
            ) {
                add("direction", JsonObject().apply {
                    addProperty("type", "string")
                    add("enum", JsonArray().apply { add("supers"); add("implementations") })
                    addProperty("description", "supers: what it overrides, implements, or extends; implementations: what overrides, implements, or extends it.")
                })
            })
            add(outlineTool())
            add(briefTool())
        }

        /**
         * 设计交底：写法同上面四块的约定。触发时刻是「改已有代码或新增同类之前」，强在哪是「顺着已有设计扩展、
         * 不加特例」；它只给名字和位置，参照实现要智能体自己读，说明里写明。三种状态各说一句该怎么做，
         * 免得 `none` 被当成出错、`incomplete` 被当成没有设计。不带 [LIMITS]：那几条讲的是引用结果的标记，交底单里没有。
         */
        private fun briefTool() = tool(
            DESIGN_BRIEF,
            "Use it before changing existing code or adding something similar to what already exists, so your change follows the project's existing design instead of adding a special case. " +
                "It finds, from the IDE index, which design the code belongs to: the contract it implements, its sibling implementations, the one most worth following, where siblings are registered, and their tests. " +
                LOCATE +
                "Point it at the code you will change, or at any existing sibling or their shared interface when adding a new one. " +
                "Returns names and positions only; read the reference implementation yourself. " +
                "`status: none` means no design was found, so proceed as usual; `by_naming` means siblings were inferred from file names; `incomplete` means the search was cut off by time.",
        )

        /**
         * 文件大纲：先纵观一个文件、决定从哪下手的第一层。写法同上面四块的约定；它不替代阅读——要改、要下结论的代码
         * 照样完整读（用户定的），说明里写明这一点，免得智能体看完大纲就跳过细读。和另外三个工具不同，它不定位符号，
         * 所以参数只有文件和条数上限，不带位置说明和「分析不了的文件」那一栏。
         */
        private fun outlineTool() = JsonObject().apply {
            addProperty("name", FILE_OUTLINE)
            addProperty(
                "description",
                "Use it first when you open an unfamiliar or long file, instead of reading it top to bottom, to decide where to look. " +
                    "It comes from the IDE's structure view: nothing needs to be installed on your side, and it works while the IDE is still indexing " +
                    "(then without parents, marked `supers_skipped`). " +
                    "Returns each declaration as a tree with its signature, kind, line, column, and end line; types also list the parents they declare (`supers`) with file and line. " +
                    "Pass any entry's `line`, `column`, and plain name as `symbol` to `find_references`, `call_hierarchy`, or `type_hierarchy`. " +
                    "It is an overview, not the code: read in full whatever you will change or draw a conclusion about. " +
                    "Inherited members and local variables are not listed, and missing `supers` does not mean there are no parents. " +
                    "Answers `language_not_supported` for file types without a structure view.",
            )
            add("inputSchema", JsonObject().apply {
                addProperty("type", "object"); addProperty("additionalProperties", false)
                add("properties", JsonObject().apply {
                    add("file", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "File path, relative to the project root or absolute.")
                    })
                    add("max_results", JsonObject().apply {
                        addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", CodeQuery.MAX_LIMIT)
                        addProperty("description", "Upper bound on returned nodes. Default ${CodeQuery.MAX_LIMIT}; nodes beyond it set truncated=true.")
                    })
                })
                add("required", JsonArray().apply { add("file") })
            })
            addToolHints()
        }

        /**
         * 每个工具共有的提示：只读；并要求 Claude Code 直接加载，不藏到工具搜索后面。
         * Claude Code 默认把外接工具一律延迟加载，模型要先搜索才看得到说明：实测里 Claude 因此跳过这几个工具，
         * 或用文本搜索找到调用处就先改了、事后才查。`anthropic/alwaysLoad` 是它认的工具级标记（用户在配置里
         * 对整个服务写 `alwaysLoad: false` 时仍以用户为准）；终端启动时 `claudeIdeaMcpConfig` 也在服务级写了
         * `alwaysLoad: true`，两处任一生效即可。Pi 不认这个标记，由 `pi-imux-mcp.js` 注册时设 `exposure: "direct"`。
         * Codex 也不认：它把外接 MCP 工具一律放在工具搜索后面，由终端启动参数给该服务写
         * `omit_tools_from = ["deferred"]` 解决（见 `ideaMcpCliArgument`）。
         */
        private fun JsonObject.addToolHints() {
            add("annotations", JsonObject().apply { addProperty("readOnlyHint", true) })
            add("_meta", JsonObject().apply { addProperty("anthropic/alwaysLoad", true) })
        }

        private fun tool(name: String, description: String, extra: JsonObject.() -> Unit = {}) = JsonObject().apply {
            addProperty("name", name)
            addProperty("description", description)
            add("inputSchema", JsonObject().apply {
                addProperty("type", "object"); addProperty("additionalProperties", false)
                add("properties", JsonObject().apply {
                    add("file", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "File path, relative to the project root or absolute.")
                    })
                    add("line", JsonObject().apply {
                        addProperty("type", "integer"); addProperty("minimum", 1)
                        addProperty("description", "1-based line where the symbol is declared or used.")
                    })
                    add("symbol", JsonObject().apply {
                        addProperty("type", "string")
                        addProperty("description", "Name of the symbol as written on that line. Preferred over column.")
                    })
                    add("column", JsonObject().apply {
                        addProperty("type", "integer"); addProperty("minimum", 1)
                        addProperty("description", "1-based column of the symbol name. Used alone when symbol is omitted; together with symbol it picks among several occurrences of that name on the line (e.g. two overloads), nearest first.")
                    })
                    if (name == DESIGN_BRIEF) {
                        add("max_results", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", BRIEF_MAX_LIMIT)
                            addProperty("description", "Upper bound on siblings listed per design. Default $BRIEF_DEFAULT_LIMIT; member_count still gives how many were found, counting at most $DESIGN_IMPLEMENTATION_LIMIT.")
                        })
                    } else {
                        add("include_libraries", JsonObject().apply {
                            addProperty("type", "boolean")
                            addProperty("description", "Also include dependencies and SDKs: usages inside them, and library callees (by default only counted in library_callees_omitted). Default false: project sources only.")
                        })
                        add("max_results", JsonObject().apply {
                            addProperty("type", "integer"); addProperty("minimum", 1); addProperty("maximum", CodeQuery.MAX_LIMIT)
                            addProperty("description", "Upper bound on returned entries. Default ${CodeQuery.DEFAULT_LIMIT}; results beyond it set truncated=true.")
                        })
                    }
                    extra()
                })
                add("required", JsonArray().apply {
                    add("file"); add("line")
                    if (name == CALL_HIERARCHY || name == TYPE_HIERARCHY) add("direction")
                })
            })
            addToolHints()
        }
    }
}

private fun JsonObject.positiveInt(key: String): Int? {
    val value = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } ?: return null
    val number = value.asDouble
    return if (number >= 1 && number == Math.floor(number) && number <= Int.MAX_VALUE) number.toInt() else null
}

private fun JsonObject.bool(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
