package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.model.AgentType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class SessionLinkToolsTest {
    private val me = LinkedTab("t-me", "s-me", AgentType.CLAUDE, "我", running = true, active = true, transcript = Path.of("/me.jsonl"))
    private val codex = LinkedTab(
        "t-codex", "s-codex", AgentType.CODEX, "改登录页", running = true, active = true,
        progress = "改 Login.kt", progressPercent = 40, reportedAt = 0, transcript = Path.of("/codex.jsonl"),
    )

    private class Fake(var tabs: List<LinkedTab>) {
        val submitted = mutableListOf<Pair<String, String>>()
        var outcomes = ArrayDeque<LinkSubmit>()
        var pauses = 0
        val historyCalls = mutableListOf<Int>()
        val ongoingFlags = mutableListOf<Boolean>()
        fun tools(now: Long = 0, rate: LinkRateLimit = LinkRateLimit()) = SessionLinkTools(
            selfTabId = "t-me",
            tabs = { tabs },
            transcriptOf = { id -> tabs.firstOrNull { it.sessionId == id }?.let { it.agent to it.transcript!! } },
            editedFiles = { _, file -> if (file == Path.of("/me.jsonl")) listOf("src/Login.kt", "a.kt") else listOf("src/Login.kt", "b.kt") },
            history = { _, _, limit, ongoing -> historyCalls += limit; ongoingFlags += ongoing; LinkedHistory(listOf(LinkedExchange("问", "答", ongoing)), partial = false) },
            submit = { tab, text -> submitted += tab to text; outcomes.removeFirstOrNull() ?: LinkSubmit.SUBMITTED },
            message = { key, _ -> "<$key>" },
            rateLimit = rate,
            clock = { now },
            pause = { pauses++ },
        )
    }

    @Test
    fun `列出其他会话：不含自己，带状态进度改过的文件与重叠部分`() = runBlocking {
        val result = Fake(listOf(me, codex)).tools(now = 5 * 60_000).list()
        assertFalse(result.failed)
        assertEquals("s-me", result.value.getAsJsonObject("you")["session_id"].asString)
        val sessions = result.value.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals(listOf("s-codex"), sessions.map { it["session_id"].asString })
        val other = sessions.single()
        assertEquals("codex", other["agent"].asString)
        assertEquals("working", other["state"].asString)
        assertEquals("改 Login.kt", other.getAsJsonObject("progress")["message"].asString)
        assertEquals(5, other.getAsJsonObject("progress")["minutes_ago"].asInt)
        assertEquals(listOf("src/Login.kt", "b.kt"), other.getAsJsonArray("edited_files").map { it.asString })
        assertEquals(listOf("src/Login.kt"), other.getAsJsonArray("overlaps_with_you").map { it.asString })
        assertEquals("/codex.jsonl", other["transcript_path"].asString)
    }

    @Test
    fun `会话状态逐一对应：已退出、启动中不给编号、等你确认、空闲`() = runBlocking {
        val tabs = listOf(
            me,
            LinkedTab("t1", "s1", AgentType.PI, "退出的", running = false),
            LinkedTab("t2", null, AgentType.FREEHAND, "刚启动", running = true),
            LinkedTab("t3", "s3", AgentType.CODEX, "等确认", running = true, active = true, waiting = true),
            LinkedTab("t4", "s4", AgentType.CLAUDE, "闲着", running = true),
        )
        val sessions = Fake(tabs).tools().list().value.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals(listOf("exited", "starting", "waiting_for_user", "idle"), sessions.map { it["state"].asString })
        assertNull("启动中不把临时编号当会话编号", sessions[1]["session_id"])
    }

    @Test
    fun `读对话默认 10 轮，传了按传的，超过 50 按 50`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val tools = fake.tools()
        val read = tools.read("s-codex", null)
        tools.read("s-codex", 3)
        tools.read("s-codex", 500)
        assertEquals(listOf(10, 3, 50), fake.historyCalls)
        assertEquals("/codex.jsonl", read.value["transcript_path"].asString)
        val turn = read.value.getAsJsonArray("turns").single().asJsonObject
        assertEquals("问" to "答", turn["user"].asString to turn["reply"].asString)
    }

    @Test
    fun `读对话：对方此刻在干活时最后一轮标进行中，闲着或已退出时不标`() = runBlocking {
        val fake = Fake(listOf(me, codex, codex.copy(tabId = "t-idle", sessionId = "s-idle", active = false), codex.copy(tabId = "t-gone", sessionId = "s-gone", running = false)))
        val tools = fake.tools()
        tools.read("s-codex", null)
        tools.read("s-idle", null)
        tools.read("s-gone", null)
        assertEquals(listOf(true, false, false), fake.ongoingFlags)
    }

    @Test
    fun `读对话：找不到的会话如实回报`() = runBlocking {
        val result = Fake(listOf(me)).tools().read("nope", null)
        assertTrue(result.failed)
        assertEquals("unknown_session", result.value["reason"].asString)
    }

    @Test
    fun `发给对方：送进对方标签，带上来自哪个会话的开头与结尾`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val result = fake.tools().send("s-codex", "别动 Login.kt")
        assertFalse(result.failed)
        assertTrue(result.value["delivered"].asBoolean)
        val (tab, text) = fake.submitted.single()
        assertEquals("t-codex", tab)
        assertEquals("<sessionlink.message.header>\n\n别动 Login.kt\n\n<sessionlink.message.footer>", text)
    }

    @Test
    fun `发给对方：不在线、发给自己、没开着、自己还没编号、空话都不送`() = runBlocking {
        fun reason(tabs: List<LinkedTab>, id: String, text: String = "hi"): String = runBlocking {
            val fake = Fake(tabs)
            val result = fake.tools().send(id, text)
            assertTrue(result.failed)
            assertTrue("没有送进任何终端", fake.submitted.isEmpty())
            result.value["reason"].asString
        }
        assertEquals("offline", reason(listOf(me, codex.copy(running = false)), "s-codex"))
        assertEquals("self", reason(listOf(me, codex), "s-me"))
        assertEquals("not_open", reason(listOf(me), "s-codex"))
        assertEquals("sender_unknown", reason(listOf(me.copy(sessionId = null), codex), "s-codex"))
        assertEquals("empty_text", reason(listOf(me, codex), "s-codex", "  "))
    }

    @Test
    fun `发给对方：输入框还收不了时稍后再试，送到即止；一直收不了如实回报`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY, LinkSubmit.NOT_READY, LinkSubmit.SUBMITTED))
        assertFalse(fake.tools().send("s-codex", "hi").failed)
        assertEquals(3, fake.submitted.size)
        assertEquals(2, fake.pauses)

        val stuck = Fake(listOf(me, codex))
        stuck.outcomes = ArrayDeque(List(10) { LinkSubmit.NOT_READY })
        assertEquals("not_ready", stuck.tools().send("s-codex", "hi").value["reason"].asString)
        assertEquals(5, stuck.submitted.size)
    }

    @Test
    fun `发给对方：对方在等用户确认时不送，也不占发送次数`() = runBlocking {
        val fake = Fake(listOf(me, codex.copy(waiting = true)))
        val tools = fake.tools(rate = LinkRateLimit(max = 1))
        assertEquals("target_waiting_for_user", tools.send("s-codex", "hi").value["reason"].asString)
        assertTrue(fake.submitted.isEmpty())
        fake.tabs = listOf(me, codex)
        assertFalse("等确认时被拒的那次没占上限", tools.send("s-codex", "hi").failed)
    }

    @Test
    fun `发给对方：对方菜单开着时如实回报，不再重试`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.MENU_OPEN))
        assertEquals("target_menu_open", fake.tools().send("s-codex", "hi").value["reason"].asString)
        assertEquals(1, fake.submitted.size)
        assertEquals(0, fake.pauses)
    }

    @Test
    fun `发给对方：重试间隙对方弹出确认框，就不再送，如实回报对方在等确认`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY, LinkSubmit.WAITING, LinkSubmit.SUBMITTED))
        val result = fake.tools().send("s-codex", "hi")
        assertTrue(result.failed)
        assertEquals("target_waiting_for_user", result.value["reason"].asString)
        assertEquals("第二次写入前当场认出在等确认，不再有第三次", 2, fake.submitted.size)
    }

    @Test
    fun `发给对方：同一对会话超过频率上限就拒发`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val tools = fake.tools(rate = LinkRateLimit(max = 1))
        assertFalse(tools.send("s-codex", "1").failed)
        val second = tools.send("s-codex", "2")
        assertEquals("rate_limited", second.value["reason"].asString)
        assertEquals(1, fake.submitted.size)
    }
}
