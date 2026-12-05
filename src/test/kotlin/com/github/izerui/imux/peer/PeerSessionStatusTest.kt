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
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 单次审查内部也是靠绑定实现的，此前查结对状态时 `enabled` 会是 true，模型会以为持续结对开着，
 * 用户问「结对开着吗」得到错误回答。单次审查进行中要如实区分。
 */
class PeerSessionStatusTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun coordinator(entered: CountDownLatch, gate: CountDownLatch) = PeerCoordinator(
        project = testProject(),
        projectPath = "/tmp/test-project",
        model = SessionListModel(scan = { emptyList() }, clock = Instant::now),
        viewOf = { null },
        coroutineScope = scope,
        shell = "/bin/zsh",
        edtDispatcher = Dispatchers.Unconfined,
        peerMaxRounds = { 5 },
        runCli = { _, _, _, _, _, _, _, _ -> entered.countDown(); gate.await(5, TimeUnit.SECONDS); "PASS" },
        resolveMcpConfig = { PeerMcpConfig(null, null, null) },
        buildPrompt = { _, _ -> "test prompt" },
        sendAutoFeedback = { _, _ -> true },
        onFeedbackUndelivered = { _, _ -> },
        onOneShotPassed = {},
    )

    private fun status(c: PeerCoordinator) =
        PeerSessionTools(AgentType.CLAUDE, sessionKey = { "s1" }, coordinator = { c }).status().value

    @Test
    fun `单次审查进行中显示没有开着持续结对，但正在审查且是单次审查`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val c = coordinator(entered, gate)
        try {
            c.reviewOnce("s1", AgentType.CODEX, null, keepPairing = false)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val value = status(c)
            assertEquals(false, value["enabled"].asBoolean)
            assertEquals(true, value["reviewing"].asBoolean)
            assertEquals(true, value["one_time_review"].asBoolean)
            assertEquals("codex", value["partner"].asString)
        } finally {
            gate.countDown()
            c.dispose()
            scope.cancel()
        }
    }

    @Test
    fun `持续结对时如实显示开着，且不是单次审查`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1).apply { countDown() }
        val c = coordinator(entered, gate)
        try {
            c.bind("s1", AgentType.CODEX)
            val value = status(c)
            assertEquals(true, value["enabled"].asBoolean)
            assertEquals(false, value["one_time_review"].asBoolean)
        } finally {
            c.dispose()
            scope.cancel()
        }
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
