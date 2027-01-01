package com.github.izerui.imux.bridge.core

import com.github.izerui.imux.bridge.transcript.ClaudeTranscriptDecoder
import com.github.izerui.imux.bridge.control.TestMobileOperations
import com.github.izerui.imux.model.AgentType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** hook 路径：确认框经 PermissionRequest hook 到达，按标签排队推给手机，手机作答译成 hook 决定，不按键。 */
class HookPromptRouterTest {
    private val robot = RobotId("r1")
    private val owner = RobotOwner(senderId = "me", chatId = "chat-1")
    private val target = SessionTarget("/p", "tab-1", AgentType.CLAUDE, "s1")

    /** 记录提交：hook 作答不应贴进终端。 */
    private class FakePort : TerminalSessionPort {
        val submitted = mutableListOf<String>()

        /** 每次停止是否要中断一轮。 */
        val stops = mutableListOf<Boolean>()

        var stopResult = StopResult.SENT

        override suspend fun stop(
            target: SessionTarget,
            turnRunning: Boolean,
        ): StopResult {
            stops += turnRunning
            return stopResult
        }

        /** 每次提交的结果；默认提交成功。 */
        var result: suspend (attempt: Int) -> SubmitResult = { SubmitResult.SUBMITTED_TO_TERMINAL }

        override suspend fun submit(
            target: SessionTarget,
            text: String,
        ): SubmitResult {
            submitted += text
            return result(submitted.size)
        }
    }

    private class FakeChannel(
        override val robotId: RobotId,
        override val maxTextBytes: Int = 1000,
    ) : ChannelAdapter {
        /** 只记送达的。 */
        val sent = mutableListOf<OutboundMessage>()

        /** 为 true 时渠道拒发（非限频），消息没有送达。 */
        var down = false

        /** 每次发送尝试，送达与否都记。 */
        val attempts = mutableListOf<String>()

        /** 正文满足条件的消息挂起不返回（模拟限频重试、网络慢），直到协程被取消。 */
        var hang: (String) -> Boolean = { false }

        override suspend fun send(message: OutboundMessage): DeliveryResult {
            attempts += message.text
            if (hang(message.text)) awaitCancellation()
            if (down) return DeliveryResult.Rejected("down")
            sent += message
            return DeliveryResult.Accepted
        }
    }

    private object Texts : BridgeTexts {
        override fun unbound() = "UNBOUND"

        override fun offline() = "OFFLINE"

        override fun rebound() = "REBOUND"

        override fun notReady() = "NOT_READY"
        override fun deliveryUnknown() = "UNKNOWN"

        override fun emptyInput() = "EMPTY"

        override fun localInputLabel() = "LOCAL:"

        override fun waiting(reason: String?) = "WAIT($reason)"

        override fun plan(plan: String) = "PLAN($plan)"

        override fun dialogOpen() = "DIALOG_OPEN"

        override fun question(listing: String, number: Int, total: Int) = "QUESTION$number/$total($listing)"

        override fun multiSelectMark() = "(多选)"

        override fun promptAnsweredLocally(step: String, answer: String?) = if (answer == null) "HANDLED_LOCALLY($step)" else "ANSWERED_LOCALLY($answer)"

        override fun planApprovedLocally(step: String) = "PLAN_APPROVED_LOCALLY($step)"

        override fun promptHandledLocally(step: String) = "HANDLED_LOCALLY($step)"

        override fun promptRejected() = "PROMPT_REJECTED"

        override fun released(session: String) = "RELEASED($session)"

        override fun suspended(session: String) = "SUSPENDED($session)"

        override fun transcriptRestarted() = "RESTARTED"

        override fun backgroundRunning(tasks: List<String?>) = "BG(${tasks.joinToString(",")})"

        override fun turnWithoutReply() = "NO_REPLY"

        override fun turnFailed(reason: String) = "FAILED($reason)"

        override fun turnInterrupted() = "INTERRUPTED"

        override fun nothingToStop() = "NOTHING_TO_STOP"

        override fun backgroundStopped() = "BACKGROUND_STOPPED"

        override fun stopUnconfirmed() = "STOP_UNCONFIRMED"

        override fun connected(
            project: String,
            agent: String,
            sessionTitle: String,
        ) = "CONNECTED($project/$agent/$sessionTitle)"

        override fun attachmentLine(path: String) = "ATT($path)"

        override fun attachmentsOnly(paths: List<String>) = "ONLY(${paths.joinToString(",")})"

        override fun attachmentFailed() = "ATT_FAILED"

        override fun attachmentTooLarge() = "ATT_TOO_LARGE"

        override fun hookPermission(listing: String) = "HOOK_PERMISSION($listing)"

        override fun hookQueued(count: Int) = "HOOK_QUEUED($count)"

        override fun hookWordsForwarded(step: String) = "HOOK_WORDS_FORWARDED($step)"

        override fun hookPlanRevising() = "HOOK_PLAN_REVISING"

        override fun hookPlanChoose() = "HOOK_PLAN_CHOOSE"

        override fun hookAnswerFirst() = "HOOK_ANSWER_FIRST"

        override fun hookAllowedLocally(step: String) = "HOOK_ALLOWED_LOCALLY($step)"

        override fun hookDeniedLocally(step: String) = "HOOK_DENIED_LOCALLY($step)"

        override fun hookExpired(step: String) = "HOOK_EXPIRED($step)"

        override fun hookTooLate(step: String) = "HOOK_TOO_LATE($step)"
    }

    private class FakeAttachment : InboundAttachment {
        override val kind: AttachmentKind = AttachmentKind.IMAGE

        override suspend fun fetch(maxBytes: Long): FetchResult = error("路由器不应直接调用 fetch")
    }

    /** 路由器的时钟：请求按它记下到达时间，与记录里工具结果的时间比先后。 */
    private var clock = 0L

    private val registry = BindingRegistry()
    private val port = FakePort()
    private val channel = FakeChannel(robot)
    private val router =
        BridgeRouter(
            registry,
            { if (it == robot) owner else null },
            port,
            { if (it == robot) channel else null },
            Texts,
            attachmentStore = { _, _ -> PlaceResult.Saved(".imux/a.png") },
            notReadyRetryDelayMs = 0,
            now = { clock },
        )

    private fun inbound(
        id: String,
        text: String,
    ) = InboundMessage(robot, id, owner.senderId, owner.chatId, text)

    private fun sentTexts() = channel.sent.map { it.text }

    @Test
    fun `进入管理后重连，第一条数字只重显权限，下一条才可批准`() = runBlocking {
        bind()
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        val pending = request(1)
        router.onInbound(inbound("open", "/imux"))
        control.connectionLost(robot)
        router.onInbound(inbound("stale", "1"))
        assertTrue(pending.decisions.isEmpty())
        assertEquals(2, sentTexts().count { it.startsWith("HOOK_PERMISSION") })
        router.onInbound(inbound("fresh", "1"))
        assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
    }

    @Test
    fun `未打开管理菜单直接重连后首次数字不能批准旧权限`() = runBlocking {
        bind()
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        val pending = request(1)
        control.connectionLost(robot)
        router.onInbound(inbound("stale", "1"))
        assertTrue(pending.decisions.isEmpty())
        assertEquals(2, sentTexts().count { it.startsWith("HOOK_PERMISSION") })
    }

    @Test
    fun `手机看过权限重连后电脑拒绝仍通知手机`() = runBlocking {
        bind()
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        request(1)
        control.connectionLost(robot)
        router.onHookClosed(target.tabId, 1)
        assertTrue(sentTexts().last().startsWith("HOOK_DENIED_LOCALLY"))
    }

    @Test
    fun `退出管理后引用待答提醒的编号不能批准权限`() = runBlocking {
        bind()
        router.installControl(this, TestMobileOperations(target)) { it }
        router.onInbound(inbound("open", "/imux"))
        val pending = request(1)
        val reminder = sentTexts().last()
        router.onInbound(inbound("exit", "0"))
        router.onInbound(inbound("old", "1").copy(quote = reminder))
        assertTrue(pending.decisions.isEmpty())
        router.onInbound(inbound("fresh", "1"))
        assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
    }

    @Test
    fun `跨会话引用旧审查和缺少原文的数字都不能批准当前权限`() = runBlocking {
        bind()
        router.installControl(this, TestMobileOperations(target)) { it }
        val pending = request(1)
        val old = inbound("old", "1").copy(quote = "[imux-123456789abc] Select a review preset")
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(old))
        assertTrue(pending.decisions.isEmpty())
        val missing = inbound("missing", "1").copy(source = InputSource.REPLY)
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(missing))
        assertTrue(pending.decisions.isEmpty())
        router.onInbound(inbound("fresh", "1"))
        assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
    }

    @Test
    fun `菜单发送失败后原会话继续接收普通任务`() = runBlocking {
        bind()
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        try {
            channel.down = true
            router.onInbound(inbound("open", "/imux"))
            channel.down = false
            router.onInbound(inbound("task", "继续"))
            assertEquals(listOf("继续"), port.submitted)
        } finally {
            control.forget(robot)
        }
    }

    @Test
    fun `菜单中收到权限请求先提醒，返回和退出不授权，重显后才允许作答`() = runBlocking {
        bind()
        router.installControl(this, TestMobileOperations(target)) { it }
        router.onInbound(inbound("m1", "/imux"))
        val oldMenu = sentTexts().last()
        val pending = request(1)
        assertTrue(sentTexts().last().endsWith("bridge.control.pending"))
        router.onInbound(inbound("m2", "1"))
        router.onInbound(inbound("m3", "0"))
        assertTrue(pending.decisions.isEmpty())
        assertFalse(sentTexts().any { it.startsWith("HOOK_PERMISSION") })
        router.onInbound(inbound("m4", "0"))
        assertTrue(sentTexts().last().startsWith("HOOK_PERMISSION"))
        assertEquals(InboundOutcome.MANAGED, router.onInbound(inbound("old", "1").copy(quote = oldMenu)))
        assertTrue(pending.decisions.isEmpty())
        router.onInbound(inbound("m5", "1"))
        assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
        assertTrue(port.submitted.isEmpty())
    }

    @Test
    fun `先收到权限再打开菜单，重显失败后数字不能允许执行`() = runBlocking {
        bind()
        router.installControl(this, TestMobileOperations(target)) { it }
        val pending = request(1)
        router.onInbound(inbound("m1", "/imux"))
        channel.down = true
        router.onInbound(inbound("m2", "0"))
        channel.down = false
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("m3", "1")))
        assertTrue(pending.decisions.isEmpty())
        assertTrue(port.submitted.isEmpty())
    }

    @Test
    fun `离线附件只引导恢复，未授权菜单不返回工程名称`() = runBlocking {
        bind()
        val control = router.installControl(this, TestMobileOperations(target).apply { live = false }) { it }
        assertEquals(InboundOutcome.UNAUTHORIZED, router.onInbound(inbound("m1", "/imux").copy(senderId = "other")))
        assertTrue(sentTexts().isEmpty())
        val message = inbound("m2", "").copy(attachments = listOf(FakeAttachment()))
        assertEquals(InboundOutcome.MANAGED, router.onInbound(message))
        assertTrue(sentTexts().single().contains("bridge.control.unsent"))
        assertTrue(port.submitted.isEmpty())
        control.forget(robot)
    }

    /** 一个请求与它收到的决定。 */
    private class Pending(val request: HookRequest) {
        val decisions = mutableListOf<HookDecision>()

        /** hook 连接是否还在：为 false 时回写失败（电脑端已按 Esc 断开）。 */
        var connected = true
    }

    private suspend fun request(
        id: Long,
        toolName: String = "Bash",
        detail: String = "rm a.txt",
        agentId: String? = null,
        agentType: String? = null,
        questions: List<AskedQuestion>? = null,
        input: Map<String, String> = mapOf("command" to "\"key-$id\""),
    ): Pending {
        val pending = Pending(HookRequest(id, toolName, agentId, agentType, detail, questions, input))
        router.onHookRequest("tab-1", pending.request) {
            pending.decisions += it
            pending.connected
        }
        return pending
    }

    /** 测试里电脑端允许的那条 Bash 的输入。 */
    private val k = mapOf("command" to "\"k\"")

    private fun done(
        toolName: String = "Bash",
        agentId: String? = null,
        input: Map<String, String> = k,
    ) = HookToolDone(agentId, toolName, input)

    private val colors = AskedQuestion("颜色？", false, listOf(AskedOption("红", null), AskedOption("绿", null)))
    private val fruits = AskedQuestion("水果？", true, listOf(AskedOption("苹果", null), AskedOption("香蕉", null), AskedOption("橙子", null)))

    /** 前台子代理 a8 跑完时主会话记录里的 Agent 工具结果。 */
    private val finishedAgent =
        """{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t4","content":"done"}]},""" +
            """"toolUseResult":{"status":"completed","agentId":"a8"}}"""

    private val bashToolUse =
        """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"b1","name":"Bash","input":{"command":"touch a.txt"}}]}}"""

    private fun bind(): Binding = (registry.bind(robot, target) as BindResult.Bound).binding

    /** 记录里读到后台任务 [id] 开始运行（后台子代理的任务 id 就是它的 agent_id）。 */
    private suspend fun background(id: String) = router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundStarted(id, null, "后台")))

    @Test
    fun `未绑定的标签立即放行`() =
        runBlocking {
            val pending = request(1)
            assertEquals(listOf(HookDecision.Pass), pending.decisions)
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `没有题目的提问不入队直接交给电脑，null 与空列表各自放行`() =
        runBlocking {
            bind()
            val missing = request(1, toolName = "AskUserQuestion", detail = "", questions = null)
            val empty = request(2, toolName = "AskUserQuestion", detail = "", questions = emptyList())
            assertEquals(listOf<HookDecision>(HookDecision.Pass), missing.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), empty.decisions)
            assertTrue(channel.sent.isEmpty())
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("m1", "继续")))
            assertEquals(listOf("继续"), port.submitted)
        }

    @Test
    fun `权限请求推送内容与来源，回 1 后允许且不回执`() =
        runBlocking {
            bind()
            val pending = request(1, agentType = "general-purpose")
            val pushed = sentTexts().single()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION("))
            assertTrue(pushed, pushed.contains("**Bash** · general-purpose"))
            assertTrue(pushed, pushed.contains("rm a.txt"))
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("m1", "1")))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
            assertEquals(listOf(pushed), sentTexts())
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `其他说法拒绝并把原话交给 Claude，告诉手机这句话被当作对确认的回复`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onInbound(inbound("m1", "改用 git rm"))
            assertEquals(
                listOf<HookDecision>(HookDecision.Deny("The user denied this tool call from their phone and said: 改用 git rm")),
                pending.decisions,
            )
            assertEquals("HOOK_WORDS_FORWARDED(rm a.txt)", sentTexts().last())
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `回拒绝词只拒绝，不回执`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onInbound(inbound("m1", "拒绝"))
            assertEquals(listOf<HookDecision>(HookDecision.Deny("The user denied this tool call from their phone.")), pending.decisions)
            assertEquals(1, sentTexts().size)
        }

    @Test
    fun `本轮结束、中断与子代理结束撤掉推过的确认时各告诉手机已失效，排队没推过的不提`() =
        runBlocking {
            bind()
            // 本轮结束：推过的队首告诉手机，排队的第二条没推过、不提，随后它成为队首被推出
            request(1, detail = "rm a.txt")
            request(2, detail = "rm b.txt", agentId = "a1", agentType = "general-purpose")
            request(3, detail = "rm c.txt")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded))
            val afterEnd = sentTexts().drop(1)
            assertTrue(afterEnd.joinToString(), afterEnd.contains("HOOK_EXPIRED(rm a.txt)"))
            assertFalse(afterEnd.joinToString(), afterEnd.contains("HOOK_EXPIRED(rm c.txt)"))
            assertTrue(afterEnd.last(), afterEnd.last().startsWith("HOOK_PERMISSION(") && afterEnd.last().contains("rm b.txt"))
            // 子代理结束：它推过的确认告诉手机
            router.onHookSubagentStopped("tab-1", "a1")
            assertEquals("HOOK_EXPIRED(rm b.txt)", sentTexts().last())
            // 中断：推过的主会话确认告诉手机
            request(4, detail = "rm d.txt")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted))
            assertTrue(sentTexts().joinToString(), sentTexts().contains("HOOK_EXPIRED(rm d.txt)"))
        }

    @Test
    fun `确认没推送到手机时手机发的话不提交到终端，补推确认后提示先回答它`() =
        runBlocking {
            bind()
            channel.down = true
            val pending = request(1)
            channel.down = false
            assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("m1", "继续")))
            assertTrue(port.submitted.isEmpty())
            assertTrue(pending.decisions.isEmpty())
            val texts = sentTexts()
            assertEquals(2, texts.size)
            assertTrue(texts[0], texts[0].startsWith("HOOK_PERMISSION("))
            assertEquals("HOOK_ANSWER_FIRST", texts[1])
            // 补推送达后，下一句才是作答
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
            assertEquals(2, sentTexts().size)
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `补推仍没送达时手机发的话也不提交到终端，提示到 IDE 中处理`() =
        runBlocking {
            bind()
            channel.down = true
            val pending = request(1)
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("m1", "继续")))
            assertTrue(port.submitted.isEmpty())
            assertTrue(pending.decisions.isEmpty())
            val tried = channel.attempts.drop(1)
            assertTrue(tried.joinToString(), tried[0].startsWith("HOOK_PERMISSION("))
            assertEquals("DIALOG_OPEN", tried.last())
        }

    @Test
    fun `确认没推送到手机且终端停在框上时，手机发话同样补推并提示先回答，不回框已打开`() =
        runBlocking {
            bind()
            channel.down = true
            val pending = request(1)
            router.onWaiting("tab-1", "permission prompt")
            channel.down = false
            assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("m1", "1")))
            assertTrue(pending.decisions.isEmpty())
            assertTrue(port.submitted.isEmpty())
            val texts = sentTexts()
            assertEquals(2, texts.size)
            assertTrue(texts[0], texts[0].startsWith("HOOK_PERMISSION("))
            assertEquals("HOOK_ANSWER_FIRST", texts[1])
        }

    @Test
    fun `推送还在路上时手机发的话不提交到终端，也不重复补推`() =
        runBlocking {
            bind()
            channel.hang = { it.startsWith("HOOK_PERMISSION(") }
            val inFlight = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { request(1) }
            assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("m1", "继续")))
            assertTrue(port.submitted.isEmpty())
            assertEquals(1, channel.attempts.count { it.startsWith("HOOK_PERMISSION(") })
            assertEquals("HOOK_ANSWER_FIRST", sentTexts().last())
            inFlight.cancelAndJoin()
        }

    @Test
    fun `等待通知到达时补推没送达的确认，不发请到 IDE 中处理`() =
        runBlocking {
            bind()
            channel.down = true
            val pending = request(1)
            channel.down = false
            router.onWaiting("tab-1", "permission prompt")
            assertTrue(sentTexts().joinToString(), sentTexts().single().startsWith("HOOK_PERMISSION("))
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
        }

    @Test
    fun `推送中途被取消后正在推的标记清掉，之后能补推`() =
        runBlocking {
            bind()
            request(1, toolName = "ExitPlanMode", detail = "# 旧计划")
            // 新计划作废旧计划时先告诉手机，这条挂住；协程在推新计划之前被取消
            channel.hang = { it.startsWith("HANDLED_LOCALLY") }
            val job = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                request(2, toolName = "ExitPlanMode", detail = "# 新计划")
            }
            job.cancelAndJoin()
            // 确实挂在作废通知上，而不是匹配不上直接发完
            assertTrue(channel.attempts.joinToString(), channel.attempts.contains("HANDLED_LOCALLY(旧计划)"))
            assertFalse(channel.sent.joinToString { it.text }, channel.sent.any { it.text == "PLAN(# 新计划)" })
            channel.hang = { false }
            router.onWaiting("tab-1", "plan")
            assertEquals("PLAN(# 新计划)", sentTexts().last())
        }

    @Test
    fun `终端未就绪重试期间来了确认请求，不再提交并提示先回答它`() =
        runBlocking {
            bind()
            lateinit var pending: Pending
            port.result = { attempt ->
                if (attempt == 1) pending = request(1)
                SubmitResult.NOT_READY
            }
            assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("m1", "继续")))
            assertEquals(1, port.submitted.size)
            assertTrue(pending.decisions.isEmpty())
            assertEquals("HOOK_ANSWER_FIRST", sentTexts().last())
        }

    @Test
    fun `终端未就绪重试期间停到了框上，不再提交并回框已打开`() =
        runBlocking {
            bind()
            port.result = { attempt ->
                if (attempt == 1) router.onWaiting("tab-1", "permission prompt")
                SubmitResult.NOT_READY
            }
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("m1", "继续")))
            assertEquals(1, port.submitted.size)
            assertEquals("DIALOG_OPEN", sentTexts().last())
        }

    @Test
    fun `终端未就绪重试期间没有新情况，照常重试到提交`() =
        runBlocking {
            bind()
            port.result = { attempt -> if (attempt == 1) SubmitResult.NOT_READY else SubmitResult.SUBMITTED_TO_TERMINAL }
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("m1", "继续")))
            assertEquals(listOf("继续", "继续"), port.submitted)
        }

    @Test
    fun `机器人接回后补推没送达的确认，送达后作答生效`() =
        runBlocking {
            val binding = bind()
            channel.down = true
            val pending = request(1)
            channel.down = false
            router.onReattached(binding, "p", "Claude", "t")
            val texts = sentTexts()
            assertEquals(2, texts.size)
            assertEquals("CONNECTED(p/Claude/t)", texts[0])
            assertTrue(texts[1], texts[1].startsWith("HOOK_PERMISSION("))
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
        }

    @Test
    fun `已送达的确认在重新连接时不重复推送`() =
        runBlocking {
            val binding = bind()
            request(1)
            router.onBound(binding, "p", "Claude", "t")
            assertEquals(2, sentTexts().size)
            assertEquals("CONNECTED(p/Claude/t)", sentTexts().last())
        }

    @Test
    fun `没送达的确认在电脑端了结时不通知手机`() =
        runBlocking {
            bind()
            channel.down = true
            val pending = request(1, input = k)
            channel.down = false
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertTrue(sentTexts().joinToString(), sentTexts().isEmpty())
        }

    @Test
    fun `排队的请求只推队首并标出排队数，答完推下一个`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt")
            val second = request(2, detail = "rm b.txt")
            val third = request(3, detail = "rm c.txt")
            // 后到的两个只排队，不推
            assertEquals(1, sentTexts().size)
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), first.decisions)
            // 不回执，直接推下一个
            val next = sentTexts().drop(1).single()
            assertTrue(next, next.contains("rm b.txt"))
            assertTrue(next, next.endsWith("\n\nHOOK_QUEUED(1)"))
            assertTrue(second.decisions.isEmpty())
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), second.decisions)
            val last = sentTexts().last()
            assertTrue(last, last.contains("rm c.txt"))
            assertFalse(last, last.contains("HOOK_QUEUED"))
            assertTrue(third.decisions.isEmpty())
        }

    @Test
    fun `提问一题一题答，最后一次性提交答案，不回执`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "AskUserQuestion", detail = "", questions = listOf(colors, fruits))
            assertTrue(sentTexts().single().startsWith("QUESTION1/2("))
            router.onInbound(inbound("m1", "2"))
            assertTrue(pending.decisions.isEmpty())
            assertTrue(sentTexts().last().startsWith("QUESTION2/2("))
            router.onInbound(inbound("m2", "1 3"))
            assertEquals(
                listOf<HookDecision>(HookDecision.Allow(answers = mapOf("颜色？" to "绿", "水果？" to "苹果, 橙子"))),
                pending.decisions,
            )
            assertEquals(2, sentTexts().size)
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `计划回 1 按电脑第 1 项批准，不回执`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划")
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow(modes = listOf("auto", "bypassPermissions"))), pending.decisions)
            assertEquals(listOf("PLAN(# 计划)"), sentTexts())
        }

    @Test
    fun `计划回 2 批准并切手动模式，不回执`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划")
            assertEquals(listOf("PLAN(# 计划)"), sentTexts())
            router.onInbound(inbound("m1", "2"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow(modes = listOf("default"))), pending.decisions)
            assertEquals(listOf("PLAN(# 计划)"), sentTexts())
        }

    @Test
    fun `计划回不执行只拒绝，不回执`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划")
            router.onInbound(inbound("m1", "不执行"))
            assertEquals(listOf<HookDecision>(HookDecision.Deny("The user does not want to proceed with this plan yet.")), pending.decisions)
            assertEquals(listOf("PLAN(# 计划)"), sentTexts())
        }

    @Test
    fun `计划回允许词时不回应 hook，提示回 1 或 2 后仍可作答`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划")
            router.onInbound(inbound("m1", "好的"))
            assertTrue(pending.decisions.isEmpty())
            assertEquals("HOOK_PLAN_CHOOSE", sentTexts().last())
            assertTrue(port.submitted.isEmpty())
            router.onInbound(inbound("m2", "2"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow(modes = listOf("default"))), pending.decisions)
        }

    @Test
    fun `计划回别的话转告 Claude 修改，告诉手机这句话被当作修改意见`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划")
            router.onInbound(inbound("m1", "先别动数据库"))
            assertEquals(listOf<HookDecision>(HookDecision.Deny("先别动数据库")), pending.decisions)
            assertEquals("HOOK_PLAN_REVISING", sentTexts().last())
        }

    @Test
    fun `电脑端允许后告诉手机且不重复`() =
        runBlocking {
            bind()
            val pending = request(1, input = k)
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals("HOOK_ALLOWED_LOCALLY(rm a.txt)", sentTexts().last())
            assertEquals(2, sentTexts().size)
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("m1", "1")))
            assertEquals(listOf("1"), port.submitted)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals(2, sentTexts().size)
        }

    @Test
    fun `提问在电脑端作答后能对上`() =
        runBlocking {
            bind()
            val questions = mapOf("questions" to "[\"颜色？\"]")
            val pending = request(1, toolName = "AskUserQuestion", detail = "", questions = listOf(colors), input = questions)
            val next = request(2, detail = "rm b.txt")
            router.onHookToolDone(
                "tab-1",
                done("AskUserQuestion", input = questions + mapOf("answers" to "{\"颜色？\":\"红\"}", "annotations" to "{}")),
                "颜色？ → 红",
            )
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            val after = sentTexts().takeLast(2)
            assertEquals("ANSWERED_LOCALLY(颜色？ → 红)", after[0])
            assertTrue(after[1], after[1].startsWith("HOOK_PERMISSION(") && after[1].contains("rm b.txt"))
            assertTrue(next.decisions.isEmpty())
        }

    @Test
    fun `计划在电脑端批准后能对上，告诉手机批准的是哪个计划`() =
        runBlocking {
            bind()
            val pending = request(1, toolName = "ExitPlanMode", detail = "# 计划", input = mapOf("plan" to "\"# 计划\"", "planFilePath" to "\"/tmp/p.md\""))
            val next = request(2, detail = "rm b.txt")
            router.onHookToolDone("tab-1", done("ExitPlanMode", input = emptyMap()), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            val after = sentTexts().takeLast(2)
            assertEquals("PLAN_APPROVED_LOCALLY(计划)", after[0])
            assertTrue(after[1], after[1].startsWith("HOOK_PERMISSION(") && after[1].contains("rm b.txt"))
            assertTrue(next.decisions.isEmpty())
        }

    @Test
    fun `共有字段不同则不匹配`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt", input = mapOf("command" to "\"rm a.txt\"", "description" to "\"删\""))
            val second = request(2, detail = "rm b.txt", input = mapOf("command" to "\"rm b.txt\"", "description" to "\"删\""))
            router.onHookToolDone("tab-1", done(input = mapOf("command" to "\"rm b.txt\"")), null)
            assertTrue(first.decisions.isEmpty())
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
            // 了结的不是推过的队首，静默出队
            assertEquals(1, sentTexts().size)
        }

    @Test
    fun `不同代理的请求互不了结`() =
        runBlocking {
            bind()
            val pending = request(1, agentId = "a1", agentType = "general-purpose", input = k)
            router.onHookToolDone("tab-1", done(agentId = "a2"), null)
            router.onHookToolDone("tab-1", done(agentId = null), null)
            assertTrue(pending.decisions.isEmpty())
            router.onHookToolDone("tab-1", done(agentId = "a1"), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `计划改稿后旧请求作废，新计划推到手机`() =
        runBlocking {
            bind()
            val old = request(1, toolName = "ExitPlanMode", detail = "# 旧计划")
            val revised = request(2, toolName = "ExitPlanMode", detail = "# 新计划")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), old.decisions)
            assertEquals(listOf("PLAN(# 旧计划)", "HANDLED_LOCALLY(旧计划)", "PLAN(# 新计划)"), sentTexts())
            assertTrue(revised.decisions.isEmpty())
            router.onInbound(inbound("m1", "2"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow(modes = listOf("default"))), revised.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), old.decisions)
        }

    @Test
    fun `同代理的新提问让旧提问作废`() =
        runBlocking {
            bind()
            val old = request(1, toolName = "AskUserQuestion", detail = "", questions = listOf(colors), agentId = "a1", agentType = "general-purpose")
            val asked = request(2, toolName = "AskUserQuestion", detail = "", questions = listOf(fruits), agentId = "a1", agentType = "general-purpose")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), old.decisions)
            assertTrue(asked.decisions.isEmpty())
            val texts = sentTexts()
            assertEquals(3, texts.size)
            assertTrue(texts[0], texts[0].startsWith("QUESTION1/1(") && texts[0].contains("颜色？"))
            assertEquals("HANDLED_LOCALLY(颜色？)", texts[1])
            assertTrue(texts[2], texts[2].startsWith("QUESTION1/1(") && texts[2].contains("水果？"))
        }

    @Test
    fun `没推过的旧计划静默作废`() =
        runBlocking {
            bind()
            val head = request(1, detail = "rm a.txt")
            val old = request(2, toolName = "ExitPlanMode", detail = "# 旧计划")
            val revised = request(3, toolName = "ExitPlanMode", detail = "# 新计划")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), old.decisions)
            assertTrue(head.decisions.isEmpty())
            assertTrue(revised.decisions.isEmpty())
            assertEquals(1, sentTexts().size)
            router.onInbound(inbound("m1", "1"))
            assertEquals("PLAN(# 新计划)", sentTexts().last())
        }

    @Test
    fun `不同代理的计划互不作废`() =
        runBlocking {
            bind()
            val main = request(1, toolName = "ExitPlanMode", detail = "# 主会话计划")
            val agent = request(2, toolName = "ExitPlanMode", detail = "# 子代理计划", agentId = "a1", agentType = "Plan")
            val other = request(3, toolName = "ExitPlanMode", detail = "# 另一子代理计划", agentId = "a2", agentType = "Plan")
            assertTrue(main.decisions.isEmpty())
            assertTrue(agent.decisions.isEmpty())
            assertTrue(other.decisions.isEmpty())
            assertEquals(listOf("PLAN(# 主会话计划)"), sentTexts())
        }

    @Test
    fun `权限请求不因同代理新请求作废`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt", agentId = "a1", agentType = "general-purpose")
            val second = request(2, detail = "rm a.txt", agentId = "a1", agentType = "general-purpose")
            assertTrue(first.decisions.isEmpty())
            assertTrue(second.decisions.isEmpty())
            assertEquals(1, sentTexts().size)
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), first.decisions)
            assertTrue(second.decisions.isEmpty())
            assertTrue(sentTexts().last(), sentTexts().last().startsWith("HOOK_PERMISSION("))
        }

    @Test
    fun `电脑端拒绝后告诉手机，不再回写`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onHookClosed("tab-1", 1)
            assertEquals("HOOK_DENIED_LOCALLY(rm a.txt)", sentTexts().last())
            assertTrue(pending.decisions.isEmpty())
            router.onInbound(inbound("m1", "1"))
            assertTrue(pending.decisions.isEmpty())
            assertEquals(listOf("1"), port.submitted)
        }

    @Test
    fun `没推过的请求在电脑端了结时静默出队`() =
        runBlocking {
            bind()
            request(1)
            val queued = request(2, input = k)
            val closed = request(3)
            router.onHookToolDone("tab-1", done(), null)
            router.onHookClosed("tab-1", 3)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), queued.decisions)
            assertTrue(closed.decisions.isEmpty())
            assertEquals(1, sentTexts().size)
        }

    @Test
    fun `手机作答后电脑端结果到达不再通知`() =
        runBlocking {
            bind()
            val pending = request(1, input = k)
            router.onInbound(inbound("m1", "1"))
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(1, sentTexts().size)
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
        }

    @Test
    fun `手机允许的请求跑完后，同参数的下一个请求不被当成电脑端已允许`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt", input = k)
            val second = request(2, detail = "rm a.txt", input = k)
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), first.decisions)
            // #1 跑完的 PostToolUse：对上的是手机允许过的 #1，不是排队的 #2
            router.onHookToolDone("tab-1", done(), null)
            assertTrue(second.decisions.isEmpty())
            assertFalse(sentTexts().joinToString(), sentTexts().any { it.startsWith("HOOK_ALLOWED_LOCALLY") })
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), second.decisions)
        }

    @Test
    fun `手机允许的记录只抵消一次 PostToolUse`() =
        runBlocking {
            bind()
            request(1, detail = "rm a.txt", input = k)
            val second = request(2, detail = "rm a.txt", input = k)
            router.onInbound(inbound("m1", "1"))
            router.onHookToolDone("tab-1", done(), null)
            // 再来一条同参数的 PostToolUse：这回是电脑端允许了 #2
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
            assertEquals("HOOK_ALLOWED_LOCALLY(rm a.txt)", sentTexts().last())
        }

    @Test
    fun `手机拒绝的请求不留记录，同参数请求的 PostToolUse 照常了结它`() =
        runBlocking {
            bind()
            request(1, detail = "rm a.txt", input = k)
            val second = request(2, detail = "rm a.txt", input = k)
            router.onInbound(inbound("m1", "2"))
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
        }

    @Test
    fun `电脑端已断开后手机才作答，允许与拒绝都告诉手机回复没有生效`() =
        runBlocking {
            bind()
            val allowed = request(1, detail = "rm a.txt", input = k)
            val denied = request(2, detail = "rm b.txt")
            allowed.connected = false
            denied.connected = false
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), allowed.decisions)
            val afterAllow = sentTexts().drop(1)
            assertEquals("HOOK_TOO_LATE(rm a.txt)", afterAllow[0])
            assertFalse(afterAllow.joinToString(), afterAllow.any { it.startsWith("HOOK_ALLOWED") })
            assertTrue(afterAllow[1], afterAllow[1].contains("rm b.txt"))
            router.onInbound(inbound("m2", "2"))
            assertEquals(1, denied.decisions.size)
            assertEquals("HOOK_TOO_LATE(rm b.txt)", sentTexts().last())
            assertFalse(sentTexts().joinToString(), sentTexts().any { it.startsWith("HOOK_DENIED") })
        }

    @Test
    fun `回写失败的允许不留记录，同参数请求的 PostToolUse 照常了结它`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt", input = k)
            val second = request(2, detail = "rm a.txt", input = k)
            first.connected = false
            router.onInbound(inbound("m1", "1"))
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
        }

    @Test
    fun `参数相同的两个请求只了结最早的一个`() =
        runBlocking {
            bind()
            val first = request(1, detail = "rm a.txt", input = k)
            val second = request(2, detail = "rm a.txt", input = k)
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), first.decisions)
            assertTrue(second.decisions.isEmpty())
            assertEquals("HOOK_ALLOWED_LOCALLY(rm a.txt)", sentTexts()[1])
            assertTrue(sentTexts().last(), sentTexts().last().startsWith("HOOK_PERMISSION("))
            assertEquals(3, sentTexts().size)
        }

    @Test
    fun `本轮结束后后台子代理的权限请求照常推送`() =
        runBlocking {
            bind()
            background("a1")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded))
            val before = sentTexts().size
            val pending = request(1, agentId = "a1", agentType = "general-purpose")
            assertTrue(sentTexts().last().startsWith("HOOK_PERMISSION("))
            assertEquals(before + 1, sentTexts().size)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded))
            assertTrue(pending.decisions.isEmpty())
        }

    @Test
    fun `本轮结束放行主会话的挂起请求，后台子代理的照常保留`() =
        runBlocking {
            bind()
            background("a1")
            val main = request(1, detail = "rm a.txt")
            val agent = request(2, detail = "rm b.txt", agentId = "a1", agentType = "general-purpose")
            assertEquals(1, sentTexts().size)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
            assertTrue(agent.decisions.isEmpty())
            // 主会话的静默出队，子代理的成为队首推给手机，仍可作答
            assertFalse(sentTexts().joinToString(), sentTexts().any { it.startsWith("HOOK_DENIED_LOCALLY") || it.startsWith("HOOK_ALLOWED_LOCALLY") })
            val pushed = sentTexts().last()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION(") && pushed.contains("rm b.txt"))
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), agent.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
        }

    @Test
    fun `子代理停止的 hook 静默放行它的挂起请求，其它代理与主会话的保留`() =
        runBlocking {
            bind()
            val stopped = request(1, detail = "rm a.txt", agentId = "a1", agentType = "general-purpose")
            val other = request(2, detail = "rm b.txt", agentId = "a2", agentType = "general-purpose")
            val main = request(3, detail = "rm c.txt")
            router.onHookSubagentStopped("tab-1", "a1")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), stopped.decisions)
            assertTrue(other.decisions.isEmpty())
            assertTrue(main.decisions.isEmpty())
            assertFalse(sentTexts().joinToString(), sentTexts().any { it.startsWith("HOOK_DENIED_LOCALLY") || it.startsWith("HOOK_ALLOWED_LOCALLY") })
            val pushed = sentTexts().last()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION(") && pushed.contains("rm b.txt"))
        }

    @Test
    fun `子代理停止、跑完结果与后台结束通知重复到达，各请求只放行一次`() =
        runBlocking {
            bind()
            val pending = request(1, agentId = "a8", agentType = "general-purpose")
            router.onHookSubagentStopped("tab-1", "a8")
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(finishedAgent))
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("a8")))
            router.onHookSubagentStopped("tab-1", "a8")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `记录侧的跑完结果与后台结束通知先到、SubagentStop 后到，三路都到也只放行一次`() =
        runBlocking {
            bind()
            val finished = request(1, agentId = "a8", agentType = "general-purpose")
            val background = request(2, agentId = "bg", agentType = "general-purpose")
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(finishedAgent))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), finished.decisions)
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("bg")))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), background.decisions)
            router.onHookSubagentStopped("tab-1", "a8")
            router.onHookSubagentStopped("tab-1", "bg")
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("a8")))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), finished.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), background.decisions)
        }

    @Test
    fun `确认框超时被 Claude Code 拒绝后，记录里的结果了结请求，手机下一句照常提交`() =
        runBlocking {
            bind()
            // 按这次事故的真实记录形状：发起命令那一行、两分钟后超时拒绝的结果行
            val toolUse = """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"rm -f x"}}]}}"""
            val denied =
                """{"type":"user","timestamp":"2026-11-12T10:28:05.048Z","message":{"role":"user","content":[""" +
                    """{"type":"tool_result","tool_use_id":"t1","is_error":true,"content":"Permission for this command was denied"}]}}"""
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(toolUse))
            clock = java.time.Instant.parse("2026-11-12T10:26:05Z").toEpochMilli()
            val pending = request(1, detail = "rm -f x", input = mapOf("command" to "\"rm -f x\""))
            // 两分钟后超时：没有 PostToolUse，hook 连接也不关，只有记录里的拒绝结果
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(denied))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals("HOOK_EXPIRED(rm -f x)", sentTexts().last())
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("m1", "做到什么程度了")))
            assertEquals(listOf("做到什么程度了"), port.submitted)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `电脑端允许的结果先于 PostToolUse 读到时告诉手机已允许`() =
        runBlocking {
            bind()
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k)))
            clock = 1_000
            val pending = request(1, input = k)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = false)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals("HOOK_ALLOWED_LOCALLY(rm a.txt)", sentTexts().last())
            router.onHookToolDone("tab-1", done(), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals(2, sentTexts().size)
        }

    @Test
    fun `提问与计划的结果在记录里出错时也告诉手机已失效，写明是哪一个`() =
        runBlocking {
            bind()
            val questions = mapOf("questions" to "[\"颜色？\"]")
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "AskUserQuestion", questions)))
            clock = 1_000
            val question = request(1, toolName = "AskUserQuestion", detail = "{}", questions = listOf(colors), input = questions)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = true)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), question.decisions)
            assertEquals("HOOK_EXPIRED(颜色？)", sentTexts().last())
            val plan = mapOf("plan" to "\"# 计划\"")
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t2", "ExitPlanMode", plan)))
            val planRequest = request(2, toolName = "ExitPlanMode", detail = "# 计划", input = plan)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t2", 3_000, isError = true)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), planRequest.decisions)
            assertEquals("HOOK_EXPIRED(计划)", sentTexts().last())
        }

    @Test
    fun `结果写入之后才到的同样请求是重试，旧结果不了结它`() =
        runBlocking {
            bind()
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k)))
            // 记录轮询有延迟：重试的请求 3000 到达，2000 写入的旧结果之后才读到
            clock = 3_000
            val retry = request(1, input = k)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = true)))
            assertTrue(retry.decisions.isEmpty())
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), retry.decisions)
        }

    @Test
    fun `记录里的结果只了结主会话参数相同的请求，子代理与并行的其它请求都不动`() =
        runBlocking {
            bind()
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k)))
            clock = 1_000
            val agent = request(1, agentId = "a1", agentType = "general-purpose", input = k)
            val parallel = request(2, input = mapOf("command" to "\"other\""))
            val main = request(3, input = k)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = true)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
            assertTrue(agent.decisions.isEmpty())
            assertTrue(parallel.decisions.isEmpty())
            assertTrue(agent.decisions.isEmpty())
            assertTrue(parallel.decisions.isEmpty())
        }

    @Test
    fun `没记过调用的结果什么也不做，即使队中有本来能对上的请求`() =
        runBlocking {
            bind()
            clock = 1_000
            val pending = request(1, input = k)
            // 绑定前发起的调用：记录里只读到结果，没读到 tool_use
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("unknown", 2_000, isError = true)))
            assertTrue(pending.decisions.isEmpty())
            // 对照：记过的同样结果会了结它，说明上面没了结不是因为对不上
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k), SessionEvent.ToolResulted("t1", 2_000, isError = true)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `同一次调用的两路完成信号只认先到的一路，后到的不了结另一个参数相同的请求`() =
        runBlocking {
            bind()
            clock = 1_000
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k), SessionEvent.ToolCalled("t2", "Bash", k)))
            // PostToolUse 先到
            val first = request(1, input = k)
            val second = request(2, input = k)
            router.onHookToolDone("tab-1", HookToolDone(null, "Bash", k, "t1"), null)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), first.decisions)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = false)))
            assertTrue(second.decisions.isEmpty())
            // 记录先到
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t2", 2_000, isError = false)))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
            val third = request(3, input = k)
            router.onHookToolDone("tab-1", HookToolDone(null, "Bash", k, "t2"), null)
            assertTrue(third.decisions.isEmpty())
        }

    @Test
    fun `手机允许的调用在记录里的结果先到时抵消记录，不了结参数相同的另一个请求，随后的 PostToolUse 也不了结`() =
        runBlocking {
            bind()
            clock = 1_000
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolCalled("t1", "Bash", k)))
            val first = request(1, input = k)
            val second = request(2, input = k)
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), first.decisions)
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolResulted("t1", 2_000, isError = false)))
            assertTrue(second.decisions.isEmpty())
            router.onHookToolDone("tab-1", HookToolDone(null, "Bash", k, "t1"), null)
            assertTrue(second.decisions.isEmpty())
            // 第二个请求仍在队首，手机照常能答
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), second.decisions)
        }

    @Test
    fun `主会话中断与出错结束时子代理的请求都保留`() =
        runBlocking {
            bind()
            val agent = request(1, agentId = "a1", agentType = "general-purpose")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted))
            assertTrue(agent.decisions.isEmpty())
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnFailed("boom")))
            assertTrue(agent.decisions.isEmpty())
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), agent.decisions)
        }

    @Test
    fun `终端未就绪重试等待期间换绑，回绑定已变而不是框已打开`() =
        runBlocking {
            bind()
            port.result = { attempt ->
                if (attempt == 1) {
                    router.onWaiting("tab-1", "permission prompt")
                    registry.unbind(robot)
                    registry.bind(robot, target)
                }
                SubmitResult.NOT_READY
            }
            assertEquals(InboundOutcome.REBOUND, router.onInbound(inbound("m1", "继续")))
            assertEquals(1, port.submitted.size)
            assertEquals("REBOUND", sentTexts().last())
        }

    @Test
    fun `子代理结束时它的手机已允许记录一并清掉`() {
        val queue = HookPromptQueue()
        val allowed = HookRequest(1, "Bash", "a1", "general-purpose", "ls", null, k)
        queue.answeredRemotely(allowed)
        queue.drainAgent("a1")
        assertFalse(queue.consumeAnsweredRemotely(done(agentId = "a1")))
    }

    @Test
    fun `先开后台子代理再绑定手机，本轮结束时它的请求保留`() =
        runBlocking {
            // 后台子代理在绑定之前就已启动：记录里的启动结果没读到，路由器不知道它在后台
            bind()
            val back = request(1, detail = "rm b.txt", agentId = "bg", agentType = "general-purpose")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertTrue(back.decisions.isEmpty())
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), back.decisions)
        }

    @Test
    fun `前台子代理跑完时放行它的挂起请求，其它代理与主会话的保留`() =
        runBlocking {
            bind()
            val foreground = request(1, detail = "rm a.txt", agentId = "a8", agentType = "general-purpose")
            val other = request(2, detail = "rm b.txt", agentId = "a9", agentType = "general-purpose")
            val main = request(3, detail = "rm c.txt")
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(finishedAgent))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), foreground.decisions)
            assertTrue(other.decisions.isEmpty())
            assertTrue(main.decisions.isEmpty())
            val pushed = sentTexts().last()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION(") && pushed.contains("rm b.txt"))
        }

    @Test
    fun `中断也放行主会话的挂起请求`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `出错结束也放行主会话的挂起请求`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnFailed("boom")))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `只由 IDE 完成信号结束的一轮放行主会话请求，后台子代理的保留`() =
        runBlocking {
            bind()
            background("a1")
            val main = request(1, detail = "rm a.txt")
            val agent = request(2, detail = "rm b.txt", agentId = "a1", agentType = "general-purpose")
            // 记录里没有结束标记、也还没读到回复：只有 IDE 的完成信号
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
            assertTrue(agent.decisions.isEmpty())
            val pushed = sentTexts().last()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION(") && pushed.contains("rm b.txt"))
        }

    @Test
    fun `IDE 完成信号结算出回复时也放行主会话请求`() =
        runBlocking {
            bind()
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("做"), SessionEvent.AssistantText("好了")))
            val main = request(1)
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
            assertTrue(sentTexts().contains("好了"))
        }

    @Test
    fun `上一轮迟到的 IDE 完成信号不放行主会话请求`() =
        runBlocking {
            bind()
            val previous = router.currentTurn("tab-1")
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("下一轮")))
            val main = request(1)
            router.onTurnCompleted("tab-1", previous)
            assertTrue(main.decisions.isEmpty())
        }

    @Test
    fun `读取边界不可靠的完成信号放行主会话请求，后台子代理的保留`() =
        runBlocking {
            bind()
            background("a1")
            val main = request(1, detail = "rm a.txt")
            val agent = request(2, detail = "rm b.txt", agentId = "a1", agentType = "general-purpose")
            router.flushAfterReply("tab-1")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), main.decisions)
            assertTrue(agent.decisions.isEmpty())
        }

    @Test
    fun `后台子代理结束时静默放行它挂起的请求，其它代理与主会话的保留`() =
        runBlocking {
            bind()
            val ended = request(1, detail = "rm a.txt", agentId = "a1", agentType = "general-purpose")
            val other = request(2, detail = "rm b.txt", agentId = "a2", agentType = "general-purpose")
            val main = request(3, detail = "rm c.txt")
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("a1")))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), ended.decisions)
            assertTrue(other.decisions.isEmpty())
            assertTrue(main.decisions.isEmpty())
            assertFalse(sentTexts().joinToString(), sentTexts().any { it.startsWith("HOOK_DENIED_LOCALLY") || it.startsWith("HOOK_ALLOWED_LOCALLY") })
            val pushed = sentTexts().last()
            assertTrue(pushed, pushed.startsWith("HOOK_PERMISSION(") && pushed.contains("rm b.txt"))
            router.onInbound(inbound("m1", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), other.decisions)
        }

    @Test
    fun `提问答一半时电脑端了结，手机收到答案且队列继续`() =
        runBlocking {
            bind()
            val asked = request(1, toolName = "AskUserQuestion", detail = "", questions = listOf(colors, fruits), input = k)
            val next = request(2, detail = "rm b.txt")
            router.onInbound(inbound("m1", "2"))
            assertTrue(sentTexts().last().startsWith("QUESTION2/2("))
            router.onHookToolDone("tab-1", done("AskUserQuestion"), "颜色？ → 红\n水果？ → 苹果")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), asked.decisions)
            val after = sentTexts().takeLast(2)
            assertEquals("ANSWERED_LOCALLY(颜色？ → 红\n水果？ → 苹果)", after[0])
            assertTrue(after[1], after[1].startsWith("HOOK_PERMISSION(") && after[1].contains("rm b.txt"))
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), next.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), asked.decisions)
        }

    @Test
    fun `解绑时挂起的请求都放行给电脑`() =
        runBlocking {
            val binding = bind()
            val first = request(1)
            val second = request(2)
            registry.unbind(robot)
            router.onReleased(binding, "会话")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), first.decisions)
            assertEquals(listOf<HookDecision>(HookDecision.Pass), second.decisions)
            assertEquals(InboundOutcome.UNBOUND, router.onInbound(inbound("m1", "1")))
            assertEquals("UNBOUND", sentTexts().last())
        }

    @Test
    fun `换绑时旧会话挂起的请求放行给电脑`() =
        runBlocking {
            val binding = bind()
            val pending = request(1)
            registry.unbind(robot)
            router.onRebound(listOf(binding to "会话"), null, "p", "Claude", "t")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }

    @Test
    fun `记录重启时挂起的请求放行给电脑`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.onTranscriptRestarted("tab-1")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals("RESTARTED", sentTexts().last())
        }

    @Test
    fun `会话结束时挂起的请求放行给电脑且不发消息`() =
        runBlocking {
            bind()
            val pending = request(1)
            router.hookDetached("tab-1")
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
            assertEquals(1, sentTexts().size)
        }

    @Test
    fun `带附件的回复不作答`() =
        runBlocking {
            bind()
            val pending = request(1)
            val withImage = InboundMessage(robot, "m1", owner.senderId, owner.chatId, "1", listOf(FakeAttachment()))
            assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(withImage))
            assertEquals("PROMPT_REJECTED", sentTexts().last())
            assertTrue(pending.decisions.isEmpty())
            router.onInbound(inbound("m2", "1"))
            assertEquals(listOf<HookDecision>(HookDecision.Allow()), pending.decisions)
        }

    @Test
    fun `注入 hook 的标签有挂起请求时等待通知不提示`() =
        runBlocking {
            bind()
            request(1)
            router.onWaiting("tab-1", "permission prompt")
            assertEquals(1, sentTexts().size)
        }

    @Test
    fun `读到记录里的工具调用也不推权限框`() =
        runBlocking {
            bind()
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(bashToolUse))
            router.onWaiting("tab-1", "permission prompt")
            assertEquals(listOf("WAIT(permission prompt)"), sentTexts())
        }

    @Test
    fun `等待通知先到时读到记录里的工具调用也不补推权限框`() =
        runBlocking {
            bind()
            router.onWaiting("tab-1", "permission prompt")
            router.onSessionEvents("tab-1", ClaudeTranscriptDecoder.decode(bashToolUse))
            assertEquals(listOf("WAIT(permission prompt)"), sentTexts())
        }

    @Test
    fun `长计划、长命令截短到一条消息之内`() =
        runBlocking {
            bind()
            for ((tool, detail) in listOf("ExitPlanMode" to "步骤".repeat(800), "Bash" to "echo " + "x".repeat(3000))) {
                val small = FakeChannel(robot, maxTextBytes = 1000)
                val r = BridgeRouter(registry, { if (it == robot) owner else null }, port, { if (it == robot) small else null }, Texts)
                r.onHookRequest("tab-1", HookRequest(1, tool, null, null, detail, null, emptyMap())) { true }
                val text = small.sent.single().text
                assertTrue(tool, text.toByteArray().size <= 1000)
                assertTrue(tool, text.contains("\n…"))
            }
        }

    @Test
    fun `确认挂着时停止拒绝主会话的确认再中断一轮不发回执`() =
        runBlocking {
            bind()
            val first = request(1)
            val second = request(2)
            val agent = request(3, agentId = "a1")
            channel.sent.clear()
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("m1", "停止")))
            assertEquals(listOf(HookDecision.Deny(HookReplies.STOPPED)), first.decisions)
            assertEquals(listOf(HookDecision.Deny(HookReplies.STOPPED)), second.decisions)
            // 子代理的确认不动，成为队首后推给手机
            assertTrue(agent.decisions.isEmpty())
            assertEquals(listOf(true), port.stops)
            assertTrue(port.submitted.isEmpty())
            assertEquals(1, sentTexts().size)
            assertTrue(sentTexts().single().startsWith("HOOK_PERMISSION("))
        }

    @Test
    fun `终端离线按不出停止键时，挂着的确认交还电脑而不是拒绝`() =
        runBlocking {
            bind()
            val pending = request(1)
            port.stopResult = StopResult.OFFLINE
            assertEquals(InboundOutcome.OFFLINE, router.onInbound(inbound("m1", "停止")))
            assertEquals(listOf<HookDecision>(HookDecision.Pass), pending.decisions)
        }
}
