package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject

/**
 * 一家会话记录里「对话」长什么样：哪一行是消息、哪些消息不是用户说的话。
 *
 * 读会话正文（[transcriptMessage]）的上层代码只调这里，不点名智能体；新增智能体时在 [forAgent]
 * 的穷举 `when` 里补一家，编译器会逼着补全。各家规则从原来的 `transcriptMessage` 原样搬来。
 */
internal interface ConversationRecordFormat {
    /** 这一行里的消息对象；不是对话行返回 null。 */
    fun messageOf(root: JsonObject): JsonObject?

    /** CLI 明确写入的输入渠道。不能据此推断操作者身份或授权。 */
    fun inputOrigin(root: JsonObject): String? = null

    /** 已取出文字的 user 消息是不是 CLI 注入的、不算用户说的话。 */
    fun isInjectedUserText(text: String): Boolean

    /** 终端里不显示的元消息。 */
    fun hiddenFromTerminal(root: JsonObject, role: String): Boolean

    /** 压缩上下文后生成的摘要消息（以 user 身份写入，但不是用户说的话）。 */
    fun isCompactSummary(root: JsonObject, role: String): Boolean

    /**
     * 助手消息被记录明确标为过程说明、不是这一轮的回复（Codex 的 `phase: commentary`）。
     * 没有这种标注的家一律为否；手机桥接的解码器按同一标记认（TranscriptDecoders）。
     */
    fun isProgressNote(root: JsonObject, role: String): Boolean

    /**
     * 用户消息里带着读不出文字的附件（图片、文件等），不算工具结果。只有附件没有文字时，这条消息仍是用户发的一轮，
     * 读对话时用占位顶替正文（见 [transcriptMessage] 的 `attachmentOnlyPlaceholder`），不能丢。
     */
    fun hasUserAttachment(message: JsonObject): Boolean

    /** 记录是树（每行有自己的 id 与父 id，`/tree` 分支）时的两个键名；线性记录为 null。 */
    val treeKeys: TreeKeys?

    /** 树形记录里不参与建树、按线性接收的行类型。 */
    fun isLinearRecordType(type: String?): Boolean

    /**
     * 原始行是不是工具调用记录（只看字面，不解析 JSON）。
     * Claude 与 Pi 把工具调用放在助手记录的内容块里（同一条记录前面可能还有一段说明文字），
     * Codex 则是独立的 `*_call` 记录（function_call、custom_tool_call、web_search_call……）。
     */
    fun isToolCallLine(line: String): Boolean

    companion object {
        fun forAgent(agent: AgentType): ConversationRecordFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeConversationFormat
                AgentType.CODEX -> CodexConversationFormat
                AgentType.PI -> PiConversationFormat
                AgentType.FREEHAND -> FreehandConversationFormat
            }
    }
}

internal object ClaudeConversationFormat : ConversationRecordFormat {
    override fun inputOrigin(root: JsonObject): String? {
        val origin = root.get("origin")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return when (origin.stringValue("kind")) {
            "human" -> "cli_input"
            "plugin" -> if (origin.stringValue("name") == "imux-inbox") "imux_inbox" else "plugin"
            else -> null
        }
    }

    /** Claude 只认对话行：api-request-blob 是发给模型的请求内容，会把已有消息再抄一遍（没有 type 的旧行照常读）。 */
    private val TRANSCRIPT_LINE_TYPES = setOf(null, "user", "assistant")

    override fun messageOf(root: JsonObject): JsonObject? =
        root.takeIf { it.stringValue("type") in TRANSCRIPT_LINE_TYPES }?.getAsJsonObject("message")

    override fun isInjectedUserText(text: String): Boolean = false

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean =
        role == "user" && root.get("isMeta")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    override fun isCompactSummary(root: JsonObject, role: String): Boolean =
        role == "user" && root.get("isCompactSummary")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    override fun isProgressNote(root: JsonObject, role: String): Boolean = false

    /** 用户内容块里除了文字和工具结果（`tool_result`，工具回给模型的，不是用户发的）之外的，如 `image`、`document`。 */
    override fun hasUserAttachment(message: JsonObject): Boolean = message.hasBlockOutside("text", "tool_result")

    override val treeKeys = TreeKeys("uuid", "parentUuid")

    override fun isLinearRecordType(type: String?): Boolean = false

    override fun isToolCallLine(line: String): Boolean = line.contains("\"type\":\"tool_use\"")
}

internal object CodexConversationFormat : ConversationRecordFormat {
    /** Codex 把 AGENTS.md 作为一条 user 消息注入会话开头，它不是用户说的话。 */
    private const val AGENTS_INSTRUCTIONS_PREFIX = "# AGENTS.md instructions"

    override fun messageOf(root: JsonObject): JsonObject? =
        root.takeIf { it.stringValue("type") == "response_item" }?.getAsJsonObject("payload")

    override fun isInjectedUserText(text: String): Boolean = text.startsWith(AGENTS_INSTRUCTIONS_PREFIX)

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean = false

    override fun isCompactSummary(root: JsonObject, role: String): Boolean = false

    override fun isProgressNote(root: JsonObject, role: String): Boolean =
        role == "assistant" && messageOf(root)?.stringValue("phase") == "commentary"

    /** 用户消息只有 `input_text` 是文字，`input_image` 等都算附件；工具输出是单独的记录，不在用户消息里。 */
    override fun hasUserAttachment(message: JsonObject): Boolean = message.hasBlockOutside("input_text")

    /** 线性记录，不建树。 */
    override val treeKeys: TreeKeys? = null

    override fun isLinearRecordType(type: String?): Boolean = false

    private val TOOL_CALL = Regex(""""payload":\{"type":"[a-z_]+_call"""")

    /** 记录头部之后的正文可能很长，只在前面这么多个字符里找 payload 类型。 */
    private const val RECORD_HEAD_CHARS = 200

    override fun isToolCallLine(line: String): Boolean = TOOL_CALL.containsMatchIn(line.take(RECORD_HEAD_CHARS))
}

internal object PiConversationFormat : ConversationRecordFormat {
    override fun messageOf(root: JsonObject): JsonObject? = root.getAsJsonObject("message")

    override fun isInjectedUserText(text: String): Boolean = false

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean = false

    override fun isCompactSummary(root: JsonObject, role: String): Boolean = false

    override fun isProgressNote(root: JsonObject, role: String): Boolean = false

    /** 用户内容块除 `text` 外都算附件（如 `image`）；工具结果另记为 `toolResult` 角色，不在用户消息里。 */
    override fun hasUserAttachment(message: JsonObject): Boolean = message.hasBlockOutside("text")

    override val treeKeys = TreeKeys("id", "parentId")

    /** 会话头那一行（`type=session`）不是树节点。 */
    override fun isLinearRecordType(type: String?): Boolean = type == "session"

    override fun isToolCallLine(line: String): Boolean = line.contains("\"type\":\"toolCall\"")
}

/** 内容是块数组，且有类型不在 [textTypes] 里的块。 */
private fun JsonObject.hasBlockOutside(vararg textTypes: String): Boolean {
    val content = get("content")?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
    return content.any { block -> block.isJsonObject && block.asJsonObject.stringValue("type").let { it != null && it !in textTypes } }
}

/** 树形会话记录里每行自己的 id 与父 id 的键名。 */
internal data class TreeKeys(val id: String, val parent: String)

private fun JsonObject.stringValue(key: String): String? =
    get(key)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString
