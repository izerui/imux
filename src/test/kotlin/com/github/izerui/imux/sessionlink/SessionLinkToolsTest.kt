package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.model.AgentType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class SessionLinkToolsTest {
    private val me = LinkedTab("t-me", "s-me", AgentType.CLAUDE, "我", running = true, active = true, transcript = Path.of("/me.jsonl"))
    private val codex = LinkedTab(
        "t-codex", "s-codex", AgentType.CODEX, "改登录页", running = true, active = true,
        progress = "改 Login.kt", progressPercent = 40, reportedAt = 0, transcript = Path.of("/codex.jsonl"),
    )

    private val fresh = LinkedTab("t-fresh", null, AgentType.CODEX, "新会话", running = true)

    private class Fake(var tabs: List<LinkedTab>) {
        val submitted = mutableListOf<Pair<String, String>>()
        var outcomes = ArrayDeque<LinkSubmit>()
        var pauses = 0
        val saved = mutableListOf<String>()
        var saveError: Exception? = null
        val historyCalls = mutableListOf<Int>()
        val ongoingFlags = mutableListOf<Boolean>()
        fun tools(now: Long = 0, record: MutableMap<String, List<Any>>? = null) = SessionLinkTools(
            selfTabId = "t-me",
            tabs = { tabs },
            transcriptOf = { id -> tabs.firstOrNull { it.sessionId == id }?.let { tab -> tab.transcript?.let { tab.agent to it } } },
            editedFiles = { _, file -> if (file == Path.of("/me.jsonl")) listOf("src/Login.kt", "a.kt") else listOf("src/Login.kt", "b.kt") },
            history = { _, _, limit, ongoing -> historyCalls += limit; ongoingFlags += ongoing; LinkedHistory(listOf(LinkedExchange("问", "答", ongoing)), partial = false) },
            submit = { tab, text -> submitted += tab to text; outcomes.removeFirstOrNull() ?: LinkSubmit.SUBMITTED },
            saveText = { text -> saved += text; saveError?.let { throw it }; LONG_FILE },
            message = { key, args -> record?.put(key, args); "<$key>" },
            clock = { now },
            pause = { pauses++ },
        )
    }

    @Test
    fun `列出其他会话：不含自己，带状态、进度与改过的文件`() = runBlocking {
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
        assertFalse("不再给重叠部分，两份文件清单由模型自己比", other.has("overlaps_with_you"))
        assertEquals(codex.transcript.toString(), other["transcript_path"].asString)
    }

    @Test
    fun `会话状态逐一对应：已退出、启动中、等你确认、空闲、刚打开还没说过话也是空闲`() = runBlocking {
        val tabs = listOf(
            me,
            LinkedTab("t1", "s1", AgentType.PI, "退出的", running = false),
            LinkedTab("t2", null, AgentType.FREEHAND, "刚启动", running = false, starting = true),
            LinkedTab("t3", "s3", AgentType.CODEX, "等确认", running = true, active = true, waiting = true),
            LinkedTab("t4", "s4", AgentType.CLAUDE, "闲着", running = true),
            fresh,
        )
        val sessions = Fake(tabs).tools().list().value.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals(listOf("exited", "starting", "waiting_for_user", "idle", "idle"), sessions.map { it["state"].asString })
        assertEquals("还没有会话编号的用标签编号", listOf("s1", "t2", "s3", "s4", "t-fresh"), sessions.map { it["session_id"].asString })
    }

    /** 用户只打开标签、一句话没说，由另一个会话派第一件活：Codex、Freehand 这时还没有会话编号。 */
    @Test
    fun `刚打开还没说过话的会话：按列出来的编号能送到；它有了会话编号后，原来的编号和新编号都送得到`() = runBlocking {
        val fake = Fake(listOf(me, fresh))
        val tools = fake.tools()
        val id = tools.list().value.getAsJsonArray("sessions").single().asJsonObject["session_id"].asString
        assertFalse(tools.send(id, "改登录页").failed)
        fake.tabs = listOf(me, fresh.copy(sessionId = "s-new", transcript = Path.of("/new.jsonl")))
        val again = tools.send(id, "再加个记住我")
        assertFalse("原来的编号", again.failed)
        assertEquals("用标签编号发，回的是对方真正的会话编号", "s-new", again.value["session_id"].asString)
        assertEquals("用标签编号读，回的是对方真正的会话编号", "s-new", tools.read(id, null).value["session_id"].asString)
        assertEquals("列出来的也换成真正的会话编号", "s-new", tools.list().value.getAsJsonArray("sessions").single().asJsonObject["session_id"].asString)
        assertFalse("新编号", tools.send("s-new", "跑一下测试").failed)
        assertEquals(listOf("t-fresh", "t-fresh", "t-fresh"), fake.submitted.map { it.first })
        assertEquals("原来的编号也读得到对话", Path.of("/new.jsonl").toString(), tools.read(id, null).value["transcript_path"].asString)
    }

    @Test
    fun `读刚打开还没说过话的会话：如实给空对话，不说没有这个会话`() = runBlocking {
        val result = Fake(listOf(me, fresh)).tools().read("t-fresh", null)
        assertFalse(result.failed)
        assertEquals(0, result.value.getAsJsonArray("turns").size())
    }

    @Test
    fun `自己还没有会话编号时照样能发，回话写自己的标签编号`() = runBlocking {
        val args = mutableMapOf<String, List<Any>>()
        val fake = Fake(listOf(me.copy(sessionId = null), codex))
        assertFalse(fake.tools(record = args).send("s-codex", "hi").failed)
        assertEquals(listOf<Any>("t-me"), args["sessionlink.message.footer"])
    }

    @Test
    fun `读对话默认 10 轮，传了按传的，超过 50 按 50`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val tools = fake.tools()
        val read = tools.read("s-codex", null)
        tools.read("s-codex", 3)
        tools.read("s-codex", 500)
        assertEquals(listOf(10, 3, 50), fake.historyCalls)
        assertEquals(codex.transcript.toString(), read.value["transcript_path"].asString)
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
    fun `发给对方：不在线、还在启动、发给自己、没开着、自己的标签关了、空话都不送`() = runBlocking {
        fun reason(tabs: List<LinkedTab>, id: String, text: String = "hi"): String = runBlocking {
            val fake = Fake(tabs)
            val result = fake.tools().send(id, text)
            assertTrue(result.failed)
            assertTrue("没有送进任何终端", fake.submitted.isEmpty())
            result.value["reason"].asString
        }
        assertEquals("offline", reason(listOf(me, codex.copy(running = false)), "s-codex"))
        assertEquals("offline", reason(listOf(me, fresh.copy(running = false, starting = true)), "t-fresh"))
        assertEquals("self", reason(listOf(me, codex), "s-me"))
        assertEquals("not_open", reason(listOf(me), "s-codex"))
        assertEquals("sender_unknown", reason(listOf(codex), "s-codex"))
        assertEquals("empty_text", reason(listOf(me, codex), "s-codex", "  "))
    }

    @Test
    fun `发给对方：正好 8000 字照旧整段发，不存文件`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val text = "字".repeat(8000)
        val result = fake.tools().send("s-codex", text)
        assertFalse(result.value.has("sent_as_file"))
        assertEquals("<sessionlink.message.header>\n\n$text\n\n<sessionlink.message.footer>", fake.submitted.single().second)
        assertTrue(fake.saved.isEmpty())
    }

    @Test
    fun `发给对方：超过 8000 字存成文件，送过去的是字数、路径和开头，来源与回话方式照旧；输入框要重试也只存一份`() = runBlocking {
        val args = mutableMapOf<String, List<Any>>()
        val fake = Fake(listOf(me, codex))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY, LinkSubmit.SUBMITTED))
        val text = "先改登录页" + "字".repeat(300_000)
        val result = fake.tools(record = args).send("s-codex", text)
        assertFalse(result.failed)
        assertEquals("存的是全文，一份", listOf(text), fake.saved)
        assertEquals(LONG_FILE.toString(), result.value["sent_as_file"].asString)
        assertEquals("<sessionlink.message.header>\n\n<sessionlink.message.file>\n\n<sessionlink.message.footer>", fake.submitted.last().second)
        val (length, path, preview) = args.getValue("sessionlink.message.file")
        assertEquals("300005" to LONG_FILE.toString(), length to path)
        assertTrue((preview as String).startsWith("先改登录页字") && preview.length <= FILE_PREVIEW_CHARS + 1)
    }

    @Test
    fun `发给对方：长内容存不了文件时如实回报，不送半截；对方不在线时不存`() = runBlocking {
        val long = "字".repeat(8001)
        val broken = Fake(listOf(me, codex)).apply { saveError = java.io.IOException("disk full") }
        assertEquals("file_write_failed", broken.tools().send("s-codex", long).value["reason"].asString)
        assertTrue(broken.submitted.isEmpty())
        val offline = Fake(listOf(me, codex.copy(running = false)))
        assertEquals("offline", offline.tools().send("s-codex", long).value["reason"].asString)
        assertTrue(offline.saved.isEmpty())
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
    fun `发给对方：对方在等用户确认时不送，对方答完后再发就能送到`() = runBlocking {
        val fake = Fake(listOf(me, codex.copy(waiting = true)))
        val tools = fake.tools()
        assertEquals("target_waiting_for_user", tools.send("s-codex", "hi").value["reason"].asString)
        assertTrue(fake.submitted.isEmpty())
        fake.tabs = listOf(me, codex)
        assertFalse("对方答完确认后能送到", tools.send("s-codex", "hi").failed)
        assertEquals(1, fake.submitted.size)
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

    private companion object {
        /** 期望值都由路径自己转成文字：Windows 上是反斜杠。 */
        val LONG_FILE: Path = Path.of("/p/.imux/messages/long.md")
    }
}
