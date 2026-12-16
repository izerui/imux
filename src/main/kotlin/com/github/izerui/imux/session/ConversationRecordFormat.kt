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

    /** 已取出文字的 user 消息是不是 CLI 注入的、不算用户说的话。 */
    fun isInjectedUserText(text: String): Boolean

    /** 终端里不显示的元消息。 */
    fun hiddenFromTerminal(root: JsonObject, role: String): Boolean

    /** 压缩上下文后生成的摘要消息（以 user 身份写入，但不是用户说的话）。 */
    fun isCompactSummary(root: JsonObject, role: String): Boolean

    companion object {
        fun forAgent(agent: AgentType): ConversationRecordFormat =
            when (agent) {
                AgentType.CLAUDE -> ClaudeConversationFormat
                AgentType.CODEX -> CodexConversationFormat
                AgentType.PI -> PiConversationFormat
            }
    }
}

internal object ClaudeConversationFormat : ConversationRecordFormat {
    /** Claude 只认对话行：api-request-blob 是发给模型的请求内容，会把已有消息再抄一遍（没有 type 的旧行照常读）。 */
    private val TRANSCRIPT_LINE_TYPES = setOf(null, "user", "assistant")

    override fun messageOf(root: JsonObject): JsonObject? =
        root.takeIf { it.stringValue("type") in TRANSCRIPT_LINE_TYPES }?.getAsJsonObject("message")

    override fun isInjectedUserText(text: String): Boolean = false

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean =
        role == "user" && root.get("isMeta")?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    override fun isCompactSummary(root: JsonObject, role: String): Boolean =
        role == "user" && root.get("isCompactSummary")?.takeIf { it.isJsonPrimitive }?.asBoolean == true
}

internal object CodexConversationFormat : ConversationRecordFormat {
    /** Codex 把 AGENTS.md 作为一条 user 消息注入会话开头，它不是用户说的话。 */
    private const val AGENTS_INSTRUCTIONS_PREFIX = "# AGENTS.md instructions"

    override fun messageOf(root: JsonObject): JsonObject? =
        root.takeIf { it.stringValue("type") == "response_item" }?.getAsJsonObject("payload")

    override fun isInjectedUserText(text: String): Boolean = text.startsWith(AGENTS_INSTRUCTIONS_PREFIX)

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean = false

    override fun isCompactSummary(root: JsonObject, role: String): Boolean = false
}

internal object PiConversationFormat : ConversationRecordFormat {
    override fun messageOf(root: JsonObject): JsonObject? = root.getAsJsonObject("message")

    override fun isInjectedUserText(text: String): Boolean = false

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean = false

    override fun isCompactSummary(root: JsonObject, role: String): Boolean = false
}

private fun JsonObject.stringValue(key: String): String? =
    get(key)
        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
        ?.asString
