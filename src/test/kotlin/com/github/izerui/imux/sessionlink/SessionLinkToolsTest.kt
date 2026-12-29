package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.SessionMetadata
import com.github.izerui.imux.session.SessionUpdate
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
        var enabled = listOf(AgentType.CLAUDE, AgentType.CODEX)
        val opened = mutableListOf<Pair<AgentType, String?>>()
        val closeRequests = mutableListOf<String>()
        var initialTags = emptyList<String>()
        var openedTitle: String? = null
        val submittedTitles = mutableListOf<String?>()
        val metadata = SessionMetadata()
        var openResult: LinkOpen = LinkOpen.Opened("t-new")
        fun openNext(tab: LinkedTab) {
            tabs = tabs + tab
            openResult = LinkOpen.Opened(tab.tabId)
        }
        /** 等待期间发生的事（CLI 起来、退出）。 */
        var onPause: (Int) -> Unit = {}
        val saved = mutableListOf<String>()
        var saveError: Exception? = null
        val historyCalls = mutableListOf<Int>()
        val fileReads = mutableListOf<Path>()
        var closedRecord: LinkRecord? = null
        val ongoingFlags = mutableListOf<Boolean>()
        fun tools(now: Long = 0, record: MutableMap<String, List<Any>>? = null, selfTabId: String = "t-me") = SessionLinkTools(
            selfTabId = selfTabId,
            tabs = { tabs.map { it.copy(createdBy = metadata.createdBy(it.address)) } },
            closeTab = { id, handoffTo ->
                closeLinkedSession(tabs, selfTabId, id, handoffTo) { tabId ->
                    closeRequests += tabId
                    val target = tabs.single { it.tabId == tabId }
                    closedRecord = target.transcript?.let { LinkRecord(target.identity, it) }
                    tabs = tabs.filterNot { it.tabId == tabId }
                    true
                }
            },
            transcriptOf = { id ->
                tabs.firstOrNull { it.sessionId == id }?.let { tab -> tab.transcript?.let { LinkRecord(tab.identity, it) } }
                    ?: closedRecord?.takeIf { it.identity.address == id }
            },
            editedFiles = { _, file ->
                fileReads.add(file)
                if (file == Path.of("/me.jsonl")) listOf("src/Login.kt", "a.kt") else listOf("src/Login.kt", "b.kt")
            },
            history = { _, _, limit, ongoing -> historyCalls += limit; ongoingFlags += ongoing; LinkedHistory(listOf(LinkedExchange("问", "答", ongoing)), partial = false) },
            submit = submit@{ tab, text, assignment ->
                submitted += tab to text
                submittedTitles += assignment.change.title
                outcomes.removeFirstOrNull()?.let { return@submit it }
                val target = tabs.single { it.tabId == tab }
                val previous = target.title.takeIf { target.transcript != null }
                val name = metadata.receiveTask(target.address, assignment.change, previous, assignment.initial)
                val updated = target.copy(title = name, taskTitle = metadata.taskTitle(target.address), tags = assignment.change.tags ?: target.tags)
                tabs = tabs.map { if (it == target) updated else it }
                LinkSubmit.Submitted(updated.identity)
            },
            saveText = { text -> saved += text; saveError?.let { throw it }; LONG_FILE },
            openable = { enabled },
            openTab = { agent, prompt, change, creator ->
                (openResult as? LinkOpen.Opened)?.let { openedTab ->
                    tabs.firstOrNull { it.tabId == openedTab.tabId }?.let { metadata.recordCreator(it.address, creator) }
                }
                opened += agent to prompt
                initialTags = change.tags.orEmpty()
                openedTitle = change.title
                openResult
            },
            edit = { id, change ->
                tabs.firstOrNull { it.isAddressedBy(id) }?.let { target ->
                    metadata.update(target.address, change)
                    val updated = target.copy(title = change.title ?: target.title,
                        taskTitle = metadata.taskTitle(target.address), tags = change.tags ?: target.tags)
                    tabs = tabs.map { if (it == target) updated else it }
                    updated.identity
                }
            },
            message = { key, args -> record?.put(key, args); "<$key>" },
            clock = { now },
            pause = { pauses++; onPause(pauses) },
        )
    }

    @Test
    fun `按编号关闭工作中的会话只移除指定标签，历史仍可读取`() = runBlocking {
        val fake = Fake(listOf(me, codex, fresh))
        val tools = fake.tools()
        val result = tools.close(codex.address)
        assertTrue(result.value["closed"].asBoolean)
        assertEquals(codex.address, result.value["session_id"].asString)
        assertEquals(listOf(me, fresh), fake.tabs)
        assertEquals(codex.title, tools.read(codex.address, null).value["title"].asString)
        assertEquals("not_open", tools.close(codex.address).value["reason"].asString)
        assertEquals(listOf(codex.tabId), fake.closeRequests)
    }

    @Test
    fun `原会话关闭后新开的接手会话可以继续创建会话派活`() = runBlocking {
        val fake = Fake(listOf(me))
        fake.openNext(fresh)
        val tools = fake.tools()
        val opened = tools.open("codex", "接着核对资料").value
        assertTrue(opened["running"].asBoolean)
        assertTrue(opened["task_given"].asBoolean)
        assertTrue(tools.close(me.address, opened["session_id"].asString).value["closed"].asBoolean)
        assertEquals(listOf(me.tabId), fake.closeRequests)
        assertEquals(listOf(fresh), fake.tabs)

        val successor = fake.tools(selfTabId = fresh.tabId)
        assertEquals(me.address, successor.list().value.getAsJsonObject("you")["created_by"].asString)
        fake.openNext(codex)
        val next = successor.open("codex", "复核第二批资料").value
        assertEquals(codex.address, next["session_id"].asString)
        assertTrue(next["running"].asBoolean)
        assertTrue(fake.opened.last().second.orEmpty().contains("复核第二批资料"))
        assertEquals(fresh.address, successor.list().value.getAsJsonArray("sessions").single().asJsonObject["created_by"].asString)
    }

    @Test
    fun `接手方未打开、启动中或已退出时保留旧会话`() = runBlocking {
        val fake = Fake(listOf(me, opening, codex.copy(running = false)))
        val tools = fake.tools()
        assertEquals("handoff_not_open", tools.close(me.address, "missing").value["reason"].asString)
        assertEquals("handoff_not_running", tools.close(me.address, opening.address).value["reason"].asString)
        assertEquals("handoff_not_running", tools.close(me.address, codex.address).value["reason"].asString)
        assertEquals("same_session", tools.close(me.address, me.address).value["reason"].asString)
        assertTrue(fake.closeRequests.isEmpty())
    }

    @Test
    fun `当前会话只需指定自己的编号即可关闭自己`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        assertTrue(fake.tools().close(me.address).value["closed"].asBoolean)
        assertEquals(listOf(codex), fake.tabs)
    }

    @Test
    fun `过期临时编号和已关闭的调用方不能关闭其他会话，关闭失败如实返回`() {
        val tabs = listOf(me, codex)
        assertEquals("not_open", closeLinkedSession(tabs, me.tabId, codex.tabId, null) { error("误关") }.value["reason"].asString)
        assertEquals("sender_unknown", closeLinkedSession(tabs, "gone", codex.address, null) { error("误关") }.value["reason"].asString)
        val failed = closeLinkedSession(tabs, me.tabId, codex.address, null) { false }
        assertTrue(failed.failed)
        assertFalse(failed.value["closed"].asBoolean)
        assertEquals("close_failed", failed.value["reason"].asString)
    }

    @Test
    fun `新建时正文与任务名分开，未指定时用长消息转文件前的首行`() = runBlocking {
        val fake = Fake(listOf(me.copy(tags = listOf("指挥官")), fresh))
        fake.openResult = LinkOpen.Opened(fresh.tabId)
        val tools = fake.tools()
        tools.open("codex", "开始吧", SessionUpdate("考研资料校对", listOf("校对员")))
        assertEquals("考研资料校对", fake.openedTitle)
        assertFalse(fake.opened.single().second!!.contains("考研资料校对"))
        tools.open("codex", "\n  核对第三批  \n" + "字".repeat(9000))
        assertEquals("核对第三批", fake.openedTitle)
        assertTrue(fake.opened.last().second!!.contains("<sessionlink.message.file>"))
    }

    @Test
    fun `派新任务可以更换已有标题，进度和追加说明不主动改名`() = runBlocking {
        val fake = Fake(listOf(me, fresh, codex))
        val tools = fake.tools()
        tools.send(fresh.address, "开始吧", SessionUpdate("资料校对"))
        tools.send(fresh.address, "继续核对第四批资料")
        assertEquals("资料校对", fake.tabs[1].title)
        tools.send(fresh.address, "转去开发登录功能", SessionUpdate("登录开发"))
        tools.send(codex.address, "改做支付", SessionUpdate("支付接口"))
        tools.send(codex.address, "进度 50%")
        assertEquals(listOf("资料校对", null, "登录开发", "支付接口", null), fake.submittedTitles)
        assertEquals(listOf("登录开发", "支付接口"), tools.list().value.getAsJsonArray("sessions").map { it.asJsonObject["title"].asString })
    }

    @Test
    fun `当前会话自己换任务后列表和发信署名使用新名字，关闭后无法改名`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val headers = mutableMapOf<String, List<Any>>()
        val tools = fake.tools(record = headers)
        assertEquals("s-me", tools.update(null, SessionUpdate("接口验收")).value["session_id"].asString)
        assertEquals("接口验收", tools.list().value.getAsJsonObject("you")["title"].asString)
        tools.send(codex.address, "进度如何")
        assertEquals("接口验收", headers.getValue("sessionlink.message.header")[1])
        fake.tabs = listOf(codex)
        assertEquals("session_closed", tools.update(null, SessionUpdate("已结束")).value["reason"].asString)
    }

    @Test
    fun `未提交的任务保留原名和角色，重试成功后同时换名和角色`() = runBlocking {
        val fake = Fake(listOf(me, codex.copy(tags = listOf("前端"))))
        val tools = fake.tools()
        val change = SessionUpdate("支付接口", listOf("后端"))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.MENU_OPEN))
        assertTrue(tools.send(codex.address, "换任务", change).failed)
        assertEquals("改登录页", fake.tabs.last().title)
        assertEquals(listOf("前端"), fake.tabs.last().tags)
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY))
        fake.onPause = {
            assertEquals("改登录页", fake.tabs.last().title)
            assertEquals(listOf("前端"), fake.tabs.last().tags)
        }
        val result = tools.send(codex.address, "换任务", change).value
        assertTrue(result["submitted"].asBoolean)
        assertEquals("支付接口", result["title"].asString)
        assertEquals("后端", result.getAsJsonArray("tags").single().asString)
        assertEquals(listOf("后端"), fake.metadata[codex.address])
        tools.send(codex.address, "请汇报进度")
        assertEquals("支付接口", fake.tabs.last().title)
        assertEquals(listOf("后端"), fake.tabs.last().tags)
        tools.send(codex.address, "角色取消", SessionUpdate(tags = emptyList()))
        assertTrue(fake.tabs.last().tags.isEmpty())
        assertEquals("支付接口", fake.tabs.last().title)
    }

    @Test
    fun `连续回信只使用独立标题，CLI 取上轮传话作标题也不会嵌套`() = runBlocking {
        val fake = Fake(listOf(me, codex))
        val headers = mutableMapOf<String, List<Any>>()
        val tools = fake.tools(record = headers)
        var cliTitle = "[imux] Codex 会话「旧消息」发来：请核查"
        repeat(12) { turn ->
            val task = if (turn == 0) null else "资料校对"
            fake.tabs = listOf(me.copy(title = cliTitle, taskTitle = task), codex)
            assertFalse(tools.send(codex.address, "第 $turn 轮").failed)
            if (turn == 0) {
                assertEquals(listOf(me.agent.displayName), headers.getValue("sessionlink.message.untitled"))
                assertEquals(listOf("s-me"), headers.getValue("sessionlink.message.footer"))
            } else {
                assertEquals("资料校对", headers.getValue("sessionlink.message.header")[1])
            }
            cliTitle = fake.submitted.last().second.take(60)
        }
    }

    @Test
    fun `筛选匹配完整标签组合，传话和新建任务带上当时的发送方标签`() = runBlocking {
        val fake = Fake(listOf(me, codex, fresh.copy(tags = listOf("后端"))))
        val tools = fake.tools()
        assertEquals("s-me", tools.update(null, SessionUpdate(tags = listOf("指挥官"))).value["session_id"].asString)
        assertEquals("s-codex", tools.update("t-codex", SessionUpdate(tags = listOf("员工", "后端"))).value["session_id"].asString)
        assertTrue(tools.update("missing", SessionUpdate(tags = listOf("x"))).failed)
        val list = tools.list(SessionQuery(tags = listOf("后端", "员工"))).value
        assertEquals("指挥官", list.getAsJsonObject("you").getAsJsonArray("tags").single().asString)
        val found = list.getAsJsonArray("sessions").single().asJsonObject
        assertEquals("s-codex", found["session_id"].asString)
        assertEquals(listOf("员工", "后端"), found.getAsJsonArray("tags").map { it.asString })
        assertEquals(found["tags"], tools.read("s-codex", null).value["tags"])
        assertEquals("后端", tools.read("t-fresh", null).value.getAsJsonArray("tags").single().asString)
        assertEquals(found["tags"], tools.send("s-codex", "开工").value["tags"])
        tools.update(null, SessionUpdate(tags = listOf("负责人", "测试")))
        fake.openResult = LinkOpen.Opened("t-fresh")
        tools.open("codex", "x".repeat(9000), SessionUpdate(tags = listOf("后端")))
        assertEquals(listOf("后端"), fake.initialTags)
        assertTrue(fake.opened.single().second!!.startsWith("[负责人,测试]\n<sessionlink.message.untitled>\n\n<sessionlink.message.file>"))
        assertTrue(fake.submitted.single().second.startsWith("[指挥官]\n<sessionlink.message.untitled>\n\n开工"))
    }

    @Test
    fun `筛选仅扫描匹配的会话文件，默认列表不读文件且自己不受过滤`() = runBlocking {
        val worker = codex.copy(tags = listOf("校对员"))
        val fake = Fake(listOf(me, worker,
            worker.copy(tabId = "pi", sessionId = "pi-id", agent = AgentType.PI),
            worker.copy(tabId = "idle", sessionId = "idle-id", active = false),
            worker.copy(tabId = "other", sessionId = "other-id", tags = listOf("审查员"))))
        val tools = fake.tools()
        val simple = tools.list().value.getAsJsonArray("sessions")
        assertEquals(4, simple.size())
        assertTrue(simple.none { it.asJsonObject.has("edited_files") || it.asJsonObject.has("transcript_path") })
        assertTrue(fake.fileReads.isEmpty())
        val result = tools.list(SessionQuery("codex", LinkState.WORKING, listOf("校对员"), true)).value
        assertEquals("claude", result.getAsJsonObject("you")["agent"].asString)
        assertEquals("s-codex", result.getAsJsonArray("sessions").single().asJsonObject["session_id"].asString)
        assertEquals(listOf(worker.transcript), fake.fileReads)
    }

    @Test
    fun `指定编号单独改名和清标签不发送消息，读历史返回当前身份`() = runBlocking {
        val fake = Fake(listOf(me, codex.copy(tags = listOf("开发")), fresh))
        val tools = fake.tools()
        val result = tools.update(codex.address, SessionUpdate("支付验收")).value
        assertEquals("支付验收", result["title"].asString)
        assertEquals("开发", result.getAsJsonArray("tags").single().asString)
        tools.update(codex.address, SessionUpdate(tags = emptyList()))
        val read = tools.read(codex.address, null).value
        assertEquals("支付验收", read["title"].asString)
        assertTrue(read.getAsJsonArray("tags").isEmpty)
        assertEquals("unknown", read.getAsJsonArray("turns").single().asJsonObject["input_origin"].asString)
        assertEquals(fresh.title, tools.read(fresh.address, null).value["title"].asString)
        assertEquals(me.title, fake.tabs.first().title)
        assertTrue(fake.submitted.isEmpty())
        fake.closedRecord = LinkRecord(fake.tabs[1].identity, checkNotNull(codex.transcript))
        fake.tabs = listOf(me)
        assertEquals("支付验收", tools.read(codex.address, null).value["title"].asString)
    }

    @Test
    fun `列出其他会话：不含自己，带状态、进度与改过的文件`() = runBlocking {
        val result = Fake(listOf(me, codex)).tools(now = 5 * 60_000).list(SessionQuery(includeFiles = true))
        assertFalse(result.failed)
        assertEquals("s-me", result.value.getAsJsonObject("you")["session_id"].asString)
        assertTrue(result.value.getAsJsonObject("you")["created_by"].isJsonNull)
        val sessions = result.value.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals(listOf("s-codex"), sessions.map { it["session_id"].asString })
        val other = sessions.single()
        assertTrue(other["created_by"].isJsonNull)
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
        assertTrue(result.value["submitted"].asBoolean)
        val (tab, text) = fake.submitted.single()
        assertEquals("t-codex", tab)
        assertEquals("<sessionlink.message.untitled>\n\n别动 Login.kt\n\n<sessionlink.message.footer>", text)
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
        assertEquals("<sessionlink.message.untitled>\n\n$text\n\n<sessionlink.message.footer>", fake.submitted.single().second)
        assertTrue(fake.saved.isEmpty())
    }

    @Test
    fun `发给对方：超过 8000 字存成文件，送过去的是字数、路径和开头，来源与回话方式照旧；输入框要重试也只存一份`() = runBlocking {
        val args = mutableMapOf<String, List<Any>>()
        val fake = Fake(listOf(me, codex))
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY))
        val text = "先改登录页" + "字".repeat(300_000)
        val result = fake.tools(record = args).send("s-codex", text)
        assertFalse(result.failed)
        assertEquals("存的是全文，一份", listOf(text), fake.saved)
        assertEquals(LONG_FILE.toString(), result.value["sent_as_file"].asString)
        assertEquals("<sessionlink.message.untitled>\n\n<sessionlink.message.file>\n\n<sessionlink.message.footer>", fake.submitted.last().second)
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
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY, LinkSubmit.NOT_READY))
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
        fake.outcomes = ArrayDeque(listOf(LinkSubmit.NOT_READY, LinkSubmit.WAITING))
        val result = fake.tools().send("s-codex", "hi")
        assertTrue(result.failed)
        assertEquals("target_waiting_for_user", result.value["reason"].asString)
        assertEquals("第二次写入前当场认出在等确认，不再有第三次", 2, fake.submitted.size)
    }

    /** 开出来的标签：刚开始启动，还没有会话编号。 */
    private val opening = LinkedTab("t-new", null, AgentType.CODEX, "新会话", running = false, starting = true)

    @Test
    fun `开新会话：第一件事随启动带上，写明谁发来的、怎么回；起来后给出编号，之后能照着发消息`() = runBlocking {
        val args = mutableMapOf<String, List<Any>>()
        val fake = Fake(listOf(me, opening))
        fake.onPause = { if (it == 2) fake.tabs = listOf(me, opening.copy(running = true, starting = false)) }
        val tools = fake.tools(record = args)
        val result = tools.open("codex", " 审一下这次改动 ")
        assertFalse(result.failed)
        assertEquals(listOf(AgentType.CODEX to "<sessionlink.message.untitled>\n\n审一下这次改动\n\n<sessionlink.message.footer>"), fake.opened.toList())
        assertEquals(listOf<Any>("s-me"), args["sessionlink.message.footer"])
        assertTrue("没有另外往终端里送字", fake.submitted.isEmpty())
        assertTrue(result.value["opened"].asBoolean && result.value["running"].asBoolean && result.value["task_given"].asBoolean)
        assertFalse(tools.send(result.value["session_id"].asString, "再看看测试").failed)
    }

    @Test
    fun `开新会话不带第一件事：只开标签，空白也按没带算`() = runBlocking {
        for (text in listOf(null, "  ")) {
            val fake = Fake(listOf(me, opening.copy(running = true, starting = false)))
            val result = fake.tools().open("codex", text)
            assertEquals(listOf(AgentType.CODEX to null), fake.opened.toList())
            assertFalse(result.value["task_given"].asBoolean)
            val child = fake.tools(selfTabId = opening.tabId)
            assertEquals(me.address, child.list().value.getAsJsonObject("you")["created_by"].asString)
        }
    }

    @Test
    fun `开新会话的第一件事太长：存成文件、带路径；存不了就不开`() = runBlocking {
        val long = "长".repeat(INLINE_TEXT_CHARS + 1)
        val fake = Fake(listOf(me, opening.copy(running = true, starting = false)))
        val result = fake.tools().open("codex", long)
        assertEquals(LONG_FILE.toString(), result.value["sent_as_file"].asString)
        assertFalse("启动命令里不带全文", fake.opened.single().second!!.contains(long))
        val broken = Fake(listOf(me)).apply { saveError = java.io.IOException("满了") }
        assertEquals("file_write_failed", broken.tools().open("codex", long).value["reason"].asString)
        assertTrue(broken.opened.isEmpty())
    }

    @Test
    fun `智能体没启用或自己的标签已关时不新建会话`() = runBlocking {
        fun reason(fake: Fake, agent: String = "codex") = runBlocking {
            val result = fake.tools().open(agent, "hi")
            assertTrue(result.failed && fake.opened.isEmpty())
            result.value
        }
        val disabled = reason(Fake(listOf(me)), "pi")
        assertEquals("agent_not_enabled", disabled["reason"].asString)
        assertEquals(listOf("claude", "codex"), disabled.getAsJsonArray("available").map { it.asString })
        assertEquals("sender_unknown", reason(Fake(listOf(codex)))["reason"].asString)
    }

    @Test
    fun `没开成如实说：没建起来、IDE 开着对话框、标签刚开就没了；还在开的不算失败，提醒别再开一次`() = runBlocking {
        fun outcome(result: LinkOpen, tabs: List<LinkedTab> = listOf(me)) = runBlocking { Fake(tabs).apply { openResult = result }.tools().open("codex", "hi") }
        assertEquals("open_failed", outcome(LinkOpen.Failed).value["reason"].asString)
        assertEquals("ide_busy", outcome(LinkOpen.Busy).value["reason"].asString)
        val preparing = outcome(LinkOpen.Preparing)
        assertFalse(preparing.failed)
        assertTrue(preparing.value["still_opening"].asBoolean && !preparing.value["opened"].asBoolean)
        // 没装这个 CLI（终端跑起来又马上退出），或用户刚好自己关了
        val gone = Fake(listOf(me, opening.copy(running = true, starting = false)))
        gone.onPause = { gone.tabs = listOf(me) }
        val exited = gone.tools().open("codex", "hi")
        assertTrue(exited.failed)
        assertEquals("tab_closed", exited.value["reason"].asString)
    }

    @Test
    fun `标签开了、终端还没启动（窗口最小化）：等约 10 秒后如实回还没跑起来，不算失败`() = runBlocking {
        val fake = Fake(listOf(me, opening))
        val result = fake.tools().open("codex", "hi")
        assertFalse(result.failed)
        assertTrue(result.value["opened"].asBoolean)
        assertFalse(result.value["running"].asBoolean)
        assertEquals("t-new", result.value["session_id"].asString)
        assertEquals(20, fake.pauses)
    }

    private companion object {
        /** 期望值都由路径自己转成文字：Windows 上是反斜杠。 */
        val LONG_FILE: Path = Path.of("/p/.imux/messages/long.md")
    }
}
