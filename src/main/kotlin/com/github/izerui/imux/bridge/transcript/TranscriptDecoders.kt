package com.github.izerui.imux.bridge.transcript

import com.github.izerui.imux.bridge.core.SessionEvent
import com.github.izerui.imux.bridge.json.flag
import com.github.izerui.imux.bridge.json.obj
import com.github.izerui.imux.bridge.json.objects
import com.github.izerui.imux.bridge.json.string
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant

/**
 * 把会话记录的一行解成桥接事件。全文保留，不截断、不压缩换行——
 * 这正是不能复用导航索引解析的原因（它为悬停卡片截断并压平了正文）。
 */
fun interface TranscriptDecoder {
    fun decode(line: String): List<SessionEvent>
}

object TranscriptDecoders {
    fun forAgent(agentType: AgentType): TranscriptDecoder =
        when (agentType) {
            AgentType.CLAUDE -> ClaudeTranscriptDecoder
            AgentType.CODEX -> CodexTranscriptDecoder
            AgentType.PI -> PiTranscriptDecoder
            AgentType.FREEHAND -> FreehandTranscriptDecoder
        }
}

object ClaudeTranscriptDecoder : TranscriptDecoder {
    override fun decode(line: String): List<SessionEvent> {
        val root = parseObject(line) ?: return emptyList()
        // 后台任务在主会话忙时结束：通知先排进队列，这一刻任务已经结束
        if (root.string("type") == "queue-operation") return listOfNotNull(root.string("content")?.let(::backgroundEnded))
        if (root.string("type") == "attachment") return if (root.flag("isSidechain")) emptyList() else listOfNotNull(midTurnInput(root.obj("attachment")))
        // 只认对话行：api-request-blob 等是 Claude Code 记下的发给模型的请求内容，会把已有消息（含中断标记）再抄一遍
        if (root.string("type") !in CLAUDE_MESSAGE_TYPES) return emptyList()
        // 子代理、注入的元数据与压缩摘要都不是这条会话里人和助手说的话
        if (root.flag("isSidechain") || root.flag("isMeta") || root.flag("isCompactSummary")) return emptyList()
        val message = root.obj("message") ?: return emptyList()
        // Claude Code 恢复会话时给没回答的那一轮补的占位 “No response requested.”（model 为 <synthetic>）不是回复；
        // 同为合成消息的 API 报错（isApiErrorMessage）照常转发，手机上才知道这一轮失败了
        if (message.string("model") == "<synthetic>" && !root.flag("isApiErrorMessage")) return emptyList()
        val content = message.get("content") ?: return emptyList()
        return when (message.string("role")) {
            "user" -> backgroundStarted(root, content) + toolResults(root, content) + userEvents(content, humanOrigin(root))
            // 一条消息的各个块分行写入且都带 stop_reason；只在含正文的那一行标记结束，结论才在结束之前。
            // 除了还要调工具（tool_use、pause_turn），其余收尾都算本轮结束：end_turn 之外，
            // 输出超长截断、API 报错也会带着正文停下，漏标的话这一轮就没有结论发出
            "assistant" -> assistantEvents(content).let { events ->
                if (claudeTurnEnds(message.string("stop_reason")) && events.any { it is SessionEvent.AssistantText }) {
                    events + SessionEvent.TurnEnded
                } else {
                    events
                }
            }
            else -> emptyList()
        }
    }

    /**
     * 这条用户消息是不是从输入框提交的（人、副驾驶、手机）。Claude Code 在 `origin.kind` 里写明来源：
     * 输入是 `human`；后台任务通知、命令输出等是别的值或没有。不兼容 2.1.28 以前还没有这个字段的版本。
     * imux 不经输入框、由打包的 mod 交进来的（结对意见、会话传话、手机发来的话，见 `claude-mods/imux-inbox`）记成
     * `{kind: plugin, name: imux-inbox}`，与以前粘贴进输入框时一样算输入。
     */
    private fun humanOrigin(root: JsonObject): Boolean = inputOrigin(root.obj("origin"))

    private fun inputOrigin(origin: JsonObject?): Boolean =
        origin?.string("kind") == "human" || (origin?.string("kind") == "plugin" && origin.string("name") == com.github.izerui.imux.terminal.INBOX_MOD)

    /**
     * 这一轮进行中从输入框提交、被当场并入这一轮的话：Claude Code 不写 user 行，而是记一条
     * `queued_command` 附件（`commandMode: prompt`，`origin.kind: human`）。后台任务通知、
     * 其它代理发来的消息也走这种附件，但来源不是 human，不算输入。带图时 prompt 是内容块数组，只取文字。
     */
    private fun midTurnInput(attachment: JsonObject?): SessionEvent? {
        if (attachment?.string("type") != "queued_command" || attachment.string("commandMode") != "prompt") return null
        if (!inputOrigin(attachment.obj("origin"))) return null
        val prompt = attachment.get("prompt") ?: return null
        return plainText(prompt).trim().takeIf(String::isNotEmpty)?.let(SessionEvent::MidTurnUserText)
    }

    private fun userEvents(
        content: JsonElement,
        human: Boolean,
    ): List<SessionEvent> {
        if (content.isJsonPrimitive) return userText(content.asString, human)
        return blocks(content).flatMap { block ->
            when (block.string("type")) {
                "text" -> block.string("text")?.let { userText(it, human) }.orEmpty()
                else -> emptyList()
            }
        }
    }

    /**
     * 后台调用的结果：后台命令给出 `backgroundTaskId`，后台子代理给出 `agentId`（状态 `async_launched`），
     * 用 SendMessage 续跑已结束的子代理给出 `resumedAgentId`。
     * 前台（同步）子代理跑完给出 `agentId` 与 `status: completed`，解成 [SessionEvent.SubagentEnded]；
     * 前台子代理中途转后台（Ctrl+B）时结果是 `async_launched`，按后台子代理处理（见 hooks 文档 Agent 一节）。
     */
    private fun backgroundStarted(
        root: JsonObject,
        content: JsonElement,
    ): List<SessionEvent> {
        val result = root.obj("toolUseResult") ?: return emptyList()
        val toolUseId = blocks(content).firstOrNull { it.string("type") == "tool_result" }?.string("tool_use_id")
        result.string("backgroundTaskId")?.let { return listOf(SessionEvent.BackgroundStarted(it, toolUseId, result.string("description"))) }
        if (result.string("status") == "completed") result.string("agentId")?.let { return listOf(SessionEvent.SubagentEnded(it)) }
        val agentId =
            result.string("agentId")?.takeIf { result.string("status") == "async_launched" }
                ?: return listOfNotNull(result.string("resumedAgentId")?.let { SessionEvent.BackgroundStarted(it, null) })
        return listOf(SessionEvent.BackgroundStarted(agentId, toolUseId, result.string("description")))
    }

    /**
     * 后台任务的结束通知。子代理停下时自己的后台工作还在跑，通知里写明在等它们，之后还会再通知一次，这次不算结束。
     */
    private fun backgroundEnded(text: String): SessionEvent? {
        if (!text.contains(TASK_NOTIFICATION)) return null
        if (text.contains(WAITING_ON_CHILDREN)) return null
        val taskId = TASK_ID.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SessionEvent.BackgroundEnded(taskId)
    }

    private fun userText(
        text: String,
        human: Boolean,
    ): List<SessionEvent> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        // 用户按 Esc 中断：Claude 记一条“[Request interrupted by user…]”
        if (trimmed.startsWith(CLAUDE_INTERRUPTED_PREFIX)) return listOf(SessionEvent.TurnInterrupted)
        // 不是输入的（后台任务通知等）：不转发，但它们会开启新一轮；后台任务通知同时说明那个任务结束了
        if (!human) return listOfNotNull(backgroundEnded(trimmed), SessionEvent.TurnStarted)
        // 输入的斜杠命令记成 <command-name> 标记，转成原样的“/命令 参数”
        return listOf(SessionEvent.UserText(slashCommand(trimmed) ?: trimmed))
    }

    private fun slashCommand(text: String): String? {
        val name = COMMAND_NAME.find(text)?.groupValues?.get(1)?.trim() ?: return null
        val args = COMMAND_ARGS.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        return if (args.isEmpty()) name else "$name $args"
    }

    private fun assistantEvents(content: JsonElement): List<SessionEvent> {
        if (content.isJsonPrimitive) return listOfNotNull(assistantText(content.asString))
        return blocks(content).flatMap { block ->
            when (block.string("type")) {
                "text" -> listOfNotNull(block.string("text")?.let(::assistantText))
                "tool_use" -> listOfNotNull(backgroundLaunched(block), toolCalled(block), SessionEvent.ToolStarted)
                else -> emptyList()
            }
        }
    }

    private fun toolCalled(toolUse: JsonObject): SessionEvent? {
        val id = toolUse.string("id") ?: return null
        val name = toolUse.string("name") ?: return null
        return SessionEvent.ToolCalled(id, name, ClaudeToolInputs.fields(toolUse.obj("input") ?: JsonObject()))
    }

    /** 工具结果块：带这一行的时间，没有时间或解析不出的不发（对不上请求到达的先后，宁可不了结）。 */
    private fun toolResults(
        root: JsonObject,
        content: JsonElement,
    ): List<SessionEvent> {
        val at = root.string("timestamp")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return emptyList()
        return blocks(content).filter { it.string("type") == "tool_result" }.mapNotNull { block ->
            block.string("tool_use_id")?.let { SessionEvent.ToolResulted(it, at, block.flag("is_error")) }
        }
    }

    private fun backgroundLaunched(toolUse: JsonObject): SessionEvent? {
        val input = toolUse.obj("input") ?: return null
        if (!input.flag("run_in_background")) return null
        val id = toolUse.string("id") ?: return null
        return SessionEvent.BackgroundLaunched(id, input.string("description") ?: input.string("command")?.lineSequence()?.firstOrNull())
    }

    // 与 SessionTitleRegenerator 中的私有常量同值；那边是标题逻辑的私有细节，不跨包引用
    private const val CLAUDE_INTERRUPTED_PREFIX = "[Request interrupted by user"
    private val CLAUDE_MESSAGE_TYPES = setOf("user", "assistant")
    private const val TASK_NOTIFICATION = "<task-notification>"
    private const val WAITING_ON_CHILDREN = "is waiting on its own background work"
    private val TASK_ID = Regex("<task-id>([^<]*)</task-id>")
}

object CodexTranscriptDecoder : TranscriptDecoder {
    override fun decode(line: String): List<SessionEvent> {
        val root = parseObject(line) ?: return emptyList()
        if (root.string("type") == "event_msg") return eventMsg(root.obj("payload") ?: return emptyList())
        if (root.string("type") != "response_item") return emptyList()
        val payload = root.obj("payload") ?: return emptyList()
        val type = payload.string("type") ?: return emptyList()
        // 工具种类会增加（function_call、custom_tool_call、web_search_call、tool_search_call…），按后缀认，
        // 漏认一种，它前面的过程说明就会混进最终回复
        return when {
            type == "message" -> messageEvents(payload)
            type == "function_call" -> listOfNotNull(closedAgent(payload), SessionEvent.ToolStarted)
            type.endsWith("_call") -> listOf(SessionEvent.ToolStarted)
            type == "function_call_output" -> agentOutput(payload)
            else -> emptyList()
        }
    }

    /** 主会话用 close_agent 关掉了一个子代理。 */
    private fun closedAgent(call: JsonObject): SessionEvent? {
        if (call.string("name") != "close_agent") return null
        val target = call.string("arguments")?.let(::parseObject)?.string("target") ?: return null
        return SessionEvent.BackgroundEnded(target)
    }

    /**
     * 子代理相关的工具结果：spawn_agent 返回 `{agent_id, nickname}`，子代理开始在后台运行；
     * wait_agent 返回 `{status: {子代理 id: {completed|errored: …}}}`，列出的子代理已经结束。
     */
    private fun agentOutput(output: JsonObject): List<SessionEvent> {
        val result = output.string("output")?.let(::parseObject) ?: return emptyList()
        result.string("agent_id")?.let { return listOf(SessionEvent.BackgroundStarted(it, null, result.string("nickname"))) }
        val status = result.obj("status") ?: return emptyList()
        return status.entrySet().filter { (_, value) -> value.isJsonObject && value.asJsonObject.keySet().any { it in AGENT_FINISHED } }.map { SessionEvent.BackgroundEnded(it.key) }
    }

    /** 子代理结束时注入给主会话的通知：`<subagent_notification>{"agent_path": 子代理 id, "status": …}</subagent_notification>`。 */
    private fun subagentEnded(payload: JsonObject): List<SessionEvent> =
        blocks(payload.get("content")).mapNotNull { block ->
            val text = block.string("text")?.trim() ?: return@mapNotNull null
            if (!text.startsWith(SUBAGENT_NOTIFICATION)) return@mapNotNull null
            val body = text.removePrefix(SUBAGENT_NOTIFICATION).substringBefore("</subagent_notification>").trim()
            parseObject(body)?.string("agent_path")?.let(SessionEvent::BackgroundEnded)
        }

    private const val SUBAGENT_NOTIFICATION = "<subagent_notification>"
    private val AGENT_FINISHED = setOf("completed", "errored", "shutdown")

    /**
     * 用户输入以 Codex 自己记的用户消息事件（item_completed 里的 UserMessage，0.146 起）为准。
     * 它只含从输入框提交的内容（人、副驾驶、手机）；response_item 里的用户消息还混着环境信息、
     * AGENTS.md、子代理通知等发给模型的注入，不用来判断。task_started / task_complete 标记一轮的起止。
     */
    private fun eventMsg(payload: JsonObject): List<SessionEvent> =
        when (payload.string("type")) {
            "task_started" -> listOf(SessionEvent.TurnStarted)
            "task_complete" -> {
                // Codex 的失败原因随结束标记落盘，last_agent_message 此时可以为 null。
                val error = payload.obj("error")
                if (error != null) {
                    listOf(SessionEvent.TurnFailed(error.string("message").orEmpty()))
                } else {
                    listOf(SessionEvent.TurnEnded)
                }
            }
            // 被新输入替换（replaced）时紧接着就是新一轮，只有用户中断才说
            "turn_aborted" -> if (payload.string("reason") == "interrupted") listOf(SessionEvent.TurnInterrupted) else emptyList()
            "item_completed" -> {
                val item = payload.obj("item")
                if (item?.string("type") != "UserMessage") {
                    emptyList()
                } else {
                    val text = blocks(item.get("content")).filter { it.string("type") == "text" }.mapNotNull { it.string("text") }.joinToString("\n").trim()
                    listOfNotNull(text.takeIf(String::isNotEmpty)?.let(SessionEvent::UserText))
                }
            }
            else -> emptyList()
        }

    private fun messageEvents(payload: JsonObject): List<SessionEvent> {
        val content = payload.get("content") ?: return emptyList()
        return when (payload.string("role")) {
            // 过程说明（commentary）不是最终回复；只有 final_answer 或没有标注的才算
            "assistant" -> if (payload.string("phase") == "commentary") {
                val text =
                    blocks(content)
                        .filter { it.string("type") == "output_text" }
                        .mapNotNull { it.string("text") }
                        .joinToString("\n")
                        .trim()
                listOfNotNull(text.takeIf(String::isNotEmpty)?.let(SessionEvent::AssistantNote))
            } else {
                val text =
                    blocks(content)
                        .filter { it.string("type") == "output_text" }
                        .mapNotNull { it.string("text") }
                        .joinToString("\n")
                listOfNotNull(assistantText(text))
            }
            // 用户消息只看子代理结束通知；输入以 item_completed 为准，见 eventMsg
            "user" -> subagentEnded(payload)
            else -> emptyList()
        }
    }
}

object PiTranscriptDecoder : TranscriptDecoder {
    override fun decode(line: String): List<SessionEvent> {
        val root = parseObject(line) ?: return emptyList()
        if (root.string("type") != "message") return emptyList()
        val message = root.obj("message") ?: return emptyList()
        return when (message.string("role")) {
            "user" -> {
                val content = message.get("content") ?: return emptyList()
                listOfNotNull(plainText(content).trim().takeIf(String::isNotEmpty)?.let(SessionEvent::UserText))
            }
            "assistant" -> {
                val events =
                    blocks(message.get("content")).mapNotNull { block ->
                        when (block.string("type")) {
                            "text" -> block.string("text")?.let(::assistantText)
                            "toolCall" -> SessionEvent.ToolStarted
                            else -> null
                        }
                    }
                // 只有 stop 算本轮结束：length、error 之后 Pi 可能自动压缩或重试接着干（与 TurnSignalParser 一致），
                // 真停在这两种上的由 agent_settled 上报的 IDE 完成信号结算。toolUse 还要继续，aborted 是被用户中断
                when (message.string("stopReason")) {
                    in PI_TURN_ENDS -> events + SessionEvent.TurnEnded
                    "aborted" -> listOf(SessionEvent.TurnInterrupted)
                    else -> events
                }
            }
            else -> emptyList()
        }
    }
}

/**
 * freehand 的对话记录（`log/journal.jsonl`，按 `kind` 分记录）：`user` 是用户说的话（第一条前面附带的 `<context>…</context>` 去掉），
 * `assistant` 是回复，`tool_call` 是工具开始，`interrupt` 是被打断，`turn_end` 只在出错时写（带原因，转给手机）。
 * 交互模式下正常结束**不写**记录，这一轮由 IDE 的完成信号结算（freehand 的轮次来源看它的状态文件）。
 */
object FreehandTranscriptDecoder : TranscriptDecoder {
    override fun decode(line: String): List<SessionEvent> {
        val root = parseObject(line) ?: return emptyList()
        return when (root.string("kind")) {
            "user" -> listOfNotNull(
                root.string("text")?.let { com.github.izerui.imux.session.stripFreehandContext(it) }?.trim()?.takeIf(String::isNotEmpty)
                    ?.let(SessionEvent::UserText),
            )
            "assistant" -> listOfNotNull(root.string("text")?.let(::assistantText))
            "tool_call" -> listOf(SessionEvent.ToolStarted)
            "interrupt" -> listOf(SessionEvent.TurnInterrupted)
            "turn_end" -> if (root.string("status") == "error") listOfNotNull(root.string("summary")?.let(::assistantText)) + SessionEvent.TurnEnded else emptyList()
            else -> emptyList()
        }
    }
}

private val PI_TURN_ENDS = setOf("stop")

private fun claudeTurnEnds(stopReason: String?): Boolean = stopReason != null && stopReason != "tool_use" && stopReason != "pause_turn"

private fun assistantText(text: String): SessionEvent? =
    text.takeIf(String::isNotBlank)?.let(SessionEvent::AssistantText)

private val COMMAND_NAME = Regex("""<command-name>(.*?)</command-name>""", RegexOption.DOT_MATCHES_ALL)
private val COMMAND_ARGS = Regex("""<command-args>(.*?)</command-args>""", RegexOption.DOT_MATCHES_ALL)

private fun parseObject(line: String): JsonObject? =
    runCatching { JsonParser.parseString(line) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject

private fun blocks(content: JsonElement?): List<JsonObject> = content.objects()

/** 字符串内容原样返回；内容块数组只取文字块，按行拼接。 */
private fun plainText(content: JsonElement): String =
    if (content.isJsonPrimitive) {
        content.asString
    } else {
        blocks(content).filter { it.string("type") == "text" }.mapNotNull { it.string("text") }.joinToString("\n")
    }
