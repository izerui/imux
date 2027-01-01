package com.github.izerui.imux.bridge.core

import com.github.izerui.imux.bridge.channel.ConnectionStatus
import com.github.izerui.imux.bridge.control.TestMobileOperations
import com.github.izerui.imux.bridge.transcript.ClaudeTranscriptDecoder
import com.github.izerui.imux.bridge.transcript.CodexTranscriptDecoder
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.ClaudeRuntimeSession
import com.github.izerui.imux.turn.RuntimeStatusTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class BridgeRouterTest {
    private val robot = RobotId("r1")
    private val owner = RobotOwner(senderId = "me", chatId = "chat-1")
    private val target = SessionTarget("/p", "tab-1", AgentType.CODEX, "s1")

    private class FakePort(var result: SubmitResult = SubmitResult.SUBMITTED_TO_TERMINAL) : TerminalSessionPort {
        val submitted = mutableListOf<Pair<String, String>>()
        var reviewMenu: CodexReviewMenu? = null
        var screenUnavailable = false
        override suspend fun readReview(target: SessionTarget): ReviewScreen =
            if (screenUnavailable) ReviewScreen.Unavailable else super.readReview(target)
        override fun supportsReviewMenu(target: SessionTarget) = target.agentType == AgentType.CODEX
        val reviewAnswers = mutableListOf<String>()

        override suspend fun currentReviewMenu(target: SessionTarget) = reviewMenu

        override suspend fun answerReviewMenu(binding: Binding, expected: CodexReviewMenu, reply: String): Boolean {
            if (reviewMenu?.sameChoices(expected) != true) return false
            reviewAnswers += reply
            return true
        }

        /** 每次停止：标签与是否要中断一轮。 */
        val stops = mutableListOf<Pair<String, Boolean>>()

        var stopResult = StopResult.SENT

        /** 按键期间发生的事（比如轮询已经读到这一轮中断）。 */
        var duringStop: suspend () -> Unit = {}

        override suspend fun stop(binding: Binding, turnRunning: Boolean, closedMenu: (CodexReviewMenu) -> Unit): StopResult {
            if (stopResult == StopResult.SENT) reviewMenu?.let(closedMenu)
            return stop(binding.target, turnRunning)
        }

        override suspend fun stop(
            target: SessionTarget,
            turnRunning: Boolean,
        ): StopResult {
            stops += target.tabId to turnRunning
            duringStop()
            return stopResult
        }

        override suspend fun submit(
            target: SessionTarget,
            text: String,
        ): SubmitResult {
            submitted += target.tabId to text
            return result
        }
    }

    private class FakeChannel(
        override val robotId: RobotId,
        override val maxTextBytes: Int = 1000,
    ) : ChannelAdapter {
        val sent = mutableListOf<OutboundMessage>()
        var afterSend: () -> Unit = {}

        override suspend fun send(message: OutboundMessage): DeliveryResult {
            sent += message
            afterSend()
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

        override fun promptAnsweredLocally(step: String, answer: String?) = "ANSWERED_LOCALLY($answer)"

        override fun planApprovedLocally(step: String) = "PLAN_APPROVED_LOCALLY"

        override fun promptHandledLocally(step: String) = "HANDLED_LOCALLY"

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

        override fun hookWordsForwarded(step: String) = "HOOK_WORDS_FORWARDED"

        override fun hookPlanRevising() = "HOOK_PLAN_REVISING"

        override fun hookPlanChoose() = "HOOK_PLAN_CHOOSE"

        override fun hookAnswerFirst() = "HOOK_ANSWER_FIRST"

        override fun hookAllowedLocally(step: String) = "HOOK_ALLOWED_LOCALLY"

        override fun hookDeniedLocally(step: String) = "HOOK_DENIED_LOCALLY"

        override fun hookExpired(step: String) = "HOOK_EXPIRED"

        override fun hookTooLate(step: String) = "HOOK_TOO_LATE"
    }

    private class FakeAttachment(override val kind: AttachmentKind = AttachmentKind.IMAGE) : InboundAttachment {
        override suspend fun fetch(maxBytes: Long): FetchResult = error("路由器不应直接调用 fetch")
    }

    /** 按附件在列表中的顺序返回预设结果，并记录调用。 */
    private class FakeStore(private val results: List<PlaceResult>) : AttachmentStore {
        val placed = mutableListOf<InboundAttachment>()

        override suspend fun place(
            target: SessionTarget,
            attachment: InboundAttachment,
        ): PlaceResult {
            placed += attachment
            return results[placed.size - 1]
        }
    }

    private fun routerWith(store: AttachmentStore) =
        BridgeRouter(
            registry,
            { if (it == robot) owner else null },
            port,
            { if (it == robot) channel else null },
            Texts,
            attachmentStore = store,
            notReadyRetryDelayMs = 0,
        )

    private fun inboundWith(
        id: String,
        text: String,
        vararg attachments: InboundAttachment,
        sender: String = owner.senderId,
    ) = InboundMessage(robot, id, sender, owner.chatId, text, attachments.toList())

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
            notReadyRetryDelayMs = 0,
        )

    /** 按脚本逐次返回结果；每次调用前执行 beforeCall（第几次调用，从 0 开始）。 */
    private class ScriptedPort(
        private val results: List<SubmitResult>,
        private val beforeCall: (Int) -> Unit = {},
    ) : TerminalSessionPort {
        val submitted = mutableListOf<Pair<String, String>>()

        override suspend fun submit(
            target: SessionTarget,
            text: String,
        ): SubmitResult {
            val call = submitted.size
            submitted += target.tabId to text
            beforeCall(call)
            return results[minOf(call, results.lastIndex)]
        }
    }

    private fun routerWith(p: TerminalSessionPort) =
        BridgeRouter(
            registry,
            { if (it == robot) owner else null },
            p,
            { if (it == robot) channel else null },
            Texts,
            notReadyRetryDelayMs = 0,
        )

    private fun inbound(
        id: String,
        text: String,
        sender: String = "me",
        chat: String = "chat-1",
    ) = InboundMessage(robot, id, sender, chat, text)

    private fun sentTexts() = channel.sent.map { it.text }

    @Test(timeout = 5000)
    fun `手机回错编号后的菜单重发受限时仍能停止且不重试已停止的菜单`() = runBlocking {
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val adapter = object : ChannelAdapter {
            override val robotId = robot
            override val maxTextBytes = 4000
            override suspend fun send(message: OutboundMessage): DeliveryResult {
                if (message.text.contains("Select a review preset") && ++attempts == 2) {
                    blocked.complete(Unit)
                    release.await()
                    return DeliveryResult.Rejected(DeliveryResult.RATE_LIMITED)
                }
                return DeliveryResult.Accepted
            }
        }
        val r = BridgeRouter(registry, { owner }, port, { adapter }, Texts, reviewDeliveryScope = this, rateLimitRetryDelayMs = 0)
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("changes"), 0)
        r.onCodexReviewMenu(binding, port.reviewMenu)
        yield()
        assertEquals(InboundOutcome.PROMPT_REJECTED, r.onInbound(inbound("invalid", "99")))
        blocked.await()
        try {
            assertEquals(InboundOutcome.STOPPED, r.onInbound(inbound("stop", "停止")))
            assertEquals(target.tabId, port.stops.single().first)
        } finally {
            release.complete(Unit)
        }
        yield()
        assertEquals(2, attempts)
    }

    @Test(timeout = 5000)
    fun `首次推送限流期间终端关闭菜单会作废待重试消息`() = runBlocking {
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val adapter = object : ChannelAdapter {
            override val robotId = robot
            override val maxTextBytes = 4000
            override suspend fun send(message: OutboundMessage): DeliveryResult {
                attempts++
                blocked.complete(Unit)
                release.await()
                return DeliveryResult.Rejected(DeliveryResult.RATE_LIMITED)
            }
        }
        val r = BridgeRouter(registry, { owner }, port, { adapter }, Texts, reviewDeliveryScope = this, rateLimitRetryDelayMs = 0)
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        r.onCodexReviewRefresh(binding) { "Select a review preset\n› 2. Review uncommitted changes\nenter select · esc back" }
        blocked.await()
        r.onCodexReviewRefresh(binding) { "› Ask Codex to do anything" }
        release.complete(Unit)
        yield()
        assertEquals(1, attempts)
    }

    @Test
    fun `电脑结束自定义审查后手机第一条普通任务直接提交`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        port.reviewMenu = CodexReviewMenu("Custom review instructions", emptyList(), -1)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("next", "帮我跑测试")))
        assertEquals(listOf(target.tabId to "帮我跑测试"), port.submitted)
    }

    @Test
    fun `审查范围还在推送时手机停止立即抵达终端`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val stalled = object : ChannelAdapter {
            override val robotId = robot
            override val maxTextBytes = 4000
            override suspend fun send(message: OutboundMessage): DeliveryResult {
                if (message.text.contains("Select a review preset")) {
                    entered.complete(Unit)
                    resume.await()
                }
                return DeliveryResult.Accepted
            }
        }
        val r = BridgeRouter(registry, { owner }, port, { stalled }, Texts)
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("changes"), 0)
        val push = launch { r.onCodexReviewMenu(binding, port.reviewMenu) }
        entered.await()
        try {
            assertEquals(InboundOutcome.STOPPED, kotlinx.coroutines.withTimeout(2000) { r.onInbound(inbound("stop", "停止")) })
            assertEquals(target.tabId, port.stops.single().first)
        } finally {
            resume.complete(Unit)
            push.join()
        }
    }

    @Test
    fun `审查期间切入管理再重连，旧编号不能直接选择范围`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "changes"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        router.onInbound(inbound("open", "/imux"))
        control.connectionLost(robot)
        router.onInbound(inbound("stale", "1"))
        assertTrue(port.reviewAnswers.isEmpty())
        assertEquals(2, sentTexts().count { it.contains("Select a review preset") })
        router.onInbound(inbound("fresh", "2"))
        assertEquals(listOf("2"), port.reviewAnswers)
    }

    @Test
    fun `重连后电脑关闭已经展示过的审查菜单仍通知手机`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "changes"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        control.connectionLost(robot)
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertEquals(2, sentTexts().size)
        assertTrue(sentTexts().last().contains("Select a review preset"))
    }

    @Test
    fun `电脑更换绑定后第一条普通消息交给新会话`() = runBlocking {
        registry.bind(robot, target)
        val control = router.installControl(this, TestMobileOperations(target)) { it }
        try {
            router.onInbound(inbound("open", "/imux"))
            registry.bind(robot, target.copy(tabId = "new", sessionId = "new-session"))
            router.onInbound(inbound("task", "继续"))
            assertEquals(listOf("new" to "继续"), port.submitted)
        } finally {
            control.forget(robot)
        }
    }

    @Test
    fun `退出手机管理的零不取消审查，重显后才接受编号`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        router.installControl(this, TestMobileOperations(target)) { it }
        router.onInbound(inbound("m1", "/imux"))
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "changes"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        assertTrue(sentTexts().last().endsWith("bridge.control.pending"))
        router.onInbound(inbound("m2", "0"))
        assertTrue(port.reviewAnswers.isEmpty())
        assertTrue(sentTexts().last().contains("Select a review preset"))
        router.onInbound(inbound("m3", "2"))
        assertEquals(listOf("2"), port.reviewAnswers)
        assertTrue(port.submitted.isEmpty())
    }

    @Test
    fun `终端画面暂不可读时普通任务仍提交而已推送的菜单等恢复后再答`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        port.screenUnavailable = true
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("task", "列出改动")))
        port.screenUnavailable = false
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "changes"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        val quote = sentTexts().last()
        port.screenUnavailable = true
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("early", "2").copy(quote = quote)))
        assertTrue(port.reviewAnswers.isEmpty())
        assertEquals(listOf("tab-1" to "列出改动"), port.submitted)
        port.screenUnavailable = false
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("retry", "2").copy(quote = quote)))
        assertEquals(listOf("2"), port.reviewAnswers)
    }

    @Test
    fun `引用上一份菜单的编号不能选中新菜单里的分支`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "changes"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        val old = sentTexts().last()
        port.reviewMenu = CodexReviewMenu("Select a base branch", listOf("main", "release"), 0)
        router.onCodexReviewMenu(binding, port.reviewMenu)
        val current = sentTexts().last()
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("old", "2").copy(quote = old)))
        assertTrue(port.reviewAnswers.isEmpty())
        assertTrue(port.submitted.isEmpty())
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("current", "2").copy(quote = current)))
        assertEquals(listOf("2"), port.reviewAnswers)
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("closed", "2").copy(quote = old)))
        assertTrue(port.submitted.isEmpty())
    }

    @Test
    fun `手机收到审查选项后按编号继续且终端重绘不重发`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val menu = CodexReviewMenu("Select a review preset", listOf("base", "uncommitted"), 0)
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        router.onCodexReviewMenu(binding, menu)
        assertTrue(sentTexts().single().contains("2. uncommitted"))
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("a", "2")))
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertEquals(listOf("2"), port.reviewAnswers)
        assertTrue(port.submitted.isEmpty())
        assertEquals(1, channel.sent.size)
    }

    @Test
    fun `电脑先关闭审查菜单后迟到的编号不当作新任务`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val menu = CodexReviewMenu("Select a review preset", listOf("base", "uncommitted"), 0)
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertTrue(sentTexts().last().contains(menu.title))
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("late", "1")))
        assertTrue(port.submitted.isEmpty())
        assertTrue(port.reviewAnswers.isEmpty())
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("next", "继续工作")))
    }

    @Test
    fun `编号早于推送到达时先显示审查范围允许重新选择`() = runBlocking {
        registry.bind(robot, target)
        port.reviewMenu = CodexReviewMenu("Select a review preset", listOf("base", "uncommitted"), 0)
        assertEquals(InboundOutcome.PROMPT_REJECTED, router.onInbound(inbound("early", "2")))
        assertTrue(sentTexts().single().contains("2. uncommitted"))
        assertTrue(port.reviewAnswers.isEmpty())
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("retry", "2")))
        assertEquals(listOf("2"), port.reviewAnswers)
    }

    @Test
    fun `手机选分支后收到分支列表并能返回审查范围`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val menu = CodexReviewMenu("Select a review preset", listOf("base", "uncommitted"), 0)
        val branches = CodexReviewMenu("Select a base branch", listOf("main", "feature"), 0)
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        router.onInbound(inbound("open", "1"))
        port.reviewMenu = branches
        router.onCodexReviewMenu(binding, branches)
        assertTrue(sentTexts().last().contains("2. feature"))
        assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("back", "0")))
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        assertTrue(sentTexts().last().contains(menu.title))
        assertEquals(3, channel.sent.size)
        assertEquals(listOf("1", "0"), port.reviewAnswers)
    }

    @Test
    fun `非本人或其它聊天的消息不进入终端也不回复`() =
        runBlocking {
            registry.bind(robot, target)
            assertEquals(InboundOutcome.UNAUTHORIZED, router.onInbound(inbound("1", "rm -rf", sender = "stranger")))
            assertEquals(InboundOutcome.UNAUTHORIZED, router.onInbound(inbound("2", "hi", chat = "group-9")))
            assertTrue(port.submitted.isEmpty())
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `引用的文字以引用块放在正文前提交`() =
        runBlocking {
            registry.bind(robot, target)
            val message = InboundMessage(robot, "1", "me", "chat-1", "这里改一下", quote = "第一行\n\n第二行  ")
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(message))
            assertEquals("> 第一行\n>\n> 第二行\n\n这里改一下", port.submitted.single().second)
        }

    @Test
    fun `只有引用没有文字时按空消息处理`() =
        runBlocking {
            registry.bind(robot, target)
            val message = InboundMessage(robot, "1", "me", "chat-1", "  ", quote = "上一条")
            assertEquals(InboundOutcome.EMPTY, router.onInbound(message))
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `空白引用不加引用块`() =
        runBlocking {
            registry.bind(robot, target)
            router.onInbound(InboundMessage(robot, "1", "me", "chat-1", "继续", quote = " \n "))
            assertEquals("继续", port.submitted.single().second)
        }

    @Test
    fun `未配对机器人的消息被忽略`() =
        runBlocking {
            val stranger = InboundMessage(RobotId("other"), "1", "me", "chat-1", "hi")
            assertEquals(InboundOutcome.NOT_PAIRED, router.onInbound(stranger))
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `未绑定时回复提示`() =
        runBlocking {
            assertEquals(InboundOutcome.UNBOUND, router.onInbound(inbound("1", "hi")))
            assertEquals(listOf("UNBOUND"), sentTexts())
        }

    @Test
    fun `平台重投同一消息只提交一次，相同文本不同 id 照常提交`() =
        runBlocking {
            registry.bind(robot, target)
            router.onInbound(inbound("1", "继续"))
            assertEquals(InboundOutcome.DUPLICATE, router.onInbound(inbound("1", "继续")))
            router.onInbound(inbound("2", "继续"))
            assertEquals(listOf("tab-1" to "继续", "tab-1" to "继续"), port.submitted)
        }

    @Test
    fun `空消息不提交并提示`() =
        runBlocking {
            registry.bind(robot, target)
            assertEquals(InboundOutcome.EMPTY, router.onInbound(inbound("1", "   ")))
            assertTrue(port.submitted.isEmpty())
            assertEquals(listOf("EMPTY"), sentTexts())
        }

    @Test
    fun `远程输入在记录中出现时不回显，电脑输入带标签转发，助手回复原文转发`() =
        runBlocking {
            registry.bind(robot, target)
            router.onInbound(inbound("1", "修一下  测试"))
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.UserText("修一下 测试"),
                    SessionEvent.AssistantText("好的\n```\ncode\n```"),
                ),
            )
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("电脑上补一句")))
            assertEquals(listOf("好的\n```\ncode\n```", "LOCAL:\n电脑上补一句"), sentTexts())
        }

    @Test
    fun `并入这一轮的电脑输入带标签转发、手机发的不回显，且不丢这一轮攒着的回复`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("开始")))
            router.onInbound(inbound("1", "手机插一句"))
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.AssistantText("结论"),
                    SessionEvent.MidTurnUserText("电脑插一句"),
                    SessionEvent.MidTurnUserText("手机插一句"),
                    SessionEvent.TurnEnded,
                ),
            )
            assertEquals(listOf("LOCAL:\n开始", "LOCAL:\n电脑插一句", "结论"), sentTexts())
        }

    @Test
    fun `Codex 的过程说明不转发到手机，也不混进最终回复`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("开始")))
            router.onSessionEvents(
                "tab-1",
                listOf(SessionEvent.AssistantNote("我先搜一下"), SessionEvent.AssistantText("结论"), SessionEvent.TurnEnded),
            )
            assertEquals(listOf("LOCAL:\n开始", "结论"), sentTexts())
        }

    @Test
    fun `一轮结束时还有后台任务：回复之后补一条；任务结束后的那一轮不再提示`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.UserText("跑一下构建"),
                    SessionEvent.BackgroundLaunched("t1", "完整构建"),
                    SessionEvent.ToolStarted,
                    SessionEvent.BackgroundStarted("b1", "t1"),
                    SessionEvent.BackgroundStarted("a1", null, "评审子代理"),
                    SessionEvent.AssistantText("构建已在后台运行"),
                    SessionEvent.TurnEnded,
                ),
            )
            // 构建结束：通知开启新一轮，助手回应
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("b1"), SessionEvent.TurnStarted, SessionEvent.AssistantText("构建通过"), SessionEvent.TurnEnded))
            router.onSessionEvents("tab-1", listOf(SessionEvent.BackgroundEnded("a1"), SessionEvent.TurnStarted, SessionEvent.AssistantText("评审完成")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(
                listOf("LOCAL:\n跑一下构建", "构建已在后台运行", "BG(完整构建,评审子代理)", "构建通过", "BG(评审子代理)", "评审完成"),
                sentTexts(),
            )
        }

    private suspend fun turn(vararg events: SessionEvent) =
        router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted) + events + SessionEvent.TurnEnded)

    @Test
    fun `后台任务列表和上次提示的一样就不重复，变了或清空后再出现才提示`() =
        runBlocking {
            registry.bind(robot, target)
            turn(SessionEvent.BackgroundStarted("a1", null, "A"), SessionEvent.BackgroundStarted("b1", null, "B"), SessionEvent.AssistantText("第一轮"))
            turn(SessionEvent.AssistantText("第二轮"))
            turn(SessionEvent.BackgroundEnded("a1"), SessionEvent.AssistantText("第三轮"))
            turn(SessionEvent.BackgroundEnded("b1"), SessionEvent.AssistantText("第四轮"))
            turn(SessionEvent.BackgroundStarted("b1", null), SessionEvent.AssistantText("第五轮"))
            assertEquals(listOf("第一轮", "BG(A,B)", "第二轮", "第三轮", "BG(B)", "第四轮", "第五轮", "BG(B)"), sentTexts())
        }

    @Test
    fun `换了会话或会话记录被替换后，之前的后台任务不再提示`() =
        runBlocking {
            registry.bind(robot, target)
            turn(SessionEvent.BackgroundStarted("a1", null, "A"), SessionEvent.AssistantText("第一轮"))
            router.resetBackground("tab-1")
            turn(SessionEvent.AssistantText("新会话"))
            turn(SessionEvent.BackgroundStarted("b1", null, "B"), SessionEvent.AssistantText("又开了一个"))
            router.onTranscriptRestarted("tab-1")
            turn(SessionEvent.AssistantText("记录替换后"))
            assertEquals(listOf("第一轮", "BG(A)", "新会话", "又开了一个", "BG(B)", "RESTARTED", "记录替换后"), sentTexts())
        }

    @Test
    fun `说这一轮状态的提示：回复还没到就排在回复之后，已经发出就立即发`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.AssistantText("结论还没写完")))
            router.onAfterReply("tab-1", "审查中")
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("结论"), SessionEvent.TurnEnded))
            router.onAfterReply("tab-1", "到上限")
            assertEquals(listOf("结论还没写完\n\n结论", "审查中", "到上限"), sentTexts())
        }

    @Test
    fun `完成信号没能结算时也补后台任务提示`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.BackgroundStarted("a1", null, "A")))
            router.flushAfterReply("tab-1")
            assertEquals(listOf("BG(A)"), sentTexts())
        }

    @Test
    fun `没等到结算就开了新一轮：排着的提示先发，不落到新输入后面`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted))
            router.onAfterReply("tab-1", "审查中")
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("新的一句")))
            assertEquals(listOf("审查中", "LOCAL:\n新的一句"), sentTexts())
        }

    @Test
    fun `续跑的后台子代理沿用上次的说明`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.BackgroundStarted("a1", null, "评审子代理"),
                    SessionEvent.BackgroundEnded("a1"),
                    SessionEvent.BackgroundStarted("a1", null),
                    SessionEvent.AssistantText("已让它继续"),
                    SessionEvent.TurnEnded,
                ),
            )
            assertEquals(listOf("已让它继续", "BG(评审子代理)"), sentTexts())
        }

    @Test
    fun `关闭提示保留绑定且重新挂接后使用已连接文案`() =
        runBlocking {
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            router.onSuspended(binding, "修复登录")
            assertEquals(listOf("SUSPENDED(修复登录)"), sentTexts())
            assertEquals(binding, registry.bindingOf(robot))
            val restored = registry.reattach(robot, "new-tab")!!
            router.onReattached(restored, "imux", "Codex", "修复登录")
            assertEquals("CONNECTED(imux/Codex/修复登录)", sentTexts().last())
            assertEquals("new-tab", registry.bindingOf(robot)!!.target.tabId)
        }

    @Test
    fun `关闭快照的绑定已被替换时不向新会话发送断开提示`() =
        runBlocking {
            val old = (registry.bind(robot, target) as BindResult.Bound).binding
            val replacement = (registry.bind(robot, target.copy(tabId = "other-tab")) as BindResult.Bound).binding
            router.onSuspended(old, "旧会话")
            assertTrue(sentTexts().isEmpty())
            assertEquals(replacement, registry.bindingOf(robot))
        }

    @Test
    fun `取消恢复任务后机器人上线不再发送已连接提示`() =
        runBlocking {
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            val online = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val r = BridgeRouter(registry, { owner }, port, { channel }, Texts, awaitOnline = {
                waiting.complete(Unit)
                online.await()
            })
            val job = launch { r.onReattached(binding, "imux", "Codex", "修复登录") }
            waiting.await()
            job.cancel()
            r.onSuspended(binding, "修复登录")
            online.complete(Unit)
            job.join()
            assertEquals(listOf("SUSPENDED(修复登录)"), sentTexts())
            assertEquals(binding, registry.bindingOf(robot))
        }

    @Test(timeout = 5_000)
    fun `手动连接等机器人真正上线后才通知手机`() =
        runBlocking {
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            val online = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val r = BridgeRouter(registry, { owner }, port, { channel }, Texts, awaitOnline = {
                waiting.complete(Unit)
                online.await()
            })
            val job = launch { r.onRebound(emptyList(), binding, "imux", "Codex", "修复登录") }
            waiting.await()
            assertTrue("还未上线，不把保存绑定误报为连接成功", sentTexts().isEmpty())
            online.complete(Unit)
            job.join()
            assertEquals(listOf("CONNECTED(imux/Codex/修复登录)"), sentTexts())
        }

    @Test(timeout = 5_000)
    fun `手动连接限频重试期间关闭项目后手机只收到断开提示`() =
        runBlocking {
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            val firstAttempt = CompletableDeferred<Unit>()
            val delivered = mutableListOf<String>()
            var connectionAttempts = 0
            val limited = object : ChannelAdapter {
                override val robotId = robot
                override val maxTextBytes = 1000

                override suspend fun send(message: OutboundMessage): DeliveryResult {
                    if (message.text.startsWith("CONNECTED") && ++connectionAttempts == 1) {
                        firstAttempt.complete(Unit)
                        return DeliveryResult.Rejected(DeliveryResult.RATE_LIMITED)
                    }
                    delivered += message.text
                    return DeliveryResult.Accepted
                }
            }
            val r = BridgeRouter(registry, { owner }, port, { limited }, Texts, rateLimitRetryDelayMs = 50)
            val projectScope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            try {
                val job = projectScope.launch { r.onRebound(emptyList(), binding, "imux", "Codex", "修复登录") }
                firstAttempt.await()
                projectScope.cancel()
                r.onSuspended(binding, "修复登录")
                job.join()
                assertEquals(listOf("SUSPENDED(修复登录)"), delivered)
                assertEquals("关闭后不能重试已连接提示", 1, connectionAttempts)
                assertEquals("关闭项目保留绑定供恢复", binding, registry.bindingOf(robot))
            } finally {
                projectScope.cancel()
            }
        }

    @Test(timeout = 5_000)
    fun `换绑还在等待旧会话断开提示时关闭项目不再通知新会话已连接`() =
        runBlocking {
            val oldRobot = RobotId("old")
            val old = (registry.bind(oldRobot, target) as BindResult.Bound).binding
            registry.unbind(oldRobot)
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            val waiting = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val oldChannel = object : ChannelAdapter {
                override val robotId = oldRobot
                override val maxTextBytes = 1000

                override suspend fun send(message: OutboundMessage): DeliveryResult {
                    waiting.complete(Unit)
                    released.await()
                    return DeliveryResult.Accepted
                }
            }
            val r = BridgeRouter(registry, { owner }, port, { if (it == oldRobot) oldChannel else channel }, Texts)
            val projectScope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
            try {
                val job = projectScope.launch { r.onRebound(listOf(old to "旧会话"), binding, "imux", "Codex", "修复登录") }
                waiting.await()
                projectScope.cancel()
                r.onSuspended(binding, "修复登录")
                released.complete(Unit)
                job.join()
                assertEquals(listOf("SUSPENDED(修复登录)"), sentTexts())
                assertEquals(binding, registry.bindingOf(robot))
            } finally {
                projectScope.cancel()
            }
        }

    @Test
    fun `机器人已登记但仍在连接时等待上线再发送恢复通知`() =
        runBlocking {
            registry.bind(robot, target)
            val status = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Connecting)
            val waiting =
                BridgeRouter(
                    registry, { if (it == robot) owner else null }, port, { if (it == robot) channel else null }, Texts,
                    reconnectWaitMs = 5_000,
                    awaitOnline = { id ->
                        assertEquals(robot, id)
                        status.first { it == ConnectionStatus.Online }
                    },
                )
            val job = launch { waiting.onReattached(registry.bindingOf(robot)!!, "imux", "Claude", "修复登录") }
            yield()
            assertTrue("机器人还没上线，不发", sentTexts().isEmpty())
            assertTrue("等待真实连接状态", job.isActive)
            status.value = ConnectionStatus.Online
            job.join()
            assertEquals(listOf("CONNECTED(imux/Claude/修复登录)"), sentTexts())
        }

    @Test
    fun `恢复等待超时不尝试向离线渠道发送`() =
        runBlocking {
            registry.bind(robot, target)
            val warnings = mutableListOf<String>()
            val waiting =
                BridgeRouter(
                    registry, { owner }, port, { channel }, Texts,
                    reconnectWaitMs = 20,
                    onWarning = { warnings += it },
                    awaitOnline = { CompletableDeferred<Unit>().await() },
                )
            waiting.onReattached(registry.bindingOf(robot)!!, "imux", "Claude", "修复登录")
            assertTrue(sentTexts().isEmpty())
            assertEquals(1, warnings.size)
            assertTrue(warnings.single(), warnings.single().contains("未上线"))
        }

    @Test
    fun `恢复等待期间解绑后上线不发送旧绑定通知`() =
        runBlocking {
            registry.bind(robot, target)
            val online = CompletableDeferred<Unit>()
            val waiting =
                BridgeRouter(registry, { owner }, port, { channel }, Texts, awaitOnline = { online.await() })
            val binding = registry.bindingOf(robot)!!
            val job = launch { waiting.onReattached(binding, "imux", "Claude", "修复登录") }
            yield()
            registry.unbind(robot)
            online.complete(Unit)
            job.join()
            assertTrue(sentTexts().isEmpty())
        }

    @Test
    fun `结束标记时没有文字回复：说一声已完成`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.AssistantText("我先跑一下"), SessionEvent.ToolStarted, SessionEvent.TurnEnded))
            assertEquals(listOf("NO_REPLY"), sentTexts())
        }

    @Test
    fun `Codex 中途重试报错不推送且恢复成功后只发送最终回复`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"event_msg","payload":{"type":"task_started"}}""",
            ))
            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"event_msg","payload":{"type":"stream_error","message":"stream disconnected; retrying 1/5"}}""",
            ))
            clock = 10_000
            clocked.onQuiet("tab-1")
            assertTrue("重试期间不发异常或空回复提示", sentTexts().isEmpty())

            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"event_msg","payload":{"type":"error","message":"503 Service Unavailable"}}""",
            ))
            assertTrue("独立错误事件没有结束标记时不发失败提示", sentTexts().isEmpty())

            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"response_item","payload":{"type":"message","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"重试后已完成"}]}}""",
            ))
            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"event_msg","payload":{"type":"task_complete","last_agent_message":"重试后已完成","error":null}}""",
            ))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clock = 20_000
            clocked.onQuiet("tab-1")
            assertEquals(listOf("重试后已完成"), sentTexts())
        }

    @Test
    fun `Codex 失败结束将异常原因发到手机并取消空回复提示`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.AssistantText("我先检查")))
            val failure = """{"type":"event_msg","payload":{"type":"task_complete","last_agent_message":null,"error":{"message":"unexpected status 503 Service Unavailable: Service temporarily unavailable","codex_error_info":{"http_connection_failed":{"http_status_code":503}}}}}"""
            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(failure))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clock = 10_000
            clocked.onQuiet("tab-1")
            assertEquals(listOf("FAILED(unexpected status 503 Service Unavailable: Service temporarily unavailable)"), sentTexts())
        }

    @Test
    fun `IDE 完成信号先到时迟到的 Codex 失败替换空回复提示并发出排队状态`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clocked.onAfterReply("tab-1", "后续状态")
            clocked.onSessionEvents("tab-1", CodexTranscriptDecoder.decode(
                """{"type":"event_msg","payload":{"type":"task_complete","error":{"message":"connection closed"}}}""",
            ))
            clock = 10_000
            clocked.onQuiet("tab-1")
            assertEquals(listOf("FAILED(connection closed)", "后续状态"), sentTexts())
        }

    private var clock = 0L

    @Test
    fun `失败仅发送首行原因且下一轮正常回复不受影响`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(
                SessionEvent.TurnStarted,
                SessionEvent.TurnFailed("\n connection closed \nstack trace"),
                SessionEvent.TurnStarted,
                SessionEvent.AssistantText("修复完成"),
                SessionEvent.TurnEnded,
            ))
            assertEquals(listOf("FAILED(connection closed)", "修复完成"), sentTexts())
        }

    private val clocked =
        BridgeRouter(registry, { if (it == robot) owner else null }, port, { if (it == robot) channel else null }, Texts, noReplyGraceMs = 3_000, now = { clock })

    @Test
    fun `完成信号到了还没有回复：等一会儿仍没有才说已完成，排着的提示随后`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.ToolStarted))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clocked.onAfterReply("tab-1", "审查中")
            clock = 2_000
            clocked.onQuiet("tab-1")
            assertTrue("还在等迟到的回复", sentTexts().isEmpty())
            clock = 3_000
            clocked.onQuiet("tab-1")
            clocked.onQuiet("tab-1")
            assertEquals(listOf("NO_REPLY", "审查中"), sentTexts())
        }

    @Test
    fun `完成信号先到、回复随后读到：照常发回复，不说没有回复`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clocked.onAfterReply("tab-1", "审查中")
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("结论")))
            clock = 10_000
            clocked.onQuiet("tab-1")
            assertEquals(listOf("结论", "审查中"), sentTexts())
        }

    @Test
    fun `电脑上中断这一轮：丢掉过程说明、说一声已中断，之后的完成信号不再说没有回复`() =
        runBlocking {
            registry.bind(robot, target)
            clocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.AssistantText("我先看看"), SessionEvent.TurnInterrupted))
            clocked.onTurnCompleted("tab-1", clocked.currentTurn("tab-1"))
            clock = 10_000
            clocked.onQuiet("tab-1")
            assertEquals(listOf("INTERRUPTED"), sentTexts())
        }

    @Test
    fun `部分发送后的尾段限频仍受单次发送重试上限约束`() = runBlocking {
        registry.bind(robot, target)
        val attempts = mutableListOf<String>()
        val limited = object : ChannelAdapter {
            override val robotId = robot
            override val maxTextBytes = 1000

            override suspend fun send(message: OutboundMessage): DeliveryResult {
                attempts += message.text
                return if (attempts.size == 1) DeliveryResult.RetryRemaining("尾段")
                else DeliveryResult.Rejected(DeliveryResult.RATE_LIMITED)
            }
        }
        val retrying = BridgeRouter(registry, { owner }, port, { limited }, Texts, rateLimitRetryDelayMs = 0)
        retrying.onStatus("tab-1", "首段尾段")
        assertEquals(listOf("首段尾段") + List(6) { "尾段" }, attempts)
    }

    @Test
    fun `渠道限频拒发时稍后重发，换绑后不再重发`() =
        runBlocking {
            registry.bind(robot, target)
            var rejections = 2
            val limited =
                object : ChannelAdapter {
                    override val robotId = robot
                    override val maxTextBytes = 1000
                    val attempts = mutableListOf<String>()

                    override suspend fun send(message: OutboundMessage): DeliveryResult {
                        attempts += message.text
                        return if (rejections-- > 0) DeliveryResult.Rejected(DeliveryResult.RATE_LIMITED) else DeliveryResult.Accepted
                    }
                }
            val retrying = BridgeRouter(registry, { if (it == robot) owner else null }, port, { limited }, Texts, rateLimitRetryDelayMs = 0)
            retrying.onStatus("tab-1", "结论")
            assertEquals("限频两次后第三次发出", listOf("结论", "结论", "结论"), limited.attempts)

            limited.attempts.clear()
            rejections = 100
            val rebinding =
                BridgeRouter(registry, { if (it == robot) owner else null }, port, { limited }, Texts, rateLimitRetryDelayMs = 0, onDelivery = { _, _ -> registry.unbind(robot) })
            rebinding.onStatus("tab-1", "另一条")
            assertEquals("断开后不再重发", listOf("另一条"), limited.attempts)
        }

    @Test
    fun `终端未就绪或离线时回复对应提示`() =
        runBlocking {
            registry.bind(robot, target)
            port.result = SubmitResult.NOT_READY
            assertEquals(InboundOutcome.NOT_READY, router.onInbound(inbound("1", "a")))
            port.result = SubmitResult.OFFLINE
            assertEquals(InboundOutcome.OFFLINE, router.onInbound(inbound("2", "b")))
            assertEquals(listOf("NOT_READY", "OFFLINE"), sentTexts())
        }

    @Test
    fun `未提交成功的远程文本不参与回显抑制`() =
        runBlocking {
            registry.bind(robot, target)
            port.result = SubmitResult.NOT_READY
            router.onInbound(inbound("1", "同一句"))
            channel.sent.clear()
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("同一句")))
            assertEquals(listOf("LOCAL:\n同一句"), sentTexts())
        }

    @Test
    fun `工具调用不单独通知，等待确认带原因`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.ToolStarted,
                    SessionEvent.ToolStarted,
                ),
            )
            router.onWaiting("tab-1", "Edit")
            assertEquals(listOf("WAIT(Edit)"), sentTexts())
        }

    @Test
    fun `没注入 hook 的标签停在权限框时只提示到 IDE 中处理`() =
        runBlocking {
            registry.bind(robot, target.copy(agentType = AgentType.CLAUDE))
            // 记录里有一个还没结果的 Bash 调用：唯一的候选也不按记录推权限框
            router.onSessionEvents(
                "tab-1",
                ClaudeTranscriptDecoder.decode(
                    """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"b1","name":"Bash","input":{"command":"touch a.txt"}}]}}""",
                ),
            )
            router.onWaiting("tab-1", "permission prompt")
            assertEquals(listOf("WAIT(permission prompt)"), sentTexts())
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("1", "1")))
            assertEquals(listOf("WAIT(permission prompt)", "DIALOG_OPEN"), sentTexts())
            assertTrue("手机的话没有贴进终端", port.submitted.isEmpty())
        }

    @Test
    fun `未绑定终端的事件不转发`() =
        runBlocking {
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("x")))
            router.onWaiting("tab-1", null)
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `分段发送途中换绑，剩余分段不再发往旧目标`() =
        runBlocking {
            val small = FakeChannel(robot, maxTextBytes = 64)
            val r = BridgeRouter(registry, { owner }, port, { small }, Texts)
            registry.bind(robot, target)
            small.afterSend = { registry.bind(robot, target.copy(tabId = "tab-2")) }
            r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("行内容\n".repeat(40))))
            r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
            assertEquals(1, small.sent.size)
        }

    private fun titledRouter(
        ch: FakeChannel,
        title: String? = "imux · Claude Code · 代理商改造",
    ) = BridgeRouter(registry, { owner }, port, { ch }, Texts, sessionLabelOf = { if (it.target == target) title else null })

    @Test
    fun `回复末尾署名：分割线下一行引用块`() =
        runBlocking {
            val r = titledRouter(channel)
            registry.bind(robot, target)
            r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案\n")))
            r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
            assertEquals(listOf("答案\n\n---\n` imux · Claude Code · 代理商改造 `"), sentTexts())
        }

    @Test
    fun `分段发送时只有最后一段署名，每段都不超过渠道上限`() =
        runBlocking {
            val small = FakeChannel(robot, maxTextBytes = 120)
            val r = titledRouter(small)
            registry.bind(robot, target)
            r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("行内容\n".repeat(40).trimEnd())))
            r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
            val texts = small.sent.map { it.text }
            assertTrue("应当分成多段", texts.size > 1)
            assertTrue(texts.last().endsWith("\n\n---\n` imux · Claude Code · 代理商改造 `"))
            assertTrue("前面各段不署名", texts.dropLast(1).none { "代理商改造" in it })
            assertTrue(texts.all { it.toByteArray(Charsets.UTF_8).size <= 120 })
        }

    @Test
    fun `标题里的换行压成空格，过长的标题截短`() =
        runBlocking {
            val r = titledRouter(channel, "第一行\n第二行" + "长".repeat(150))
            registry.bind(robot, target)
            r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案")))
            r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
            val footer = sentTexts().single().substringAfter("\n---\n` ").removeSuffix(" `")
            assertTrue(footer.startsWith("第一行 第二行"))
            assertEquals(100, footer.length)
            assertTrue(footer.endsWith("…"))
        }

    @Test
    fun `电脑端输入转发到手机时同样署名`() =
        runBlocking {
            val r = titledRouter(channel)
            registry.bind(robot, target)
            r.onSessionEvents("tab-1", listOf(SessionEvent.UserText("改一下登录页")))
            assertEquals(listOf("LOCAL:\n改一下登录页\n\n---\n` imux · Claude Code · 代理商改造 `"), sentTexts())
        }

    @Test
    fun `真实署名经过路由后，长工程名不会挤掉智能体名和会话标题`() =
        runBlocking {
            val label = com.github.izerui.imux.bridge.sessionLabel("工".repeat(200), "Claude Code", "会".repeat(200))
            val r = titledRouter(channel, label)
            registry.bind(robot, target)
            r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案")))
            r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
            val footer = sentTexts().single().substringAfter("\n---\n` ").removeSuffix(" `")
            assertEquals("路由没有再截断", label, footer)
            assertTrue("智能体名还在", footer.contains(" · Claude Code · "))
            assertTrue("会话标题还在", footer.endsWith(" · " + "会".repeat(40) + "…"))
        }

    @Test
    fun `署名放进行内代码，标题号列表号不用转义，带反引号时加长外层`() =
        runBlocking {
            registry.bind(robot, target)
            suspend fun footerOf(
                title: String,
                ch: FakeChannel = FakeChannel(robot),
            ): String {
                val r = titledRouter(ch, title)
                r.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案")))
                r.onTurnCompleted("tab-1", r.currentTurn("tab-1"))
                return ch.sent.single().text.substringAfterLast("\n")
            }
            assertEquals("` # 修复登录 `", footerOf("# 修复登录"))
            assertEquals("` 12. 修复登录 `", footerOf("12. 修复登录"))
            assertEquals("``` 修复 `a` 和 ``b`` ```", footerOf("修复 `a` 和 ``b``"))
        }

    private val label = "\n\n---\n` imux · Claude Code · 代理商改造 `"

    @Test
    fun `等待确认、没有文字回复与结对状态这类提示都署名`() =
        runBlocking {
            val r = titledRouter(channel)
            registry.bind(robot, target)
            r.onWaiting("tab-1", "input needed")
            r.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.TurnEnded))
            r.onStatus("tab-1", "PEER")
            assertEquals(listOf("WAIT(input needed)$label", "NO_REPLY$label", "PEER$label"), sentTexts())
        }

    @Test
    fun `连接状态提示（连接、恢复连接、离线、断开）正文写明工程 · 智能体 · 标题，都不署名`() =
        runBlocking {
            val r = BridgeRouter(
                registry, { owner }, port, { channel }, Texts,
                sessionLabelOf = { "imux · Claude Code · 代理商改造" },
                sessionNameOf = { _, title -> "imux · Claude Code · $title" },
            )
            val binding = (registry.bind(robot, target) as BindResult.Bound).binding
            r.onBound(binding, "imux", "Claude Code", "代理商改造")
            assertEquals("CONNECTED(imux/Claude Code/代理商改造)", sentTexts().last())
            r.onReattached(binding, "imux", "Claude Code", "代理商改造")
            assertEquals("CONNECTED(imux/Claude Code/代理商改造)", sentTexts().last())
            r.onSuspended(binding, "代理商改造")
            assertEquals("SUSPENDED(imux · Claude Code · 代理商改造)", sentTexts().last())
            // 断开时标签可能已关，用调用方记下的标题
            r.onReleased(binding, "关闭前的标题")
            assertEquals("RELEASED(imux · Claude Code · 关闭前的标题)", sentTexts().last())
        }

    @Test
    fun `回应手机消息时连着会话就署名，没连会话不署名`() =
        runBlocking {
            val r = titledRouter(channel)
            r.onInbound(inboundWith("m1", "你好"))
            assertEquals("没连会话", "UNBOUND", sentTexts().last())
            registry.bind(robot, target)
            r.onInbound(inboundWith("m2", "   "))
            assertEquals("连着会话", "EMPTY$label", sentTexts().last())
        }

    @Test
    fun `取不到署名时回复不署名`() =
        runBlocking {
            val untitled = titledRouter(channel, title = null)
            registry.bind(robot, target)
            untitled.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案")))
            untitled.onTurnCompleted("tab-1", untitled.currentTurn("tab-1"))
            assertEquals(listOf("答案"), sentTexts())
        }

    @Test
    fun `每轮只推最后一次工具调用之后的回复，中间过程不推`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.AssistantText("我先看看"),
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("现在改"),
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("改好了"),
                ),
            )
            assertTrue("轮次完成前不推", channel.sent.isEmpty())
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("总结")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("改好了\n\n总结"), sentTexts())
        }

    @Test
    fun `没有工具调用时推整段回复，完成信号重复不重发`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("答案")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("答案"), sentTexts())
        }

    @Test
    fun `完成之后才读到的回复立即推送`() =
        runBlocking {
            registry.bind(robot, target)
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("迟到的结论")))
            assertEquals(listOf("迟到的结论"), sentTexts())
        }

    @Test
    fun `本轮结论与下一轮开头在同一次读取里：按记录里的结束标记先发结论，迟到的 IDE 完成信号不再推新一轮的过程说明`() =
        runBlocking {
            registry.bind(robot, target)
            // IDE 的完成信号属于这一轮
            val firstTurn = router.currentTurn("tab-1")
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.AssistantText("本轮结论"),
                    SessionEvent.TurnEnded,
                    // CLI 里排队的消息在本轮结束后立刻开始
                    SessionEvent.UserText("排队的下一句"),
                    SessionEvent.AssistantText("我先看看"),
                ),
            )
            assertEquals(listOf("本轮结论", "LOCAL:\n排队的下一句"), sentTexts())
            // IDE 的完成信号在轮询之后才到：此时下一轮已经开始，信号属于上一轮，作废
            router.onTurnCompleted("tab-1", firstTurn)
            assertEquals(listOf("本轮结论", "LOCAL:\n排队的下一句"), sentTexts())
            // 下一轮按自己的结束标记发结论
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("下一轮结论"),
                    SessionEvent.TurnEnded,
                ),
            )
            assertEquals(listOf("本轮结论", "LOCAL:\n排队的下一句", "下一轮结论"), sentTexts())
        }

    @Test
    fun `同一次连接里连续两轮：第一轮有结束标记，第二轮缺标记，仍以 IDE 完成信号发出第二轮结论`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.UserText("第一句"),
                    SessionEvent.AssistantText("第一轮结论"),
                    SessionEvent.TurnEnded,
                ),
            )
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.UserText("第二句"),
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("第二轮结论"),
                ),
            )
            assertEquals("没有结束标记时不提前发", listOf("LOCAL:\n第一句", "第一轮结论", "LOCAL:\n第二句"), sentTexts())
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("LOCAL:\n第一句", "第一轮结论", "LOCAL:\n第二句", "第二轮结论"), sentTexts())
        }

    @Test
    fun `记录没有结束标记的标签，仍以 IDE 完成信号发结论`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("结论")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("结论"), sentTexts())
        }

    @Test
    fun `上一轮完成后，由注入消息开启的新一轮，过程说明不提前推送`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("第一轮结论")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            // 斜杠命令或后台任务完成通知开启了新一轮：没有人写的输入
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.TurnStarted,
                    SessionEvent.AssistantText("我先看看日志"),
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("第二轮结论"),
                ),
            )
            assertEquals(listOf("第一轮结论"), sentTexts())
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("第一轮结论", "第二轮结论"), sentTexts())
        }

    @Test
    fun `轮次进行中插话：此前的过程说明不推也不混进结论，电脑输入单独推`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.AssistantText("我先看看日志"),
                    SessionEvent.UserText("顺便改一下 X"),
                    SessionEvent.AssistantText("好的，已经一起改了"),
                ),
            )
            assertEquals(listOf("LOCAL:\n顺便改一下 X"), sentTexts())
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("LOCAL:\n顺便改一下 X", "好的，已经一起改了"), sentTexts())
        }

    @Test
    fun `轮次进行中的注入消息同样丢弃此前的过程说明`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.AssistantText("我先等后台任务"),
                    SessionEvent.TurnStarted,
                    SessionEvent.AssistantText("后台任务完成了，结论是 Y"),
                ),
            )
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("后台任务完成了，结论是 Y"), sentTexts())
        }

    @Test
    fun `等待确认立即推送，不带出未完成的回复`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("还没说完")))
            router.onWaiting("tab-1", "Bash")
            assertEquals(listOf("WAIT(Bash)"), sentTexts())
        }

    @Test
    fun `换绑后上一绑定的待发结果作废`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("旧结果")))
            registry.unbind(robot)
            registry.bind(robot, target)
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `过程说明之后、未收到完成信号就断开：只发断开提示，之后也不补发`() =
        runBlocking {
            val bound = (registry.bind(robot, target) as BindResult.Bound).binding
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("我先看看")))
            registry.unbind(robot)
            router.onReleased(bound, "修复滚动")
            assertEquals(listOf("RELEASED(修复滚动)"), sentTexts())
            // 同一机器人重新绑回来，本轮完成时也不能把断开前的过程说明带出来
            registry.bind(robot, target)
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals(listOf("RELEASED(修复滚动)"), sentTexts())
        }

    @Test
    fun `断开后重新绑定，记录没有结束标记时重新以 IDE 完成信号发结论`() =
        runBlocking {
            val bound = (registry.bind(robot, target) as BindResult.Bound).binding
            router.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("一"), SessionEvent.TurnEnded))
            registry.unbind(robot)
            router.onReleased(bound, "修复滚动")
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.UserText("再来"), SessionEvent.AssistantText("二")))
            router.onTurnCompleted("tab-1", router.currentTurn("tab-1"))
            assertEquals("二", sentTexts().last())
        }

    private val robotB = RobotId("r2")
    private val ownerB = RobotOwner(senderId = "me-b", chatId = "chat-b")
    private val channelB = FakeChannel(robotB)

    /** 两个机器人共用同一标签：换绑时旧机器人 [robot] 让位给 [robotB]。 */
    private val switchRouter =
        BridgeRouter(
            registry,
            { mapOf(robot to owner, robotB to ownerB)[it] },
            port,
            { mapOf(robot to channel, robotB to channelB)[it] },
            Texts,
            notReadyRetryDelayMs = 0,
        )

    /** 与切换机器人的界面操作同序：先解绑旧的、绑定新的，旧绑定的清理随后异步执行。 */
    private fun switchToB(): Binding {
        val old = (registry.bind(robot, target) as BindResult.Bound).binding
        registry.unbind(robot)
        registry.bind(robotB, target)
        return old
    }

    @Test
    fun `换绑后旧绑定的清理晚到，不删新机器人已攒下的回复`() =
        runBlocking {
            val old = switchToB()
            switchRouter.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("新回复")))
            switchRouter.onReleased(old, "修复滚动")
            switchRouter.onTurnCompleted("tab-1", switchRouter.currentTurn("tab-1"))
            assertEquals(listOf("RELEASED(修复滚动)"), channel.sent.map { it.text })
            assertEquals(listOf("新回复"), channelB.sent.map { it.text })
        }

    @Test
    fun `换绑后旧绑定的清理晚到，不清新绑定的完成状态`() =
        runBlocking {
            val old = switchToB()
            switchRouter.onTurnCompleted("tab-1", switchRouter.currentTurn("tab-1"))
            switchRouter.onReleased(old, "修复滚动")
            // 完成之后才读到的回复是迟到的最终输出，应立即发出
            switchRouter.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("迟到的回复")))
            assertEquals(listOf("迟到的回复"), channelB.sent.map { it.text })
        }

    @Test
    fun `换绑后旧绑定的清理晚到，不清新绑定的回显登记`() =
        runBlocking {
            val old = switchToB()
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, switchRouter.onInbound(InboundMessage(robotB, "1", "me-b", "chat-b", "跑测试")))
            switchRouter.onReleased(old, "修复滚动")
            switchRouter.onSessionEvents("tab-1", listOf(SessionEvent.UserText("跑测试")))
            assertTrue(channelB.sent.isEmpty())
        }

    @Test
    fun `换绑机器人：旧机器人只收到断开提示，换绑前攒下的文字作废，不发给新机器人`() =
        runBlocking {
            val old = (registry.bind(robot, target) as BindResult.Bound).binding
            switchRouter.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("结论前半")))
            registry.unbind(robot)
            registry.bind(robotB, target)
            switchRouter.onReleased(old, "修复滚动")
            switchRouter.onTurnCompleted("tab-1", switchRouter.currentTurn("tab-1"))
            assertEquals(listOf("RELEASED(修复滚动)"), channel.sent.map { it.text })
            assertTrue(channelB.sent.isEmpty())
        }

    @Test
    fun `换绑机器人：换绑前的过程说明在之后调用工具时清掉，不发给任何一方`() =
        runBlocking {
            val old = (registry.bind(robot, target) as BindResult.Bound).binding
            switchRouter.onSessionEvents("tab-1", listOf(SessionEvent.AssistantText("我先看看")))
            registry.unbind(robot)
            registry.bind(robotB, target)
            switchRouter.onReleased(old, "修复滚动")
            switchRouter.onSessionEvents(
                "tab-1",
                listOf(
                    SessionEvent.ToolStarted,
                    SessionEvent.AssistantText("结论"),
                ),
            )
            switchRouter.onTurnCompleted("tab-1", switchRouter.currentTurn("tab-1"))
            assertEquals(listOf("RELEASED(修复滚动)"), channel.sent.map { it.text })
            assertEquals(listOf("结论"), channelB.sent.map { it.text })
        }

    @Test
    fun `释放时向原聊天发送断开提示`() =
        runBlocking {
            val bound = (registry.bind(robot, target) as BindResult.Bound).binding
            registry.unbind(robot)
            router.onReleased(bound, "修复滚动")
            assertEquals(listOf("RELEASED(修复滚动)"), sentTexts())
        }

    @Test
    fun `port 抛出异常时返回 UNKNOWN 且回显登记不泄漏`() =
        runBlocking {
            val throwingPort =
                object : TerminalSessionPort {
                    override suspend fun submit(target: SessionTarget, text: String): SubmitResult {
                        throw IllegalStateException("boom")
                    }
                }
            val r = BridgeRouter(registry, { if (it == robot) owner else null }, throwingPort, { if (it == robot) channel else null }, Texts)
            registry.bind(robot, target)
            assertEquals(InboundOutcome.UNKNOWN, r.onInbound(inbound("1", "炸了")))
            assertEquals(listOf("UNKNOWN"), sentTexts())
            // 回显登记已清除：同样文本的本地输入应带标签转发
            channel.sent.clear()
            r.onSessionEvents("tab-1", listOf(SessionEvent.UserText("炸了")))
            assertEquals(listOf("LOCAL:\n炸了"), channel.sent.map { it.text })
        }

    @Test(expected = kotlin.coroutines.cancellation.CancellationException::class)
    fun `port 抛出 CancellationException 时传播且消息 id 不被标记为已见`(): Unit =
        runBlocking {
            val cancellingPort =
                object : TerminalSessionPort {
                    override suspend fun submit(target: SessionTarget, text: String): SubmitResult {
                        throw kotlin.coroutines.cancellation.CancellationException("cancelled")
                    }
                }
            val r = BridgeRouter(registry, { if (it == robot) owner else null }, cancellingPort, { if (it == robot) channel else null }, Texts)
            registry.bind(robot, target)
            try {
                r.onInbound(inbound("1", "取消"))
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                // 重发同一 id 不应被视为 DUPLICATE
                // 换一个不抛异常的 port 来验证
                val normalPort = FakePort()
                val r2 = BridgeRouter(registry, { if (it == robot) owner else null }, normalPort, { if (it == robot) channel else null }, Texts)
                assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, r2.onInbound(inbound("1", "取消")))
                throw e
            }
        }

    @Test
    fun `排队期间绑定变更后不提交到旧终端`() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val suspendingPort =
                object : TerminalSessionPort {
                    val submitted = mutableListOf<Pair<String, String>>()

                    override suspend fun submit(target: SessionTarget, text: String): SubmitResult {
                        gate.await()
                        submitted += target.tabId to text
                        return SubmitResult.SUBMITTED_TO_TERMINAL
                    }
                }
            val r = BridgeRouter(registry, { if (it == robot) owner else null }, suspendingPort, { if (it == robot) channel else null }, Texts)
            registry.bind(robot, target)

            // 第一条消息进入 submit 后挂起
            val job1 = launch { r.onInbound(inbound("1", "先到")) }
            // 让 job1 有时间拿到 submitLock 并进入 submit
            kotlinx.coroutines.yield()
            kotlinx.coroutines.yield()

            // 第二条消息排队等锁
            val deferred2 = async { r.onInbound(inbound("2", "后到")) }
            kotlinx.coroutines.yield()

            // 换绑到另一个终端
            registry.bind(robot, target.copy(tabId = "tab-2"))

            // 放行第一条
            gate.complete(Unit)
            job1.join()

            val outcome2 = deferred2.await()
            // 第二条不应提交到任何终端：检测到绑定已变，提示本人重新发送
            assertEquals(InboundOutcome.REBOUND, outcome2)
            // 只有第一条被提交
            assertEquals(listOf("tab-1" to "先到"), suspendingPort.submitted)
            assertTrue(channel.sent.any { it.text == "REBOUND" })
        }

    @Test
    fun `终端未就绪时由路由有限重试，就绪后提交成功`() =
        runBlocking {
            val scripted = ScriptedPort(listOf(SubmitResult.NOT_READY, SubmitResult.NOT_READY, SubmitResult.SUBMITTED_TO_TERMINAL))
            val r = routerWith(scripted)
            registry.bind(robot, target)
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, r.onInbound(inbound("1", "稍等就绪")))
            assertEquals(List(3) { "tab-1" to "稍等就绪" }, scripted.submitted)
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `手机消息写入结果未知时提示核实且不重试`() = runBlocking {
        val scripted = ScriptedPort(listOf(SubmitResult.UNKNOWN))
        val r = routerWith(scripted)
        registry.bind(robot, target)
        assertEquals(InboundOutcome.UNKNOWN, r.onInbound(inbound("1", "核实")))
        assertEquals(1, scripted.submitted.size)
        assertEquals(listOf("UNKNOWN"), sentTexts())
    }

    @Test
    fun `终端一直未就绪时重试三次后回复未就绪`() =
        runBlocking {
            val scripted = ScriptedPort(listOf(SubmitResult.NOT_READY))
            val r = routerWith(scripted)
            registry.bind(robot, target)
            assertEquals(InboundOutcome.NOT_READY, r.onInbound(inbound("1", "a")))
            assertEquals(3, scripted.submitted.size)
            assertEquals(listOf("NOT_READY"), sentTexts())
        }

    @Test
    fun `未就绪重试期间换绑，不再提交到旧终端`() =
        runBlocking {
            val scripted =
                ScriptedPort(listOf(SubmitResult.NOT_READY)) { call ->
                    if (call == 0) registry.bind(robot, target.copy(tabId = "tab-2"))
                }
            val r = routerWith(scripted)
            registry.bind(robot, target)
            assertEquals(InboundOutcome.REBOUND, r.onInbound(inbound("1", "换绑了")))
            assertEquals(listOf("tab-1" to "换绑了"), scripted.submitted)
            assertEquals(listOf("REBOUND"), sentTexts())
        }

    @Test
    fun `绑定后向本人发送当前连接`() =
        runBlocking {
            val bound = (registry.bind(robot, target) as BindResult.Bound).binding
            router.onBound(bound, "imux", "Codex", "修复终端滚动")
            assertEquals(listOf("CONNECTED(imux/Codex/修复终端滚动)"), sentTexts())
        }

    @Test
    fun `换绑提示按顺序发：被断开一方的提示还在等发送时，新连接的提示不抢先`() =
        runBlocking {
            val occupantRobot = RobotId("occupant")
            val gate = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()

            // 被断开一方的渠道卡在发送上（例如限频等待），直到放行
            class Recording(
                override val robotId: RobotId,
                val held: Boolean,
            ) : ChannelAdapter {
                override val maxTextBytes = 1000

                override suspend fun send(message: OutboundMessage): DeliveryResult {
                    if (held) gate.await()
                    order += "${robotId.value}:${message.text}"
                    return DeliveryResult.Accepted
                }
            }
            val channels = mapOf(robot to Recording(robot, held = false), occupantRobot to Recording(occupantRobot, held = true))
            val r = BridgeRouter(registry, { owner }, port, { channels[it] }, Texts, notReadyRetryDelayMs = 0)
            val occupant = (registry.bind(occupantRobot, target) as BindResult.Bound).binding
            registry.unbind(occupantRobot)
            val bound = (registry.bind(robot, target) as BindResult.Bound).binding

            val job = launch { r.onRebound(listOf(occupant to "旧会话"), bound, "imux", "Codex", "新会话") }
            repeat(5) { yield() }
            assertEquals("断开提示还没发出，连接提示不能先发", emptyList<String>(), order)
            gate.complete(Unit)
            job.join()
            assertEquals(listOf("occupant:RELEASED(旧会话)", "r1:CONNECTED(imux/Codex/新会话)"), order)
        }

    @Test
    fun `绑定没成功时只发断开提示`() =
        runBlocking {
            val old = (registry.bind(robot, target) as BindResult.Bound).binding
            registry.unbind(robot)
            router.onRebound(listOf(old to "旧会话"), null, "imux", "Codex", "新会话")
            assertEquals(listOf("RELEASED(旧会话)"), sentTexts())
        }

    @Test
    fun `已被换绑的旧绑定不再发送当前连接`() =
        runBlocking {
            val old = (registry.bind(robot, target) as BindResult.Bound).binding
            registry.bind(robot, target.copy(tabId = "tab-2"))
            router.onBound(old, "imux", "Codex", "旧会话")
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `提交失败时清除的是提交目标标签上的回显登记`() =
        runBlocking {
            // 提交期间换绑到 tab-2，再失败：必须清 tab-1 上的登记，而不是 tab-2
            val scripted =
                ScriptedPort(listOf(SubmitResult.OFFLINE)) { registry.bind(robot, target.copy(tabId = "tab-2")) }
            val r = routerWith(scripted)
            registry.bind(robot, target)
            assertEquals(InboundOutcome.OFFLINE, r.onInbound(inbound("1", "同一句")))
            // 换回 tab-1 后，电脑上输入的同样文本应带标签转发，不被残留登记吞掉
            registry.bind(robot, target)
            channel.sent.clear()
            r.onSessionEvents("tab-1", listOf(SessionEvent.UserText("同一句")))
            assertEquals(listOf("LOCAL:\n同一句"), sentTexts())
        }

    @Test
    fun `非本人、重复或未绑定时不取回附件`() =
        runBlocking {
            val store = FakeStore(listOf(PlaceResult.Saved("p.png"), PlaceResult.Saved("p.png")))
            val r = routerWith(store)
            assertEquals(InboundOutcome.UNAUTHORIZED, r.onInbound(inboundWith("1", "", FakeAttachment(), sender = "stranger")))
            assertEquals(InboundOutcome.UNBOUND, r.onInbound(inboundWith("2", "", FakeAttachment())))
            registry.bind(robot, target)
            r.onInbound(inboundWith("3", "", FakeAttachment()))
            assertEquals(InboundOutcome.DUPLICATE, r.onInbound(inboundWith("3", "", FakeAttachment())))
            assertEquals(1, store.placed.size)
        }

    @Test
    fun `文字加附件时提交文字与附件行`() =
        runBlocking {
            registry.bind(robot, target)
            val r = routerWith(FakeStore(listOf(PlaceResult.Saved(".imux/a.png"), PlaceResult.Saved(".imux/b.pdf"))))
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, r.onInbound(inboundWith("1", " 看看 ", FakeAttachment(), FakeAttachment(AttachmentKind.FILE))))
            assertEquals(listOf("tab-1" to "看看\n\nATT(.imux/a.png)\nATT(.imux/b.pdf)"), port.submitted)
            assertTrue(channel.sent.isEmpty())
        }

    @Test
    fun `只有附件时用附件提示提交`() =
        runBlocking {
            registry.bind(robot, target)
            val r = routerWith(FakeStore(listOf(PlaceResult.Saved(".imux/a.png"))))
            r.onInbound(inboundWith("1", "", FakeAttachment()))
            assertEquals(listOf("tab-1" to "ONLY(.imux/a.png)"), port.submitted)
        }

    @Test
    fun `部分附件失败时回复一次提示，成功的照常提交`() =
        runBlocking {
            registry.bind(robot, target)
            val r = routerWith(FakeStore(listOf(PlaceResult.Failed("x"), PlaceResult.Saved(".imux/b.png"), PlaceResult.Failed("y"))))
            r.onInbound(inboundWith("1", "", FakeAttachment(), FakeAttachment(), FakeAttachment()))
            assertEquals(listOf("ATT_FAILED"), sentTexts())
            assertEquals(listOf("tab-1" to "ONLY(.imux/b.png)"), port.submitted)
        }

    @Test
    fun `附件全部失败但有文字时，回复提示并照常提交文字`() =
        runBlocking {
            registry.bind(robot, target)
            val r = routerWith(FakeStore(listOf(PlaceResult.TooLarge)))
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, r.onInbound(inboundWith("1", "看看", FakeAttachment(AttachmentKind.VIDEO))))
            assertEquals(listOf("ATT_TOO_LARGE"), sentTexts())
            assertEquals(listOf("tab-1" to "看看"), port.submitted)
        }

    @Test
    fun `附件全部失败且没有文字时不提交`() =
        runBlocking {
            registry.bind(robot, target)
            val r = routerWith(FakeStore(listOf(PlaceResult.Failed("x"), PlaceResult.TooLarge)))
            assertEquals(InboundOutcome.ATTACHMENT_FAILED, r.onInbound(inboundWith("1", "", FakeAttachment(), FakeAttachment())))
            assertEquals(listOf("ATT_TOO_LARGE", "ATT_FAILED"), sentTexts())
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `只有空白文字且没有附件仍按空输入处理`() =
        runBlocking {
            registry.bind(robot, target)
            assertEquals(InboundOutcome.EMPTY, routerWith(FakeStore(emptyList())).onInbound(inboundWith("1", "  ")))
        }

    @Test
    fun `附件失败原因记一条警告，只含原因`() =
        runBlocking {
            registry.bind(robot, target)
            val warnings = mutableListOf<String>()
            val r =
                BridgeRouter(
                    registry,
                    { if (it == robot) owner else null },
                    port,
                    { if (it == robot) channel else null },
                    Texts,
                    attachmentStore = FakeStore(listOf(PlaceResult.Failed("HTTP 404"), PlaceResult.Saved(".imux/b.png"), PlaceResult.TooLarge)),
                    notReadyRetryDelayMs = 0,
                    onWarning = { warnings += it },
                )
            r.onInbound(inboundWith("1", "看看", FakeAttachment(), FakeAttachment(), FakeAttachment()))
            assertEquals(1, warnings.size)
            assertTrue(warnings[0].contains("HTTP 404"))
            assertFalse(warnings[0].contains(owner.senderId))
            assertFalse(warnings[0].contains(owner.chatId))
            assertFalse(warnings[0].contains("看看"))
        }

    // ---- 等待的开始与结束 ----

    @Test
    fun `空闲会话关闭弹框后手机消息能提交且不发送完成提示`() =
        runBlocking {
            registry.bind(robot, target)
            val tracker = RuntimeStatusTracker()
            suspend fun observe(status: String) {
                val outcome = tracker.completedSince(
                    mapOf("s1" to ClaudeRuntimeSession("s1", pid = 1, kind = "interactive", status = status, cwd = "/p")),
                )
                outcome.waiting.forEach { router.onWaiting("tab-1", it.reason) }
                outcome.resumed.forEach { router.onResumed("tab-1") }
                outcome.completed.forEach { router.onTurnCompleted("tab-1", router.currentTurn("tab-1")) }
            }
            observe("idle")
            observe("waiting")
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("1", "继续")))
            observe("idle")
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("2", "继续")))
            router.onQuiet("tab-1")
            assertEquals(listOf("tab-1" to "继续"), port.submitted)
            assertEquals(listOf("WAIT(null)", "DIALOG_OPEN"), sentTexts())
        }

    @Test
    fun `认不出的框：只提示到 IDE 中处理，手机的话不提交；退出等待后照常提交`() =
        runBlocking {
            registry.bind(robot, target)
            router.onWaiting("tab-1", "dialog open")
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("1", "继续")))
            router.onSessionEvents("tab-1", listOf(SessionEvent.ToolStarted, SessionEvent.AssistantText("好的")))
            assertEquals("记录里的输出说明不了等待已结束", InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("2", "继续")))
            router.onResumed("tab-1")
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("3", "继续")))
            assertEquals(listOf("tab-1" to "继续"), port.submitted)
        }

    @Test
    fun `本轮结束（IDE 完成或结束标记）后：等待已过去，手机的话照常提交`() =
        runBlocking {
            registry.bind(robot, target)
            for ((name, complete) in listOf<Pair<String, suspend (BridgeRouter) -> Unit>>(
                "IDE 完成" to { it.onTurnCompleted("tab-1", it.currentTurn("tab-1")) },
                "结束标记" to { it.onSessionEvents("tab-1", listOf(SessionEvent.TurnEnded)) },
            )) {
                val p = FakePort()
                val r = routerWith(p)
                r.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.ToolStarted))
                r.onWaiting("tab-1", "permission prompt")
                complete(r)
                assertEquals(name, InboundOutcome.SUBMITTED_TO_TERMINAL, r.onInbound(inbound("x$name", "1")))
                assertEquals(name, listOf("tab-1" to "1"), p.submitted)
            }
        }

    @Test
    fun `上一轮的完成信号迟到，不清当前轮的等待`() =
        runBlocking {
            registry.bind(robot, target)
            val previous = router.currentTurn("tab-1")
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted))
            router.onWaiting("tab-1", "dialog open")
            router.onTurnCompleted("tab-1", previous)
            assertEquals(InboundOutcome.DIALOG_OPEN, router.onInbound(inbound("1", "1")))
            assertTrue(port.submitted.isEmpty())
        }

    @Test
    fun `新一轮、中断或记录重启后：等待已过去，手机的话照常提交`() =
        runBlocking {
            registry.bind(robot, target)
            for ((name, skip) in listOf<Pair<String, suspend (BridgeRouter) -> Unit>>(
                "新一轮" to { it.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted)) },
                "中断" to { it.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted)) },
                "记录重启" to { it.onTranscriptRestarted("tab-1") },
            )) {
                val p = FakePort()
                val r = routerWith(p)
                r.onWaiting("tab-1", "input needed")
                skip(r)
                assertEquals(name, InboundOutcome.SUBMITTED_TO_TERMINAL, r.onInbound(inbound("x$name", "2")))
                assertEquals(name, listOf("tab-1" to "2"), p.submitted)
            }
        }

    @Test
    fun `停止词各自中断这一轮不贴进终端`() =
        runBlocking {
            registry.bind(robot, target)
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("1", "停止")))
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("2", "停")))
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("3", "STOP")))
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("4", "Esc")))
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("5", " 停止。")))
            assertEquals(List(5) { "tab-1" to true }, port.stops)
            assertTrue(port.submitted.isEmpty())
            // 中断了一轮不回执，等记录里的中断推「本轮已中断」
            assertTrue(channel.sent.isEmpty())
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted))
            assertEquals(listOf("INTERRUPTED"), sentTexts())
        }

    @Test
    fun `句子里带停止词照常提交不停止`() =
        runBlocking {
            registry.bind(robot, target)
            assertEquals(InboundOutcome.SUBMITTED_TO_TERMINAL, router.onInbound(inbound("1", "停止使用旧接口")))
            assertEquals(listOf("tab-1" to "停止使用旧接口"), port.submitted)
            assertTrue(port.stops.isEmpty())
        }

    @Test
    fun `本轮已结束时停止不中断一轮只停后台并告知`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.AssistantText("好了"), SessionEvent.TurnEnded))
            channel.sent.clear()
            assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("1", "停止")))
            assertEquals(listOf("tab-1" to false), port.stops)
            assertEquals(listOf("BACKGROUND_STOPPED"), sentTexts())
        }

    @Test
    fun `没有能停的时告知没有在执行`() =
        runBlocking {
            registry.bind(robot, target)
            router.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.TurnEnded))
            channel.sent.clear()
            port.stopResult = StopResult.NOTHING_TO_STOP
            assertEquals(InboundOutcome.NOTHING_TO_STOP, router.onInbound(inbound("1", "停止")))
            assertEquals(listOf("NOTHING_TO_STOP"), sentTexts())
        }

    @Test
    fun `终端离线时停止回复离线`() =
        runBlocking {
            registry.bind(robot, target)
            port.stopResult = StopResult.OFFLINE
            assertEquals(InboundOutcome.OFFLINE, router.onInbound(inbound("1", "stop")))
            assertEquals(listOf("tab-1" to true), port.stops)
            assertEquals(listOf("OFFLINE"), sentTexts())
        }

    // ── 停止后等不到中断：如实告诉手机 ──

    private val stopClocked =
        BridgeRouter(registry, { if (it == robot) owner else null }, port, { if (it == robot) channel else null }, Texts, now = { clock }, stopGraceMs = 5_000)

    @Test
    fun `停止后等到中断时只推本轮已中断`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onInbound(inbound("1", "停止"))
            stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted))
            clock += 10_000
            stopClocked.onQuiet("tab-1")
            assertEquals(listOf("INTERRUPTED"), sentTexts())
        }

    @Test
    fun `停止后迟迟没有中断时如实告诉手机，只说一次`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onInbound(inbound("1", "停"))
            clock += 4_000
            stopClocked.onQuiet("tab-1")
            assertTrue("没到等待时间不说", channel.sent.isEmpty())
            clock += 2_000
            stopClocked.onQuiet("tab-1")
            stopClocked.onQuiet("tab-1")
            assertEquals(listOf("STOP_UNCONFIRMED"), sentTexts())
        }

    @Test
    fun `只停后台任务时已经回过，不再等中断`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.TurnEnded))
            channel.sent.clear()
            stopClocked.onInbound(inbound("1", "停止"))
            clock += 10_000
            stopClocked.onQuiet("tab-1")
            assertEquals(listOf("BACKGROUND_STOPPED"), sentTexts())
        }

    @Test
    fun `停止后这一轮由完成信号结束时不再说停止没生效`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onInbound(inbound("1", "停止"))
            stopClocked.onTurnCompleted("tab-1", stopClocked.currentTurn("tab-1"))
            clock += 10_000
            stopClocked.onQuiet("tab-1")
            assertFalse(sentTexts().contains("STOP_UNCONFIRMED"))
        }

    @Test
    fun `按完后台停止键之前就读到中断时，不再补说停止没生效`() =
        runBlocking {
            registry.bind(robot, target)
            port.duringStop = { stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnInterrupted)) }
            stopClocked.onInbound(inbound("1", "停止"))
            clock += 10_000
            stopClocked.onQuiet("tab-1")
            assertEquals(listOf("INTERRUPTED"), sentTexts())
        }

    @Test
    fun `空闲后弹过等待提醒的会话发停止时只停后台，不按 Esc`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.TurnEnded))
            stopClocked.onWaiting("tab-1", "idle")
            channel.sent.clear()
            stopClocked.onInbound(inbound("1", "停"))
            assertEquals(listOf("tab-1" to false), port.stops)
            assertEquals(listOf("BACKGROUND_STOPPED"), sentTexts())
        }

    @Test
    fun `终端离线时停止只回离线，之后不再补说停止没生效`() =
        runBlocking {
            registry.bind(robot, target)
            port.stopResult = StopResult.OFFLINE
            stopClocked.onInbound(inbound("1", "停止"))
            clock += 10_000
            stopClocked.onQuiet("tab-1")
            assertEquals(listOf("OFFLINE"), sentTexts())
        }

    @Test
    fun `手机发的话进了记录、这一轮也结束后，停止马上按空闲处理`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onInbound(inbound("1", "跑一下测试"))
            stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.UserText("跑一下测试"), SessionEvent.TurnEnded))
            clock += 5_000
            stopClocked.onInbound(inbound("2", "停"))
            assertEquals(listOf("tab-1" to false), port.stops)
        }

    @Test
    fun `手机在自定义审查里发停止时停掉会话且不误报电脑关闭`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val menu = CodexReviewMenu("Custom review instructions", emptyList(), -1)
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("stop", "停止")))
        port.reviewMenu = null
        router.onCodexReviewMenu(binding, null)
        assertEquals(listOf("tab-1" to true), port.stops)
        assertTrue(port.reviewAnswers.isEmpty())
        assertTrue(port.submitted.isEmpty())
        assertEquals(1, sentTexts().size)
    }

    @Test
    fun `手机发停止前电脑已关掉审查菜单仍通知电脑关闭`() = runBlocking {
        val binding = (registry.bind(robot, target) as BindResult.Bound).binding
        val menu = CodexReviewMenu("Select a review preset", listOf("base"), 0)
        port.reviewMenu = menu
        router.onCodexReviewMenu(binding, menu)
        port.reviewMenu = null
        assertEquals(InboundOutcome.STOPPED, router.onInbound(inbound("stop", "停止")))
        router.onCodexReviewMenu(binding, null)
        assertTrue(sentTexts().last().contains(Texts.reviewClosed(menu.title)))
    }


    @Test
    fun `这一轮已经结束时，手机刚发的话还没进记录也按空闲处理，只停后台`() =
        runBlocking {
            registry.bind(robot, target)
            stopClocked.onSessionEvents("tab-1", listOf(SessionEvent.TurnStarted, SessionEvent.TurnEnded))
            // 斜杠命令在记录里是改写后的样子，这条登记永远对不上；它只管不回显，不能推翻「已结束」
            stopClocked.onInbound(inbound("1", "/compact"))
            stopClocked.onInbound(inbound("2", "停"))
            assertEquals(listOf("tab-1" to false), port.stops)
        }
}
