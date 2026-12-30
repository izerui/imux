package com.github.izerui.imux.peer

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.SessionListModel
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 审查对外报告的节点：手机端靠它分清「还在审、先别发」和「已经空闲」，
 * 所以每个开始之后都要恰好有一个结局，被取消、停止结对、主会话开新一轮也不例外，且不重复报告。
 */
class PeerReviewEventsTest {
    private val events = ConcurrentLinkedQueue<PeerReviewEvent>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun coordinator(
        maxRounds: Int = 5,
        sendAutoFeedback: (suspend (String, String) -> Boolean)? = { _, _ -> true },
        resolveMcp: (AgentType) -> PeerMcpConfig = { PeerMcpConfig(null, null, null) },
        runCli: (AgentType, List<String>, Path, String, Map<String, String>, Long, (Process?) -> Unit, (PeerProgressEvent) -> Unit) -> String?,
    ): PeerCoordinator =
        PeerCoordinator(
            project = testProject(),
            projectPath = "/tmp/test-project",
            model = SessionListModel(scan = { emptyList() }, clock = Instant::now),
            viewOf = { null },
            coroutineScope = scope,
            shell = "/bin/zsh",
            edtDispatcher = Dispatchers.Unconfined,
            peerMaxRounds = { maxRounds },
            runCli = runCli,
            resolveMcpConfig = resolveMcp,
            buildPrompt = { _, _ -> "test prompt" },
            sendAutoFeedback = sendAutoFeedback,
            onFeedbackUndelivered = { _, _ -> },
            onOneShotPassed = {},
        ).also { c -> c.addReviewListener(c) { events += it } }

    private fun output(text: String): (AgentType, List<String>, Path, String, Map<String, String>, Long, (Process?) -> Unit, (PeerProgressEvent) -> Unit) -> String? =
        { _, _, _, _, _, _, _, _ -> text }

    /** 等审查这一轮彻底收尾（finally 已跑完）。 */
    private fun awaitIdle(coordinator: PeerCoordinator, start: () -> Unit) {
        val idle = CountDownLatch(1)
        coordinator.addStateListener(coordinator) { key -> if (key == "s1" && coordinator.status("s1")?.running != true && events.size >= 2) idle.countDown() }
        start()
        assertTrue("审查应在时限内结束", idle.await(5, TimeUnit.SECONDS))
    }

    private fun <T> using(coordinator: PeerCoordinator, block: (PeerCoordinator) -> T): T =
        try {
            block(coordinator)
        } finally {
            coordinator.dispose()
            scope.cancel()
        }

    private fun codeLease(onRelease: () -> Unit) = com.github.izerui.imux.code.CodeToolsLease(
        com.github.izerui.imux.launch.TerminalMcpServer("imux_code", "http://127.0.0.1:63342/imux/code-mcp", "IMUX_CODE_TOKEN"),
        mapOf("IMUX_CODE_URL" to "http://127.0.0.1:63342/imux/code-mcp", "IMUX_CODE_TOKEN" to "code-token"),
        null,
        revoke = onRelease,
    )

    @Test
    fun `挂了查调用链工具时命令和环境带上工具，审查结束撤销凭证，审查提示词不再重复追加（核对调用链写在引导词里）`() {
        var prompt: String? = null
        var command: List<String>? = null
        var environment: Map<String, String>? = null
        var released = 0
        val c = coordinator(
            resolveMcp = { PeerMcpConfig(null, null, null, codeLease { released++ }) },
            runCli = { _, cmd, _, p, env, _, _, _ -> prompt = p; command = cmd; environment = env; "PASS" },
        )
        using(c) {
            it.bind("s1", AgentType.CLAUDE)
            awaitIdle(it) { it.onTurnCompleted("s1") }
        }
        assertEquals("test prompt", prompt)
        assertTrue(command!!.last().contains("imux_code"))
        assertEquals("code-token", environment!!["IMUX_CODE_TOKEN"])
        assertEquals(1, released)
    }

    @Test
    fun `没挂查调用链工具时审查提示词原样发出`() {
        var prompt: String? = null
        using(coordinator(runCli = { _, _, _, p, _, _, _, _ -> prompt = p; "PASS" })) {
            it.bind("s1", AgentType.CLAUDE)
            awaitIdle(it) { it.onTurnCompleted("s1") }
        }
        assertEquals("test prompt", prompt)
    }

    @Test
    fun `副驾驶命令启动失败时也撤销查调用链工具的凭证`() {
        var released = 0
        val c = coordinator(
            resolveMcp = { PeerMcpConfig(null, null, null, codeLease { released++ }) },
            runCli = { _, _, _, _, _, _, _, _ -> throw IllegalStateException("cli missing") },
        )
        using(c) {
            it.bind("s1", AgentType.CLAUDE)
            awaitIdle(it) { it.onTurnCompleted("s1") }
        }
        assertEquals(1, released)
    }

    @Test
    fun `持续结对通过：先报开始再报通过`() =
        using(coordinator(runCli = output("PASS"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            val list = events.toList()
            assertEquals(PeerReviewEvent.Started("s1", AgentType.CODEX, round = 1, oneShot = false), list[0])
            assertEquals(PeerOutcomeKind.PASSED, (list[1] as PeerReviewEvent.Finished).outcome.kind)
            assertEquals(2, list.size)
        }

    @Test
    fun `意见自动注入时带上原文`() =
        using(coordinator(runCli = output("第 12 行空指针，请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            val finished = events.last() as PeerReviewEvent.Finished
            assertEquals(PeerOutcomeKind.FEEDBACK, finished.outcome.kind)
            assertEquals("第 12 行空指针，请修复", finished.feedback)
        }

    @Test
    fun `意见没送到终端时报告审查中断，不让手机一直等`() =
        using(coordinator(sendAutoFeedback = null, runCli = output("请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            assertEquals(PeerReviewEvent.Stopped("s1", AgentType.CODEX, PeerStopReason.INTERRUPTED), events.last())
            assertEquals(2, events.size)
        }

    @Test
    fun `连续注入达到上限后，下一轮结束报告不再审查`() =
        using(coordinator(maxRounds = 1, runCli = output("请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            events.clear()
            // 注入的意见让主会话又跑了一轮，这一轮结束
            c.onTurnCompleted("s1")
            assertEquals(listOf(PeerReviewEvent.Stopped("s1", AgentType.CODEX, PeerStopReason.MAX_ROUNDS, maxRounds = 1)), events.toList())
        }

    /** 到上限只在手机上说过；IDE 靠 pausedAtLimit 显示「自动审查已暂停」，否则按钮仍是就绪、看不出为什么停了。 */
    @Test
    fun `达到上限后记下暂停，用户再发消息时解除`() =
        using(coordinator(maxRounds = 1, runCli = output("请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            assertEquals(null, c.pausedAtLimit("s1"))

            c.onTurnCompleted("s1")
            assertEquals(1, c.pausedAtLimit("s1"))

            c.onTurnStarted("s1")
            assertEquals(null, c.pausedAtLimit("s1"))
        }

    @Test
    fun `暂停中换伙伴重新开启，暂停状态随之清掉`() {
        using(coordinator(maxRounds = 1, runCli = output("请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            c.onTurnCompleted("s1")
            assertEquals(1, c.pausedAtLimit("s1"))

            c.bind("s1", AgentType.CLAUDE)
            assertEquals(null, c.pausedAtLimit("s1"))
        }
    }

    @Test
    fun `暂停中停止结对后查不到暂停状态`() =
        using(coordinator(maxRounds = 1, runCli = output("请修复"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            c.onTurnCompleted("s1")
            assertEquals(1, c.pausedAtLimit("s1"))

            c.unbind("s1")
            assertEquals(null, c.pausedAtLimit("s1"))
        }

    @Test
    fun `单次审查标明是单次`() =
        using(coordinator(runCli = output("PASS"))) { c ->
            awaitIdle(c) { c.reviewOnce("s1", AgentType.CLAUDE, null) }
            assertEquals(PeerReviewEvent.Started("s1", AgentType.CLAUDE, round = 1, oneShot = true), events.first())
            assertEquals(PeerOutcomeKind.PASSED, (events.last() as PeerReviewEvent.Finished).outcome.kind)
        }

    /**
     * 单次审查没交出结论就被新一轮打断：桌面上得留下「已中止」，否则审查中的提示一撤什么都不剩。
     * 手机已经收到 TURN_STARTED 那条中止，不再另发结果。
     */
    @Test
    fun `单次审查中开了新一轮：留下已中止并带上原审查要求，手机只收到中止`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.reviewOnce("s1", AgentType.CODEX, "重点看边界")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)

            val outcome = c.lastOutcome("s1")
            assertEquals(PeerOutcomeKind.INTERRUPTED, outcome?.kind)
            assertEquals(AgentType.CODEX, outcome?.targetAgentType)
            assertEquals("重新审查要按原来的要求审", "重点看边界", outcome?.instruction)
            assertEquals(null, c.boundTarget("s1"))
            assertEquals(
                listOf(
                    PeerReviewEvent.Started("s1", AgentType.CODEX, round = 1, oneShot = true),
                    PeerReviewEvent.Stopped("s1", AgentType.CODEX, PeerStopReason.TURN_STARTED),
                ),
                events.toList(),
            )
        }
    }

    @Test
    fun `已中止的提示熬过同一轮的重复开始信号，到下一次任务开始才消失`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.reviewOnce("s1", AgentType.CODEX, null)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)
            assertEquals(PeerOutcomeKind.INTERRUPTED, c.lastOutcome("s1")?.kind)

            c.onTurnStarted("s1")
            assertEquals("同一轮再报一次开始（Pi 的用户消息之后轮询又看到进入工作态）不能清掉", PeerOutcomeKind.INTERRUPTED, c.lastOutcome("s1")?.kind)
            c.onTurnCompleted("s1")
            assertEquals("本轮结束时仍要看得到", PeerOutcomeKind.INTERRUPTED, c.lastOutcome("s1")?.kind)
            c.onTurnStarted("s1")
            assertEquals(null, c.lastOutcome("s1"))
        }
    }

    /**
     * Pi 收到用户消息就报一次开始，运行态轮询稍后对同一轮再报一次。被打断的这一轮里点「重新审查」，
     * 必须预约到本轮结束：立即开审会被迟到的那次开始信号再取消一次，用户又看到中止。
     */
    @Test
    fun `被打断的这一轮里重新审查：预约到本轮结束，同一轮迟到的开始信号不取消它`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val instructions = ConcurrentLinkedQueue<String>()
        val cli = blockingCli(entered, release)
        using(coordinator(runCli = { a, b, d, prompt, f, g, h, i -> calls.incrementAndGet(); instructions += prompt; cli(a, b, d, prompt, f, g, h, i) })) { c ->
            c.reviewOnce("s1", AgentType.CODEX, "重点看边界")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)

            c.retryInterrupted("s1")
            assertEquals("提示随之消失", null, c.lastOutcome("s1"))
            assertEquals("不是立即开审", null, c.boundTarget("s1"))
            assertEquals(AgentType.CODEX, c.scheduledReview("s1"))

            c.onTurnStarted("s1")
            assertEquals("同一轮迟到的开始信号不能取消预约", AgentType.CODEX, c.scheduledReview("s1"))
            assertEquals(1, calls.get())

            c.onTurnCompleted("s1")
            Thread.sleep(300)
            assertEquals("本轮结束后审查一次", 2, calls.get())
            assertTrue("沿用原审查要求", instructions.last().contains("重点看边界"))
            assertEquals(PeerOutcomeKind.PASSED, c.lastOutcome("s1")?.kind)
        }
    }

    @Test
    fun `被打断的那一轮已经结束后重新审查：立即开审并沿用原审查要求`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val instructions = ConcurrentLinkedQueue<String>()
        val cli = blockingCli(entered, release)
        using(coordinator(runCli = { a, b, d, prompt, f, g, h, i -> instructions += prompt; cli(a, b, d, prompt, f, g, h, i) })) { c ->
            c.reviewOnce("s1", AgentType.CODEX, "重点看边界")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)
            c.onTurnCompleted("s1")
            assertEquals(PeerOutcomeKind.INTERRUPTED, c.lastOutcome("s1")?.kind)

            c.retryInterrupted("s1")
            assertEquals("新审查一开始，旧的中止就过时了", null, c.lastOutcome("s1"))
            assertEquals(null, c.scheduledReview("s1"))
            Thread.sleep(200)
            assertEquals(2, instructions.size)
            assertTrue(instructions.last().contains("重点看边界"))
            assertEquals(PeerOutcomeKind.PASSED, c.lastOutcome("s1")?.kind)
        }
    }

    /** Codex、Pi 按 Esc 停下报的是中断不是完成；主会话已经停了，重新审查要立即开审，下一条消息也要清掉提示。 */
    @Test
    fun `被打断的那一轮按 Esc 中断后：不启动审查，下一次任务开始清掉提示`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val cli = blockingCli(entered, release)
        using(coordinator(runCli = { a, b, d, e, f, g, h, i -> calls.incrementAndGet(); cli(a, b, d, e, f, g, h, i) })) { c ->
            c.reviewOnce("s1", AgentType.CODEX, null)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)

            c.onTurnAborted("s1")
            assertEquals("中断本身不清提示", PeerOutcomeKind.INTERRUPTED, c.lastOutcome("s1")?.kind)
            assertEquals("中断不启动审查", 1, calls.get())

            c.onTurnStarted("s1")
            assertEquals("中断之后的新任务清掉提示", null, c.lastOutcome("s1"))
        }
    }

    @Test
    fun `被打断的那一轮按 Esc 中断后点重新审查：立即开审而不是预约`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.reviewOnce("s1", AgentType.CODEX, null)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)

            c.onTurnAborted("s1")
            c.retryInterrupted("s1")
            assertEquals(null, c.scheduledReview("s1"))
            Thread.sleep(200)
            assertEquals(PeerOutcomeKind.PASSED, c.lastOutcome("s1")?.kind)
        }
    }

    @Test
    fun `处理审查意见的那一轮按 Esc 中断后可以再预约审查`() =
        using(coordinator(runCli = output("请修复第 3 行"))) { c ->
            awaitIdle(c) { c.reviewOnce("s1", AgentType.CODEX, null) }
            assertEquals(PeerScheduleResult.FEEDBACK_TURN, c.scheduleReviewOnce("s1", AgentType.CODEX, null))
            c.onTurnAborted("s1")
            assertEquals(PeerScheduleResult.SCHEDULED, c.scheduleReviewOnce("s1", AgentType.CODEX, null))
        }

    /** 持续结对下这一轮结束还会再审，打断不算中止，不留提示，免得每发一条消息就弹一次。 */
    @Test
    fun `持续结对审查中开了新一轮不留已中止`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.bind("s1", AgentType.CODEX)
            c.onTurnCompleted("s1")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.onTurnStarted("s1")
            release.countDown()
            Thread.sleep(200)
            assertEquals(null, c.lastOutcome("s1"))
        }
    }

    @Test
    fun `单次审查已交出结论后新一轮开始不留已中止`() =
        using(coordinator(runCli = output("PASS"))) { c ->
            awaitIdle(c) { c.reviewOnce("s1", AgentType.CODEX, null) }
            c.onTurnStarted("s1")
            assertEquals(null, c.lastOutcome("s1"))
        }

    private fun blockingCli(entered: CountDownLatch, release: CountDownLatch) =
        { _: AgentType, _: List<String>, _: Path, _: String, _: Map<String, String>, _: Long, _: (Process?) -> Unit, _: (PeerProgressEvent) -> Unit ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            "PASS"
        }

    private fun stoppedWhileRunning(
        reason: PeerStopReason,
        stop: (PeerCoordinator) -> Unit,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.bind("s1", AgentType.CODEX)
            c.onTurnCompleted("s1")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            stop(c)
            release.countDown()
            Thread.sleep(200)
            val list = events.toList()
            assertEquals(2, list.size)
            assertEquals(PeerReviewEvent.Stopped("s1", AgentType.CODEX, reason), list[1])
        }
    }

    @Test
    fun `审查中取消：报告已取消，之后跑完的结果不再报告`() = stoppedWhileRunning(PeerStopReason.CANCELLED) { it.cancelCurrentRun("s1") }

    @Test
    fun `审查中停止结对：报告已停止`() = stoppedWhileRunning(PeerStopReason.UNBOUND) { it.unbind("s1") }

    @Test
    fun `审查中主会话开了新一轮：报告审查中止`() = stoppedWhileRunning(PeerStopReason.TURN_STARTED) { it.onTurnStarted("s1") }

    @Test
    fun `审查中换了伙伴：报告已取消`() = stoppedWhileRunning(PeerStopReason.CANCELLED) { it.bind("s1", AgentType.CLAUDE) }

    @Test
    fun `审查中标签换成了另一个会话：按新会话报告审查中止`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        using(coordinator(runCli = blockingCli(entered, release))) { c ->
            c.bind("s1", AgentType.CODEX)
            c.onTurnCompleted("s1")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.migrateSessionKey("s1", "s2")
            release.countDown()
            Thread.sleep(200)
            assertEquals(PeerReviewEvent.Stopped("s2", AgentType.CODEX, PeerStopReason.SESSION_CHANGED), events.last())
            assertEquals(2, events.size)
        }
    }

    @Test
    fun `没有在途审查时停止结对或开新一轮不报告`() =
        using(coordinator(runCli = output("PASS"))) { c ->
            c.bind("s1", AgentType.CODEX)
            awaitIdle(c) { c.onTurnCompleted("s1") }
            events.clear()
            c.onTurnStarted("s1")
            c.cancelCurrentRun("s1")
            c.unbind("s1")
            assertEquals(emptyList<PeerReviewEvent>(), events.toList())
        }

    private fun testProject(): Project =
        Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { proxy, method, args ->
            when (method.name) {
                "getBasePath" -> "/tmp/test-project"
                "isDisposed" -> false
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "TestProject"
                else -> if (method.returnType == java.lang.Boolean.TYPE) false else null
            }
        } as Project
}
