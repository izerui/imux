package com.github.izerui.imux.bridge.core

import com.github.izerui.imux.model.AgentType

/** 机器人在 imux 内的稳定身份，跨渠道唯一，由机器人管理分配。 */
@JvmInline
value class RobotId(val value: String)

/**
 * 绑定目标。运行期按 [tabId] 定位终端（标签一生不变），
 * [sessionId] 用于项目重开后按原生会话重新挂接；新会话落盘前为 null。
 * [agentType] 只交给记录解码器，路由与渠道不得据此分支。
 */
data class SessionTarget(
    val projectPath: String,
    val tabId: String,
    val agentType: AgentType,
    val sessionId: String?,
)

enum class AttachmentKind { IMAGE, FILE, VIDEO, AUDIO }

/** 渠道取回并解密后的临时文件；调用方负责移走或删除。[suggestedName] 是平台给的原始文件名，未清理。 */
data class FetchedFile(
    val path: java.nio.file.Path,
    val suggestedName: String?,
)

sealed interface FetchResult {
    data class Ok(val file: FetchedFile) : FetchResult

    /** 超过上限；实现方不得留下临时文件。 */
    data object TooLarge : FetchResult

    data class Failed(val reason: String) : FetchResult
}

/** 入站附件。[fetch] 不得抛出 CancellationException 以外的异常。 */
interface InboundAttachment {
    val kind: AttachmentKind

    suspend fun fetch(maxBytes: Long): FetchResult
}

data class InboundMessage(
    val robotId: RobotId,
    /** 平台消息 id，用于抵御平台重投；不能用文本去重。 */
    val externalMessageId: String,
    val senderId: String,
    val chatId: String,
    val text: String,
    /** 渠道只解析不下载；路由器确认本人、非重复、已绑定后才调用 [InboundAttachment.fetch]。 */
    val attachments: List<InboundAttachment> = emptyList(),
    /** 用户引用的那条消息里的文字；没有引用或引用的不是文字时为 null。 */
    val quote: String? = null,
    /** 渠道仍知道输入来源，即使取不到被引用的正文，或语音已经转成文字。 */
    val source: InputSource = InputSource.TEXT,
) {
    val standaloneText: Boolean get() = source == InputSource.TEXT && quote == null && attachments.isEmpty()
}

enum class InputSource { TEXT, REPLY, OTHER }

data class OutboundMessage(
    val robotId: RobotId,
    val chatId: String,
    val text: String,
)

/** 会话记录里读出的一件事：解码器产出，路由器据此划分轮次、攒最终回复。 */
sealed interface SessionEvent {
    /** 从输入框提交的内容（人、副驾驶或手机）。开启新一轮。 */
    data class UserText(val text: String) : SessionEvent

    /** 这一轮进行中提交、被并入这一轮的输入（人、副驾驶或手机）。不开启新一轮。 */
    data class MidTurnUserText(val text: String) : SessionEvent

    /** 助手的正文。工具调用之前的只是过程说明。 */
    data class AssistantText(val text: String) : SessionEvent

    /**
     * 记录里明确标为过程说明、不是回复的正文（Codex 的 commentary）。手机桥接不转发它（只转最终回复）；
     * 朗读「全念」模式要念它，所以解码出来、由各消费方自己决定用不用。
     */
    data class AssistantNote(val text: String) : SessionEvent

    /** 助手发起一次工具调用：此前攒的正文是过程说明，作废。 */
    data object ToolStarted : SessionEvent

    /**
     * Claude 主会话的一次工具调用：工具名与规范化参数（同 [HookRequest.input]），记下来等 [ToolResulted] 时对上挂起的 hook 请求。
     * 与 [ToolStarted] 一起发出。
     */
    data class ToolCalled(
        val toolUseId: String,
        val toolName: String,
        val input: Map<String, String>,
    ) : SessionEvent

    /**
     * Claude 主会话的工具结果写进了记录，[at] 是这一行的时间（毫秒）。不论允许后跑完、电脑端拒绝，
     * 还是确认框超时被 Claude Code 自己拒绝（这时既没有 PostToolUse，hook 连接也不关），都会有这一行。
     */
    data class ToolResulted(
        val toolUseId: String,
        val at: Long,
        val isError: Boolean,
    ) : SessionEvent

    /**
     * CLI 注入的消息开启了新一轮（后台任务完成通知、Codex 的 task_started 等），不是输入，不转发。
     * 只用来结束上一轮的“已结算”状态，否则这一轮的过程说明会被当成迟到的最终回复逐条推送。
     */
    data object TurnStarted : SessionEvent

    /**
     * 会话记录里的本轮结束标记（Claude 带正文的收尾、Codex 的 task_complete、Pi 的 stop 等）。
     * 与 IDE“本轮完成”是同一件事，但按记录顺序到达：即使与下一轮开头在同一次读取里，结论也先发出。
     */
    data object TurnEnded : SessionEvent

    /** CLI 已因错误结束本轮；不是自动重试中的临时错误。 */
    data class TurnFailed(val reason: String) : SessionEvent

    /** 助手发起了一个后台运行的工具调用（后台命令、后台子代理），[description] 是它的说明，等结果里给出任务 id。 */
    data class BackgroundLaunched(
        val toolUseId: String,
        val description: String?,
    ) : SessionEvent

    /**
     * 后台任务开始运行：后台调用的结果里给出了任务 id，或者一个已结束的后台子代理被续跑。
     * [toolUseId] 对应 [BackgroundLaunched]，用来取说明；续跑时为 null，沿用这个任务上次的说明。
     */
    data class BackgroundStarted(
        val taskId: String,
        val toolUseId: String?,
        val description: String? = null,
    ) : SessionEvent

    /**
     * 前台（同步）子代理跑完：Claude 的 Agent 工具结果 `status` 为 `completed`、带 `agentId`（中途转后台的是 `async_launched`，
     * 见 [BackgroundStarted]）。[agentId] 与 hook 请求的 `agent_id` 是同一个值。
     */
    data class SubagentEnded(val agentId: String) : SessionEvent

    /** CLI 报告后台任务结束（完成、失败或被停止）。 */
    data class BackgroundEnded(val taskId: String) : SessionEvent

    /** 这一轮在电脑上被中断（Esc）：不会再有结论，也没有结束标记。 */
    data object TurnInterrupted : SessionEvent
}

enum class SubmitResult { SUBMITTED_TO_TERMINAL, NOT_READY, OFFLINE, UNKNOWN }

/** 手机发了停止，终端端口的处理结果。 */
enum class StopResult {
    /** 已按下停止的键（中断这一轮、停后台任务）。 */
    SENT,

    /** 没有在跑的一轮，这个 CLI 也没有能停的后台任务：没有按键。 */
    NOTHING_TO_STOP,

    /** The live screen could not confirm a safe next key. */
    NOT_READY,
    OFFLINE,
}

sealed interface DeliveryResult {
    data object Accepted : DeliveryResult
    data class Rejected(val reason: String) : DeliveryResult
    /** 前缀已确认发送成功，其余文本被限频拒绝；只允许重试 [text]，不能重发原消息。 */
    data class RetryRemaining(val text: String) : DeliveryResult {
        override fun toString(): String = "RetryRemaining"
    }
    /** 结果不明（网络异常、超时等），[reason] 只用于日志排查，不含正文。 */
    data class Unknown(val reason: String = "") : DeliveryResult

    companion object {
        /** 渠道因限频拒发时 [Rejected.reason] 的取值；路由器据此稍后重发，而不是丢掉。 */
        const val RATE_LIMITED = "rate limited"
    }
}

enum class InboundOutcome {
    MANAGED,
    NOT_PAIRED,
    UNAUTHORIZED,
    DUPLICATE,
    EMPTY,
    UNBOUND,
    SUBMITTED_TO_TERMINAL,
    UNKNOWN,
    NOT_READY,
    OFFLINE,
    ATTACHMENT_FAILED,

    /** 提交前发现已换绑：不提交到新终端，已提示本人重新发送。 */
    REBOUND,

    /** hook 请求挂着时回复带了附件：没有作答，已提示怎么回。 */
    PROMPT_REJECTED,

    /** 终端停在手机无法作答的框上：没有贴进终端，已提示到 IDE 中处理。 */
    DIALOG_OPEN,

    /** 手机发了停止：已向终端按下停止的键。 */
    STOPPED,

    /** 手机发了停止，但没有能停的：没有按键，已告知。 */
    NOTHING_TO_STOP,
}
