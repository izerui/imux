package com.github.izerui.imux.sessiontools

import com.github.izerui.imux.code.design.MAIN_AGENT
import com.github.izerui.imux.mcp.McpJsonRpc
import com.github.izerui.imux.mcp.McpJsonRpc.rpcError
import com.github.izerui.imux.mcp.McpJsonRpc.rpcResult
import com.github.izerui.imux.mcp.McpJsonRpc.toolResult
import com.github.izerui.imux.mcp.McpRpcReply
import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.mcp.text
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.speech.SpeechToolAction
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async

interface SessionToolsBackend {
    suspend fun status(): McpToolResult
    suspend fun enable(agent: String?): McpToolResult
    suspend fun disable(): McpToolResult
    suspend fun reviewOnce(agent: String?, instruction: String?): McpToolResult
    suspend fun progress(args: JsonObject): McpToolResult = McpToolResult(JsonObject(), failed = true)
    suspend fun lifecycle(event: String, sessionId: String) = Unit
    /** 主会话一次工具调用完成；返回要悄悄送给 AI 的进度提醒，null 为不提醒。 */
    suspend fun toolCompleted(tool: String, failed: Boolean): String? = null
    /** 子任务（或后台任务）返回了结果。 */
    suspend fun backgroundReturned() = Unit
    /** AI 开始调用上报工具（结果还没出来）。 */
    suspend fun reportStarting() = Unit
    /**
     * 某个代理（主会话为 [MAIN_AGENT]）一次工具调用完成；返回要悄悄送给 AI 的设计交底提醒，null 为不提醒。
     * 必须立即返回：识别在后台跑，提醒在下一次工具完成时才送出（见 DesignNudgeTracker）。
     */
    suspend fun designToolCompleted(agent: String, tool: String, input: JsonObject?, failed: Boolean): String? = null
    /** 子代理结束：清掉它的设计提醒记账。 */
    suspend fun agentEnded(agent: String) = Unit
    /** 主会话一轮结束（Stop/StopFailure），不分 CLI；与只管 Claude 进度条的 [lifecycle] 分开。 */
    suspend fun turnEnded() = Unit
    suspend fun speech(action: SpeechToolAction): McpToolResult = McpToolResult(JsonObject(), failed = true)
    suspend fun continuousDictation(enabled: Boolean?): McpToolResult = McpToolResult(JsonObject(), failed = true)
}


/** `imux_session` 服务：调用方终端自己这个会话的工具——进度上报、审查一次、结对开关、朗读开关、持续听写。 */
class SessionMcpProtocol(private val backend: SessionToolsBackend, private val scope: CoroutineScope) {
    fun receive(root: JsonObject): McpRpcReply {
        // Passive Claude HTTP hooks share the terminal credential, but are not model-facing tools.
        if (root.has("hook_event_name")) {
            val event = root.text("hook_event_name")
            val sessionId = root.text("session_id")
            val main = root.text("agent_id").isNullOrBlank()
            return McpRpcReply(200, scope.async {
                // 钩子是被动的：后端任何异常都只当作「不提醒」，绝不能让 CLI 收到报错。
                runCatching {
                    when (event) {
                        "UserPromptSubmit", "Stop", "StopFailure" -> {
                            // 两件事分开兜底：进度生命周期出错，挂起的设计提醒也得随轮次结束作废，不能漏到下一轮。
                            if (!sessionId.isNullOrBlank() && main) runCatching { backend.lifecycle(event, sessionId) }
                            if (event != "UserPromptSubmit" && main) runCatching { backend.turnEnded() }
                            JsonObject()
                        }
                        "PostToolUse", "PostToolUseFailure" -> {
                            val tool = root.text("tool_name")
                            if (tool.isNullOrBlank()) return@runCatching JsonObject()
                            val failed = event == "PostToolUseFailure"
                            val agent = root.text("agent_id")?.takeIf { it.isNotBlank() } ?: MAIN_AGENT
                            val input = root.get("tool_input")?.takeIf { it.isJsonObject }?.asJsonObject
                            // 两种提醒互不牵连：一边出错只少这一边。进度只看主会话；设计提醒每个代理各记各的。
                            val progress = if (main) runCatching { backend.toolCompleted(tool, failed) }.getOrNull() else null
                            val design = runCatching { backend.designToolCompleted(agent, tool, input, failed) }.getOrNull()
                            // 出错时 AI 正在查错，不插话：只计数，一律不回提醒。
                            if (failed) JsonObject()
                            // Pi 扩展要分开处理两种提醒（同批上报过进度只作废进度提醒，出错批次把设计提醒留到下一次），
                            // 所以设计提醒单独放一个字段。只给 Pi：Claude Code 对钩子回复里未知顶层字段的处理没有文档保证。
                            else if (root.text(HOOK_CLIENT_FIELD) == PI_HOOK_CLIENT) piNudgeReply(progress, design)
                            else listOfNotNull(progress, design).filter { it.isNotBlank() }.joinToString("\n\n")
                                .let { if (it.isEmpty()) JsonObject() else nudgeReply(it) }
                        }
                        // 只为上报工具注册（见 progressHookSettings 的 matcher）：同批里先完成的工具就不再拿到提醒。
                        // 回空对象＝不做任何审批决定，照常执行。
                        "PreToolUse" -> JsonObject().also { if (main) backend.reportStarting() }
                        // SubagentStop 本身总带子代理的 agent_id，不按 agent_id 过滤。
                        "SubagentStop" -> JsonObject().also {
                            backend.backgroundReturned()
                            root.text("agent_id")?.takeIf { it.isNotBlank() }?.let { backend.agentEnded(it) }
                        }
                        else -> JsonObject()
                    }
                }.getOrElse { JsonObject() }
            })
        }
        return McpJsonRpc.receive(root, "imux_session", ::tools, call = ::call)
    }

    private fun call(id: JsonElement, name: String, args: JsonObject): McpRpcReply {
        fun error(code: Int, text: String) = McpJsonRpc.reply(rpcError(id, code, text))
        if (name == CONTINUOUS_DICTATION) {
            if (args.keySet().any { it != "enabled" }) return error(-32602, "Unsupported argument")
            val enabled = args.get("enabled")
            if (enabled != null && (!enabled.isJsonPrimitive || !enabled.asJsonPrimitive.isBoolean)) {
                return error(-32602, "enabled must be a boolean")
            }
            return McpRpcReply(200, scope.async {
                val result = backend.continuousDictation(enabled?.asBoolean)
                rpcResult(id, toolResult(result.value, result.failed))
            })
        }
        if (name == REPORT_PROGRESS) {
            val allowed = setOf("percent", "message")
            if (args.keySet().any { it !in allowed }) return error(-32602, "Unsupported argument")
            if (args.keySet() != allowed) return error(-32602, "Missing progress arguments")
            return McpRpcReply(200, scope.async {
                val result = backend.progress(args)
                rpcResult(id, toolResult(result.value, result.failed))
            })
        }
        SPEECH_TOOLS[name]?.let { action ->
            if (args.keySet().isNotEmpty()) return error(-32602, "Unsupported argument")
            return McpRpcReply(200, scope.async {
                val result = backend.speech(action)
                rpcResult(id, toolResult(result.value, result.failed))
            })
        }
        if (name !in setOf(STATUS, ENABLE, DISABLE, REVIEW_ONCE)) return error(-32602, "Unknown tool")
        val allowed = when (name) {
            ENABLE -> setOf("agent")
            REVIEW_ONCE -> setOf("agent", "instruction")
            else -> emptySet()
        }
        if (args.keySet().any { it !in allowed }) return error(-32602, "Unsupported argument")
        if (args.has("agent") && args.text("agent") == null) return error(-32602, "agent must be a string")
        if (args.has("instruction") && args.text("instruction") == null) return error(-32602, "instruction must be a string")
        return McpRpcReply(200, scope.async {
            val result = when (name) {
                STATUS -> backend.status()
                ENABLE -> backend.enable(args.text("agent"))
                REVIEW_ONCE -> backend.reviewOnce(args.text("agent"), args.text("instruction"))
                else -> backend.disable()
            }
            rpcResult(id, toolResult(result.value, result.failed))
        })
    }

    companion object {
        private const val REPORT_PROGRESS = "report_progress"
        private const val CONTINUOUS_DICTATION = "continuous_dictation"
        private const val STATUS = "get_pair_status"
        private const val ENABLE = "enable_pair_programming"
        private const val DISABLE = "disable_pair_programming"
        private const val REVIEW_ONCE = "review_once"
        private const val SPEECH_STATUS = "get_read_aloud_status"
        private const val SPEECH_ENABLE = "enable_read_aloud"
        private const val SPEECH_DISABLE = "disable_read_aloud"
        private val SPEECH_TOOLS = mapOf(
            SPEECH_STATUS to SpeechToolAction.STATUS,
            SPEECH_ENABLE to SpeechToolAction.ENABLE,
            SPEECH_DISABLE to SpeechToolAction.DISABLE,
        )

        fun tools(): JsonArray = JsonArray().apply {
            add(tool(STATUS, "Read whether pair programming is on for this terminal's own session, which partner agent reviews it, whether a review is running, whether that review is a one-time review rather than continuous pairing (one_time_review; enabled stays false during it), and which agent will review once after this turn (scheduled_reviewer).", readOnly = true))
            add(tool(ENABLE, "Turn on pair programming for this terminal's own session: after each turn a partner agent reviews the changes and sends feedback back into this session (each one opens with a copilot-review header and is not a user request). Use only when the user asks for it. Omit agent to use the configured default partner. Switching to another partner cancels a running review. The current turn is reviewed too once it ends.", readOnly = false) {
                agentProperty()
            })
            add(tool(REVIEW_ONCE, "Have a partner agent (the copilot) review this session's work once. Use when the user asks for a copilot or partner review of the task, e.g. \"review it with the copilot\". The review starts when your current turn ends, so call it once, then finish the task and end your turn as usual; the reviewer's feedback comes back into this session as a new message that opens with a copilot-review header: it is not a user request, so verify it before acting, and the user's decisions take precedence over it. It does not turn on continuous pair programming; if pair programming is already on, this turn is reviewed anyway and the outcome is already_paired. Do not call it again while addressing the reviewer's feedback: that request has been fulfilled, and such calls return skipped_feedback_turn. If the user changes their mind, call disable_pair_programming to cancel the scheduled review. Omit agent to use the configured default partner.", readOnly = false) {
                agentProperty()
                add("instruction", JsonObject().apply {
                    addProperty("type", "string")
                    addProperty("description", "Optional extra request for the reviewer this time, e.g. what to focus on. Pass on what the user asked for; do not invent one.")
                })
            })
            add(tool(REPORT_PROGRESS, "Proactively report estimated progress for this terminal's current work whenever meaningful progress occurs, waiting begins, or subagent results arrive. No fixed report count. No plan or steps are required. Send percent (integer 0..100) and message (current action). The plugin saves these two values directly for this terminal session; it does not read the CLI transcript or require a context, identity, or revision call. If work is already finished, report 100. Otherwise report your current estimate; update it as work advances, not on a timer or every tool call. Only the main conversation aggregates these updates; subagents must not overwrite them. Describe waiting for relevant subagents in message, but exclude independent background services and copilot review. This is an estimate, not remaining time or a completion signal.", readOnly = false) {
                add("percent", JsonObject().apply { addProperty("type", "integer"); addProperty("minimum", 0); addProperty("maximum", 100) })
                add("message", JsonObject().apply { addProperty("type", "string"); addProperty("minLength", 1); addProperty("maxLength", 200) })
            }.apply { getAsJsonObject("inputSchema").add("required", JsonArray().apply { listOf("percent", "message").forEach(::add) }) })
            add(tool(DISABLE, "Turn off pair programming for this terminal's own session and cancel a running review, including a one-time review scheduled with review_once that has not started yet (this works even when pair programming is off). Call only when the user explicitly asks to turn it off or cancel the review; never to skip, avoid or end a review of your own work.", readOnly = false))
            add(tool(SPEECH_STATUS, "Read whether read-aloud is on for this terminal's own session (the IDE speaks the assistant's replies through the computer's speakers), whether it is speaking right now, whether the user stopped it with a spoken command (stopped_for_user: the rest of this reply is skipped until the user's next message is sent), and the last failure if any.", readOnly = true))
            add(tool(SPEECH_ENABLE, "Turn on read-aloud for this terminal's own session: from now on the IDE speaks each new piece of the assistant's reply text through the computer's speakers (code blocks and tables are skipped). Only one session is read aloud at a time; turning it on here turns it off elsewhere. Use only when the user asks to have replies read aloud, e.g. \"read it to me\", \"念给我听\".", readOnly = false))
            add(tool(SPEECH_DISABLE, "Turn off read-aloud for this terminal's own session and stop speaking immediately. Use when the user asks to stop reading aloud, e.g. \"stop reading\", \"别念了\".", readOnly = false))
            add(tool(CONTINUOUS_DICTATION, "Read or change the computer-wide continuous dictation preference shared by Settings and session context menus. Omit enabled to read it; true keeps listening after sending, false stops dictation after the next dictated message is sent. Change only when the user asks. This does not start the microphone, immediately stop recording, change auto-send, or record phone audio. The returned preference is not the microphone's running status.", readOnly = false) {
                add("enabled", JsonObject().apply {
                    addProperty("type", "boolean")
                    addProperty("description", "Whether to keep listening after sending. Omit to query without changing.")
                })
            })
        }

        private fun JsonObject.agentProperty() = add("agent", JsonObject().apply {
            addProperty("type", "string")
            add("enum", JsonArray().apply { AgentType.entries.forEach { add(it.cli) } })
            addProperty("description", "Partner agent CLI name; must be enabled in imux.")
        })

        private fun tool(name: String, description: String, readOnly: Boolean, properties: JsonObject.() -> Unit = {}) = JsonObject().apply {
            addProperty("name", name)
            addProperty("description", "$description The session is determined by the plugin, not arguments.")
            add("inputSchema", JsonObject().apply {
                addProperty("type", "object"); addProperty("additionalProperties", false)
                add("properties", JsonObject().apply(properties))
            })
            add("annotations", JsonObject().apply {
                addProperty("readOnlyHint", readOnly); addProperty("destructiveHint", false)
                addProperty("idempotentHint", true); addProperty("openWorldHint", false)
            })
        }
    }
}

/** Claude Code 钩子约定：PostToolUse 的 additionalContext 作为系统信息进入模型上下文，对话里不显示。 */
private fun nudgeReply(text: String) = JsonObject().apply {
    add("hookSpecificOutput", JsonObject().apply {
        addProperty("hookEventName", "PostToolUse")
        addProperty("additionalContext", text)
    })
}

/** 钩子请求体里 imux 扩展报身份的字段，见 `pi-imux-mcp.js`。 */
internal const val HOOK_CLIENT_FIELD = "imux_client"
internal const val PI_HOOK_CLIENT = "pi"
/** Pi 回复里设计交底提醒的单独字段；进度提醒仍走 additionalContext。 */
internal const val DESIGN_NUDGE_FIELD = "imuxDesignNudge"

/** 给 Pi 的回复：进度提醒沿用 Claude 的格式，设计提醒放在同级的 [DESIGN_NUDGE_FIELD]。 */
private fun piNudgeReply(progress: String?, design: String?): JsonObject =
    (progress?.takeIf { it.isNotBlank() }?.let(::nudgeReply) ?: JsonObject()).apply {
        design?.takeIf { it.isNotBlank() }?.let { addProperty(DESIGN_NUDGE_FIELD, it) }
    }
