package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.terminal.CodexInput
import com.github.izerui.imux.terminal.codexInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class SessionLinkTest {
    @Test
    fun `最终回复只取最后一次工具调用之后的正文，过程说明不算`() {
        val turns = linkedExchanges(sequenceOf(
            LinkLine.User("修一下登录"),
            LinkLine.Reply("我先看看代码"),
            LinkLine.Tool,
            LinkLine.Reply("改好了"),
        ), lastOngoing = false)
        assertEquals(listOf(LinkedExchange("修一下登录", "改好了", ongoing = false)), turns)
    }

    @Test
    fun `只有最后一轮可能标进行中，由会话此刻是否在干活决定`() {
        val lines = sequenceOf(LinkLine.User("第一件"), LinkLine.Reply("做完了"), LinkLine.User("第二件"), LinkLine.Tool)
        val working = linkedExchanges(lines, lastOngoing = true)
        assertEquals(LinkedExchange("第一件", "做完了", ongoing = false), working[0])
        assertEquals("最后一次是工具调用，还没有回复", LinkedExchange("第二件", null, ongoing = true), working[1])
        assertEquals(listOf(false, false), linkedExchanges(lines, lastOngoing = false).map { it.ongoing })
    }

    @Test
    fun `记录从中间读起时，开头没有用户输入的回复单独算一轮`() {
        val turns = linkedExchanges(sequenceOf(LinkLine.Reply("上一轮的结论"), LinkLine.User("新问题"), LinkLine.Reply("新回答")), lastOngoing = false)
        assertEquals(LinkedExchange(null, "上一轮的结论", false), turns[0])
        assertEquals(LinkedExchange("新问题", "新回答", false), turns[1])
    }

    @Test
    fun `Claude 记录逐行认：用户输入、正文、带说明的工具调用整行算工具调用、元消息与工具结果不算`() {
        assertEquals(LinkLine.User("你好"), linkLine("""{"type":"user","message":{"role":"user","content":"你好"}}""", AgentType.CLAUDE))
        assertEquals(LinkLine.Reply("好的"), linkLine("""{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"好的"}]}}""", AgentType.CLAUDE))
        assertEquals(LinkLine.Tool, linkLine("""{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"我先看看"},{"type":"tool_use","id":"t1","name":"Bash","input":{}}]}}""", AgentType.CLAUDE))
        assertEquals(null, linkLine("""{"type":"user","isMeta":true,"message":{"role":"user","content":"元消息"}}""", AgentType.CLAUDE))
        assertEquals(null, linkLine("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}""", AgentType.CLAUDE))
    }

    @Test
    fun `读对方对话保留分段与列表，只压行内空白和多余空行`() {
        val line = """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"改好了：\n\n- 第一处   修了\n- 第二处\n\n\n\n完"}]}}"""
        assertEquals(LinkLine.Reply("改好了：\n\n- 第一处 修了\n- 第二处\n\n完"), linkLine(line, AgentType.CLAUDE))
    }

    @Test
    fun `Codex 的审查菜单开着认得出来：两种底栏都算，带颜色也算，菜单不在最底下不算`() {
        fun reviewMenuOpen(screen: String) = codexInput(screen) == CodexInput.MENU
        assertTrue(reviewMenuOpen("Select a review preset\n› 1. Review against a base branch\n\n  enter select · esc back\n\n"))
        assertTrue(reviewMenuOpen("Custom review instructions\n\u001b[2menter submit · esc back\u001b[0m"))
        assertFalse(reviewMenuOpen("enter select · esc back\n› 继续写代码"))
        assertFalse(reviewMenuOpen(""))
    }

    @Test
    fun `读 Codex 会话记录：工具调用之后的过程说明不算回复，中断时只有过程说明就没有回复`() {
        fun user(text: String) = """{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"$text"}]}}"""
        fun assistant(text: String, phase: String?) =
            """{"type":"response_item","payload":{"type":"message","role":"assistant",${phase?.let { "\"phase\":\"$it\"," } ?: ""}"content":[{"type":"output_text","text":"$text"}]}}"""
        val call = """{"type":"response_item","payload":{"type":"function_call","name":"shell","arguments":"{}","call_id":"c1"}}"""
        val file = Files.createTempFile("link", ".jsonl")
        try {
            val lines = listOf(
                user("改登录页"), assistant("我先看看代码", "commentary"), call,
                assistant("改完了，跑一下测试", "commentary"), assistant("登录页已改好", "final_answer"),
                user("再加个记住我"), assistant("我先看看表单", "commentary"), call, assistant("正在改表单", "commentary"),
                user("旧记录"), assistant("没有标注的回复照常算", null),
            )
            Files.writeString(file, lines.joinToString("\n", postfix = "\n"))
            assertEquals(
                listOf(
                    LinkedExchange("改登录页", "登录页已改好", false),
                    LinkedExchange("再加个记住我", null, false),
                    LinkedExchange("旧记录", "没有标注的回复照常算", false),
                ),
                readLinkedHistory(AgentType.CODEX, file, limit = 10).exchanges,
            )
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `用户只发图片也单独算一轮，回答不接到上一个问题下面：Claude、Codex、Pi 各一份，小图和真实大小的截图都算`() {
        for (data in listOf("AAAA", "A".repeat(200_000))) assertImageTurn(data)
        assertEquals(
            "工具结果里带的截图不是用户输入",
            null,
            linkLine("""{"type":"user","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":[{"type":"image","source":{"type":"base64","data":"AAAA"}}]}]}}""", AgentType.CLAUDE),
        )
    }

    @Test
    fun `用户只发图片以外的附件也单独算一轮：Claude 的 PDF、Codex 的音频（大的也算）`() {
        assertEquals(
            LinkLine.User(ATTACHMENT_ONLY_INPUT),
            linkLine("""{"type":"user","message":{"role":"user","content":[{"type":"document","source":{"type":"base64","media_type":"application/pdf","data":"JVBERi0x"}}]}}""", AgentType.CLAUDE),
        )
        assertEquals(
            LinkLine.User(ATTACHMENT_ONLY_INPUT),
            linkLine("""{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_audio","audio_url":"data:audio/wav;base64,${"U".repeat(200_000)}"}]}}""", AgentType.CODEX),
        )
        assertEquals(
            "有文字时照常用文字，不写占位",
            LinkLine.User("看看这份文档"),
            linkLine("""{"type":"user","message":{"role":"user","content":[{"type":"text","text":"看看这份文档"},{"type":"document","source":{"type":"base64","data":"JVBERi0x"}}]}}""", AgentType.CLAUDE),
        )
    }

    private fun assertImageTurn(data: String) {
        val claude = listOf(
            """{"type":"user","message":{"role":"user","content":"登录页报错了"}}""",
            """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"我看看"}]}}""",
            """{"type":"user","message":{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$data"}}]}}""",
            """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"截图里是空指针"}]}}""",
        )
        val codex = listOf(
            """{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"登录页报错了"}]}}""",
            """{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"我看看"}]}}""",
            """{"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"<image name=[Image #1]>"},{"type":"input_image","image_url":"data:image/png;base64,$data"},{"type":"input_text","text":"</image>"}]}}""",
            """{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"截图里是空指针"}]}}""",
        )
        val pi = listOf(
            """{"type":"message","message":{"role":"user","content":[{"type":"text","text":"登录页报错了"}]}}""",
            """{"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"我看看"}]}}""",
            """{"type":"message","message":{"role":"user","content":[{"type":"image","data":"$data","mimeType":"image/png"}]}}""",
            """{"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"截图里是空指针"}]}}""",
        )
        val expected = listOf(LinkedExchange("登录页报错了", "我看看", false), LinkedExchange(ATTACHMENT_ONLY_INPUT, "截图里是空指针", false))
        assertEquals("Claude ${data.length}", expected, linkedExchanges(claude.asSequence().mapNotNull { linkLine(it, AgentType.CLAUDE) }, false))
        assertEquals("Codex ${data.length}", expected, linkedExchanges(codex.asSequence().mapNotNull { linkLine(it, AgentType.CODEX) }, false))
        assertEquals("Pi ${data.length}", expected, linkedExchanges(pi.asSequence().mapNotNull { linkLine(it, AgentType.PI) }, false))
    }

    @Test
    fun `读 Claude 会话记录取最近几轮，记录太长时只读末尾并标明不全`() {
        val file = Files.createTempFile("link", ".jsonl")
        try {
            val lines = (1..5).flatMap { i ->
                listOf(
                    """{"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":"问题 $i"}}""",
                    """{"type":"assistant","message":{"role":"assistant","content":[{"type":"tool_use","id":"t$i","name":"Bash","input":{}}],"stop_reason":"tool_use"}}""",
                    """{"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"回答 $i"}],"stop_reason":"end_turn"}}""",
                )
            }
            Files.writeString(file, lines.joinToString("\n", postfix = "\n"))
            val whole = readLinkedHistory(AgentType.CLAUDE, file, limit = 2)
            assertEquals(listOf(LinkedExchange("问题 4", "回答 4", false, "cli_input"), LinkedExchange("问题 5", "回答 5", false, "cli_input")), whole.exchanges)
            assertFalse(whole.partial)

            val tail = readLinkedHistory(AgentType.CLAUDE, file, limit = 50, tailBytes = (lines.takeLast(4).sumOf { it.toByteArray().size + 1 } + 10).toLong())
            assertTrue(tail.partial)
            assertEquals("截断处的半行丢掉，只剩完整的最后一轮", listOf(LinkedExchange("问题 5", "回答 5", false, "cli_input")), tail.exchanges.filter { it.user != null })
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `过长的话只保留开头`() {
        val file = Files.createTempFile("link", ".jsonl")
        try {
            val long = "长".repeat(EXCHANGE_TEXT_CHARS + 100)
            Files.writeString(file, """{"type":"user","origin":{"kind":"human"},"message":{"role":"user","content":"$long"}}""" + "\n")
            val user = readLinkedHistory(AgentType.CLAUDE, file, limit = 1).exchanges.single().user!!
            assertEquals(EXCHANGE_TEXT_CHARS + 1, user.length)
            assertTrue(user.endsWith("…"))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `输入渠道只看结构化记录，正文里的署名不算来源证据`() {
        val inputs = sequenceOf(
            """{"type":"user","origin":{"kind":"plugin","name":"imux-inbox","asUser":true},"message":{"role":"user","content":"第一轮"}}""",
            """{"type":"user","message":{"role":"user","content":"[指挥官]\nCodex 会话「测试」发来：\n\n第二轮"}}""",
            """{"type":"user","origin":{"kind":"plugin","name":"other"},"message":{"role":"user","content":"第三轮"}}""",
        )
        val turns = linkedExchanges(inputs.mapNotNull { linkLine(it, AgentType.CLAUDE) }, false)
        assertEquals(listOf("imux_inbox", null, "plugin"), turns.map { it.inputOrigin })
        assertEquals("[指挥官]\nCodex 会话「测试」发来：\n\n第二轮", turns[1].user)
    }

    @Test
    fun `正文在前，发送者和回话方式放在末行`() {
        val seen = mutableListOf<Pair<String, List<Any>>>()
        val text = linkedMessage("abc", AgentType.CODEX, "改登录页", "  你那边别动 Login.kt  ", { key, args -> seen += key to args; "<$key>" })
        assertEquals("你那边别动 Login.kt\n\n<sessionlink.message.sender> · <sessionlink.message.footer>", text)
        assertEquals(listOf("Codex", "改登录页"), seen[0].second)
        assertEquals(listOf("abc"), seen[1].second)
    }

    @Test fun `末行有标签时省略标题，无标签时保留标题，回复编号始终完整`() {
        val zh = PluginLanguage.SIMPLIFIED_CHINESE
        fun send(tags: List<String>) = linkedMessage("01234567-abcd", AgentType.CODEX, "考研资料清洗", "核对第三批",
            { key, args -> ImuxBundle.message(zh, key, *args.toTypedArray()) }, tags)
        assertEquals("核对第三批\n\n来自 [总监] Codex 会话 · 回复「01234567-abcd」", send(listOf("总监")))
        assertEquals("核对第三批\n\n来自 [指挥官,资料组] Codex 会话 · 回复「01234567-abcd」", send(listOf("指挥官", "资料组")))
        assertEquals("核对第三批\n\n来自 Codex 会话「考研资料清洗」 · 回复「01234567-abcd」", send(emptyList()))
    }

    @Test fun `没有独立标题时编号只在末尾出现，手动指定的方括号标题保留`() {
        fun reply(title: String?, tags: List<String> = emptyList()) = linkedMessage("12345678-abc", AgentType.CODEX, title, "已完成",
            { key, args -> ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, key, *args.toTypedArray()) }, tags)
        val signature = "Codex 会话 · 回复「12345678-abc」"
        assertEquals("已完成\n\n来自 $signature", reply(null))
        assertEquals("已完成\n\n来自 [指挥官1] $signature", reply(null, listOf("指挥官1")))
        assertEquals("已完成\n\n来自 $signature", reply("  "))
        assertTrue(reply("[资料组] 校对「第三批」").contains("来自 Codex 会话「[资料组] 校对「第三批」」"))
    }

    @Test fun `各语言保留正文分行，长标题收为一行，回信地址不缩短`() {
        val id = "imux-01234567-89ab-cdef-0123-456789abcdef"
        for (language in PluginLanguage.entries) {
            fun send(tags: List<String>) = linkedMessage(id, AgentType.CODEX, "登录\r\n" + "测".repeat(50), "第一行\n第二行",
                { key, args -> ImuxBundle.message(language, key, *args.toTypedArray()) }, tags)
            val text = send(emptyList())
            assertEquals(language.name, listOf("第一行", "第二行", "", text.lines().last()), text.lines())
            val signature = text.lines().last()
            assertTrue(signature, signature.contains("登录 " + "测".repeat(16) + "…"))
            assertTrue(signature, signature.contains("Codex") && signature.endsWith("「$id」"))
            assertFalse(signature, signature.contains("send_to_session"))
            val tagged = send(listOf("总监"))
            assertTrue(tagged, tagged.startsWith("第一行\n第二行\n\n"))
            assertTrue(tagged, tagged.lines().last().contains("[总监] Codex"))
            assertFalse(tagged, tagged.contains("登录"))
            assertFalse(tagged, tagged.contains("send_to_session"))
            assertTrue(tagged, tagged.endsWith("「$id」"))
        }
    }

    @Test
    fun `长内容存进工程的 imux 目录：全文原样、不进 Git，两份不互相覆盖，过期的日期目录清掉、没过期的留着`() {
        val root = Files.createTempDirectory("project")
        val messages = root.resolve(".imux/messages")
        for (day in listOf("2026-12-18", "2026-12-19")) Files.writeString(Files.createDirectories(messages.resolve(day)).resolve("old.md"), "旧")
        val now = java.time.LocalDateTime.of(2026, 12, 26, 15, 30, 12)
        val text = "第一行\n\"引号\"与 {0} 花括号\n" + "字".repeat(20_000)

        val first = saveLinkedText(root, text, now)
        val second = saveLinkedText(root, "另一条", now)

        assertTrue(first.toString(), first.isAbsolute && first.startsWith(messages.resolve("2026-12-26")))
        assertEquals(text, Files.readString(first))
        assertEquals("另一条", Files.readString(second))
        assertEquals("*\n", Files.readString(root.resolve(".imux/.gitignore")))
        assertFalse("超过 7 天的清掉", Files.exists(messages.resolve("2026-12-18")))
        assertTrue("刚好 7 天的留着", Files.exists(messages.resolve("2026-12-19")))
    }

    @Test
    fun `长内容的正文在每种语言里都带上字数、路径和开头`() {
        for (language in com.github.izerui.imux.settings.PluginLanguage.entries) {
            val body = linkedFileText("先改{登录}页" + "字".repeat(9_000), java.nio.file.Path.of("/p/it's/long.md")) { key, args ->
                com.github.izerui.imux.ImuxBundle.message(language, key, *args.toTypedArray())
            }
            assertTrue("$language 字数：$body", body.contains("9007"))
            assertTrue("$language 路径：$body", body.contains(java.nio.file.Path.of("/p/it's/long.md").toString()))
            assertTrue("$language 开头：$body", body.contains("\n先改{登录}页字") && body.endsWith("字…"))
        }
    }

    @Test
    fun `长内容的开头不把一个表情切成两半`() {
        // 第 300 个位置正好落在表情中间
        val text = "字".repeat(FILE_PREVIEW_CHARS - 1) + "😀" + "字".repeat(9_000)
        linkedFileText(text, java.nio.file.Path.of("/p/long.md")) { _, args ->
            assertEquals("字".repeat(FILE_PREVIEW_CHARS - 1) + "…", args.last())
            ""
        }
    }

    @Test
    fun `长内容里混进半个残缺字符也照样存得下，其余原样`() {
        val file = saveLinkedText(Files.createTempDirectory("project"), "前面\uD83D后面😀")
        assertEquals("前面?后面😀", Files.readString(file))
    }
}
