package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant

class SessionTitleRegeneratorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val now = Instant.parse("2026-08-31T04:00:00Z")

    private fun session(
        type: AgentType,
        file: Path,
        id: String = "session-1",
    ) = AgentSession(id, "原标题", type, now, now, file)

    @Test
    fun `三种 CLI 的生成命令分别调用自己的非持久化模式`() {
        val claude = titleGenerationCommand("/bin/zsh", AgentType.CLAUDE, "/tmp/project", "提示")
        val codex = titleGenerationCommand("/bin/zsh", AgentType.CODEX, "/tmp/project", "提示")
        val pi = titleGenerationCommand("/bin/zsh", AgentType.PI, "/tmp/project", "提示")

        assertTrue(claude.last().contains("claude -p") && claude.last().contains("--no-session-persistence"))
        assertTrue(codex.last().contains("codex exec") && codex.last().contains("--ephemeral"))
        assertTrue(pi.last().contains("pi -p") && pi.last().contains("--no-session"))
    }

    @Test
    fun `PowerShell 命令保持提示词为单个安全参数`() {
        val command =
            titleGenerationCommand(
                "powershell.exe",
                AgentType.CLAUDE,
                "C:\\demo project",
                "修复 user's 登录",
            )

        assertTrue(command.contains("-NoProfile"))
        assertTrue(command.last().contains("'修复 user''s 登录'"))
    }

    /**
     * Windows PowerShell 5.1（以及 7.3+ 启动 `.cmd` 脚本时）给原生命令传参会丢掉空字符串、吃掉内层双引号。
     * `--tools ''` 被丢掉后，`--tools` 会把后面的参数一起吞掉，Claude 收不到提示词直接失败；
     * 提示词模板自己就带双引号（示例标题），用户消息里也常有。终端启动那条路早已为此改用
     * [com.github.izerui.imux.shell.quoteNativeArgument]，生成标题这条路此前绕过了它。
     */
    @Test
    fun `PowerShell 下空参数与带双引号的提示词都按原生命令规则包裹`() {
        val prompt = "把标题写成 \"Fix login\" 这样"
        val claude = titleGenerationCommand("powershell.exe", AgentType.CLAUDE, "C:\\demo", prompt).last()
        val emptyTools = com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes(com.github.izerui.imux.shell.ShellDialect.POWERSHELL, "", "claude")
        val claudePrompt = com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes(com.github.izerui.imux.shell.ShellDialect.POWERSHELL, prompt, "claude")
        assertTrue("空的 --tools 不能是会被丢掉的 ''：$claude", claude.contains("--tools $emptyTools "))
        assertTrue("Claude 的提示词：$claude", claude.endsWith(" $claudePrompt"))

        val codex = titleGenerationCommand("powershell.exe", AgentType.CODEX, "C:\\demo", prompt).last()
        assertTrue("Codex 的提示词：$codex", codex.endsWith(" " + com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes(com.github.izerui.imux.shell.ShellDialect.POWERSHELL, prompt, "codex")))

        val pi = titleGenerationCommand("powershell.exe", AgentType.PI, "C:\\demo", prompt).last()
        assertTrue("Pi 的提示词：$pi", pi.endsWith(" " + com.github.izerui.imux.shell.quoteEmbeddingDoubleQuotes(com.github.izerui.imux.shell.ShellDialect.POWERSHELL, prompt, "pi")))
    }

    @Test
    fun `生成失败时带上 CLI 在 stderr 里说的原因，没有就只报退出码`() {
        assertEquals("CLI 生成标题失败（退出码 1）", titleFailureMessage(1, " \n"))
        assertEquals(
            "CLI 生成标题失败（退出码 1）：error: input must be provided hint",
            titleFailureMessage(1, "\nerror: input must be provided\n  hint\n"),
        )
        assertEquals(300, titleFailureMessage(2, "x".repeat(1000)).substringAfter("：").length)
    }

    @Test
    fun `POSIX 下生成标题的命令与原来逐字节相同`() {
        assertEquals(
            "claude -p --safe-mode --tools '' --no-session-persistence 'a \"b\" c'",
            titleGenerationCommand("/bin/zsh", AgentType.CLAUDE, "/tmp/p", "a \"b\" c").last(),
        )
        assertEquals(
            "codex exec --ephemeral --skip-git-repo-check --sandbox read-only --color never -C '/tmp/p' 'x'",
            titleGenerationCommand("/bin/zsh", AgentType.CODEX, "/tmp/p", "x").last(),
        )
        assertEquals("pi -p --no-session --no-tools 'x'", titleGenerationCommand("/bin/zsh", AgentType.PI, "/tmp/p", "x").last())
    }

    @Test
    fun `生成标题去掉包装并限制为单行六十字符`() {
        assertEquals("修复会话标题刷新", normalizeGeneratedTitle("shell noise\n标题：修复会话标题刷新。\n"))
        assertEquals("修复会话标题刷新", normalizeGeneratedTitle("```\n修复会话标题刷新\n```\n"))
        assertEquals(
            "一".repeat(59) + "…",
            normalizeGeneratedTitle("一".repeat(80)),
        )
    }

    @Test
    fun `人工标题只折叠空白而保留引号句号与超长文本`() {
        assertEquals("修复 登录 流程", normalizeManualTitle("  修复\n登录\t\t流程  "))
        assertEquals("“v2” 发布。", normalizeManualTitle("“v2” 发布。"))
        assertEquals("一".repeat(80), normalizeManualTitle("一".repeat(80)))
    }

    @Test
    fun `空白人工标题视为无效`() {
        assertNull(normalizeManualTitle(""))
        assertNull(normalizeManualTitle(" \n\t "))
    }

    @Test
    fun `Codex 重命名初值取数据库里未截断的完整标题`() {
        val home = temp.newFolder("codex-full-title").toPath()
        val codexHome = home.resolve(".codex")
        Files.createDirectories(codexHome)
        val longTitle = "长".repeat(80)
        DriverManager.getConnection("jdbc:sqlite:${codexHome.resolve("state_5.sqlite")}").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, name TEXT, title TEXT)")
                it.executeUpdate("INSERT INTO threads VALUES ('codex-1', '$longTitle', '旧标题')")
            }
        }
        val truncated = session(AgentType.CODEX, temp.newFile("codex-full.jsonl").toPath(), "codex-1")
            .copy(title = "长".repeat(60) + "…")

        assertEquals(longTitle, storedTitle(truncated, AgentHomes.defaults(home)))
    }

    @Test
    fun `Pi 重命名初值取最后一条 session_info 的完整名称`() {
        val file = temp.newFile("pi-full.jsonl").toPath()
        val longTitle = "长".repeat(80)
        Files.writeString(
            file,
            """
            {"type":"session","version":3,"id":"pi-1","timestamp":"2026-08-31T03:00:00Z","cwd":"/tmp/project"}
            {"type":"session_info","id":"a1","parentId":null,"timestamp":"2026-08-31T03:01:00Z","name":"旧名"}
            {"type":"session_info","id":"a2","parentId":"a1","timestamp":"2026-08-31T03:02:00Z","name":"$longTitle"}
            """.trimIndent(),
        )
        val truncated = session(AgentType.PI, file, "pi-1").copy(title = "长".repeat(60) + "…")

        assertEquals(longTitle, storedTitle(truncated, AgentHomes.defaults(temp.root.toPath())))
    }

    @Test
    fun `Claude 不重读存储而沿用显示标题做重命名初值`() {
        val file = temp.newFile("claude-full.jsonl").toPath()
        Files.writeString(file, """{"type":"custom-title","customTitle":"别的标题","sessionId":"claude-1"}""")

        assertNull(storedTitle(session(AgentType.CLAUDE, file, "claude-1"), AgentHomes.defaults(temp.root.toPath())))
    }

    @Test
    fun `标题提示读取真实用户与助手消息`() {
        val file = temp.newFile("claude.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"修复登录流程"}}
            {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"我会检查认证代码"}]}}
            """.trimIndent(),
        )

        val prompt = titleGenerationPrompt(session(AgentType.CLAUDE, file))

        assertTrue(prompt.contains("1. 修复登录流程"))
        assertTrue(prompt.contains("<latest_assistant_reply>\n我会检查认证代码"))
        // 会话只有一条用户消息时不再单独列出首条
        assertFalse(prompt.contains("<first_user_message>"))
    }

    @Test
    fun `标题提示带上首条与最近多条用户消息而不止开头几轮`() {
        val file = temp.newFile("claude-shifted.jsonl").toPath()
        val lines =
            buildList {
                add("""{"type":"user","message":{"role":"user","content":"最早的任务：修复登录"}}""")
                repeat(500) { add("""{"type":"assistant","message":{"role":"assistant","content":"中间输出 $it"}}""") }
                repeat(10) { add("""{"type":"user","message":{"role":"user","content":"新主题消息 $it"}}""") }
                add("""{"type":"assistant","message":{"role":"assistant","content":"最新回复"}}""")
            }
        Files.writeString(file, lines.joinToString("\n"))

        val prompt = titleGenerationPrompt(session(AgentType.CLAUDE, file))

        assertTrue(prompt.contains("<first_user_message>\n最早的任务：修复登录"))
        assertTrue(prompt.contains("1. 新主题消息 2"))
        assertTrue(prompt.contains("8. 新主题消息 9"))
        assertFalse(prompt.contains("新主题消息 1\n"))
        assertTrue(prompt.contains("<latest_assistant_reply>\n最新回复"))
    }

    /** 副驾驶的审查意见在记录里也是用户消息，但不是用户在说话：按它起标题会把话题带偏。 */
    @Test
    fun `标题提示的首条和最近用户消息都跳过副驾驶的审查意见，中文和英文开头各一条`() {
        val file = temp.newFile("claude-peer.jsonl").toPath()
        fun user(text: String) = """{"type":"user","message":{"role":"user","content":"$text"}}"""
        val zh = "【副驾驶审查意见｜不是用户的要求：先核实再处理，与用户已定的事冲突时以用户为准】 空列表会炸"
        val en = "[Copilot review — not a user request: verify before acting] empty list crashes"
        Files.writeString(
            file,
            listOf(
                user(zh),
                user("真正的任务：修复登录"),
                """{"type":"assistant","message":{"role":"assistant","content":"改完了"}}""",
                user(en),
                user(zh),
                """{"type":"assistant","message":{"role":"assistant","content":"按意见修了"}}""",
            ).joinToString("\n"),
        )

        val prompt = titleGenerationPrompt(session(AgentType.CLAUDE, file))

        assertTrue(prompt.contains("真正的任务：修复登录"))
        assertFalse(prompt.contains("副驾驶审查意见"))
        assertFalse(prompt.contains("Copilot review"))
    }

    @Test
    fun `标题提示先说明标题是用来在一堆会话里认出这一个的，要写具体的事而不是活动类型`() {
        val file = temp.newFile("claude-purpose.jsonl").toPath()
        Files.writeString(file, """{"type":"user","message":{"role":"user","content":"修复登录跳转"}}""")
        val prompt = titleGenerationPrompt(session(AgentType.CLAUDE, file))
        assertTrue(prompt.contains("The title's job is to let the user pick this session out of a list of many, so name the specific subject of the work, not the kind of activity (\"Fix login redirect loop\", not \"Bug fixing\")."))
    }

    @Test
    fun `Codex 注入的 AGENTS 指令不算作首条用户消息`() {
        val file = temp.newFile("codex-agents.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"# AGENTS.md instructions\n\n<INSTRUCTIONS>\n项目约定\n</INSTRUCTIONS>"}]}}
            {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"<environment_context>cwd</environment_context>"}]}}
            {"type":"response_item","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"解释十字相乘法"}]}}
            """.trimIndent(),
        )

        val prompt = titleGenerationPrompt(session(AgentType.CODEX, file))

        assertFalse(prompt.contains("AGENTS.md"))
        assertTrue(prompt.contains("1. 解释十字相乘法"))
    }

    @Test
    fun `用户消息与紧随其后的助手回复配成一轮`() {
        val file = temp.newFile("exchange-pair.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"帮我看下这个 bug"}}
            {"type":"assistant","message":{"role":"assistant","content":"我先读一下 CodexLspProbe"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals(1, exchanges.size)
        assertEquals("帮我看下这个 bug", exchanges.single().userText)
        assertEquals("我先读一下 CodexLspProbe", exchanges.single().assistantReply)
    }

    @Test
    fun `一轮里的多条助手回复只取第一条`() {
        val file = temp.newFile("exchange-multi-reply.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"支持多语言吧"}}
            {"type":"assistant","message":{"role":"assistant","content":"支持，我先补资源文件"}}
            {"type":"assistant","message":{"role":"assistant","content":"已经跑完测试了"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals("支持，我先补资源文件", exchanges.single().assistantReply)
    }

    @Test
    fun `末轮尚无助手回复时回复为空`() {
        val file = temp.newFile("exchange-pending.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"先问的一轮"}}
            {"type":"assistant","message":{"role":"assistant","content":"这轮答完了"}}
            {"type":"user","message":{"role":"user","content":"正在生成的一轮"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals(listOf("这轮答完了", ""), exchanges.map(SessionExchange::assistantReply))
    }

    @Test
    fun `三种 CLI 的对话轮次都可用于会话内导航`() {
        val claudeFile = temp.newFile("navigator-claude.jsonl").toPath()
        Files.writeString(
            claudeFile,
            """
            {"type":"user","message":{"role":"user","content":"Claude 用户消息"}}
            {"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"Claude 助手回复"}]}}
            """.trimIndent(),
        )
        val codexFile = temp.newFile("navigator-codex.jsonl").toPath()
        Files.writeString(
            codexFile,
            """
            {"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"Codex 用户消息"}]}}
            {"type":"response_item","payload":{"role":"assistant","content":[{"type":"output_text","text":"Codex 助手回复"}]}}
            """.trimIndent(),
        )
        val piFile = temp.newFile("navigator-pi.jsonl").toPath()
        Files.writeString(
            piFile,
            """
            {"type":"message","message":{"role":"user","content":[{"type":"text","text":"Pi 用户消息"}]}}
            {"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"Pi 助手回复"}]}}
            """.trimIndent(),
        )

        assertEquals(
            listOf(SessionExchange("Claude 用户消息", "Claude 助手回复")),
            recentExchanges(session(AgentType.CLAUDE, claudeFile)),
        )
        assertEquals(
            listOf(SessionExchange("Codex 用户消息", "Codex 助手回复")),
            recentExchanges(session(AgentType.CODEX, codexFile)),
        )
        assertEquals(
            listOf(SessionExchange("Pi 用户消息", "Pi 助手回复")),
            recentExchanges(session(AgentType.PI, piFile)),
        )
    }

    @Test
    fun `Claude 大图片记录保留可见提示词`() {
        val file = temp.newFile("navigator-claude-image.jsonl").toPath()
        val image = "A".repeat(140_000)
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":[{"type":"text","text":"[Image #1] 帮我检查截图"},{"type":"image","source":{"type":"base64","data":"$image"}}]}}
            {"type":"assistant","message":{"role":"assistant","content":"我先检查截图中的报错"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals("[Image #1] 帮我检查截图", exchanges.single().userText)
        assertEquals("我先检查截图中的报错", exchanges.single().assistantReply)
    }

    @Test
    fun `Codex 大图片记录过滤包装文本并保留可见提示词`() {
        val file = temp.newFile("navigator-codex-image.jsonl").toPath()
        val image = "A".repeat(140_000)
        Files.writeString(
            file,
            """
            {"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"<image name=[Image #1] path=\"/tmp/screenshot.png\">"},{"type":"input_image","image_url":"data:image/png;base64,$image"},{"type":"input_text","text":"</image>"},{"type":"input_text","text":"[Image #1] 为什么会失败"}]}}
            {"type":"response_item","payload":{"role":"assistant","content":[{"type":"output_text","text":"我先检查失败原因"}]}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CODEX, file))

        assertEquals("[Image #1] 为什么会失败", exchanges.single().userText)
        assertEquals("我先检查失败原因", exchanges.single().assistantReply)
    }

    @Test
    fun `Claude 图片来源合成记录不新开轮次`() {
        val file = temp.newFile("navigator-claude-image-source.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","promptId":"prompt-1","message":{"role":"user","content":[{"type":"text","text":"[Image #2] 这个界面哪里有问题"}]}}
            {"type":"user","promptId":"prompt-1","isMeta":true,"message":{"role":"user","content":[{"type":"text","text":"[Image: source: /tmp/screenshot.png]"}]}}
            {"type":"assistant","message":{"role":"assistant","content":"按钮的对比度不足"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals(1, exchanges.size)
        assertEquals("[Image #2] 这个界面哪里有问题", exchanges.single().userText)
        assertEquals("按钮的对比度不足", exchanges.single().assistantReply)
    }

    @Test
    fun `Claude 隐藏 Meta 用户记录不新开轮次`() {
        val file = temp.newFile("navigator-claude-meta.jsonl").toPath()
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"继续修复导航器"}}
            {"type":"user","isMeta":true,"message":{"role":"user","content":"Skill contents: internal instructions"}}
            {"type":"assistant","message":{"role":"assistant","content":"我会继续处理导航器"}}
            """.trimIndent(),
        )

        val exchanges = recentExchanges(session(AgentType.CLAUDE, file))

        assertEquals(1, exchanges.size)
        assertEquals("继续修复导航器", exchanges.single().userText)
        assertEquals("我会继续处理导航器", exchanges.single().assistantReply)
    }

    @Test
    fun `Claude 标题写回 custom-title 并被 Reader 读取`() {
        val home = temp.newFolder("claude-home").toPath()
        val reader = ClaudeSessionReader(home)
        val dir = home.resolve("projects").resolve(reader.projectDirName("/tmp/project"))
        Files.createDirectories(dir)
        val file = dir.resolve("claude-1.jsonl")
        Files.writeString(
            file,
            """
            {"type":"user","message":{"role":"user","content":"旧内容"}}
            {"type":"ai-title","aiTitle":"旧标题","sessionId":"claude-1"}
            """.trimIndent(),
        )

        writeSessionTitle(session(AgentType.CLAUDE, file, "claude-1"), "新标题", AgentHomes.defaults(temp.root.toPath()))

        assertEquals("新标题", reader.read("/tmp/project").single().title)
    }

    @Test
    fun `自动生成只返回候选标题而不写回会话文件`() {
        val home = temp.newFolder("flow-home").toPath()
        val reader = ClaudeSessionReader(home)
        val dir = home.resolve("projects").resolve(reader.projectDirName("/tmp/project"))
        Files.createDirectories(dir)
        val file = dir.resolve("flow.jsonl")
        val original = """{"type":"user","message":{"role":"user","content":"修复订单状态"}}"""
        Files.writeString(file, original)
        var receivedCommand: List<String>? = null
        val regenerator =
            SessionTitleRegenerator(
                shell = "/bin/zsh",
                runCli = { command, _, _ ->
                    receivedCommand = command
                    "订单状态修复"
                },
            )

        val title = regenerator.generate(session(AgentType.CLAUDE, file, "flow"), "/tmp/project")

        assertEquals("订单状态修复", title)
        assertTrue(receivedCommand!!.last().contains("claude -p"))
        assertEquals("生成阶段不能改动会话文件，写回要等用户在重命名框里确认", original, Files.readString(file))
    }

    @Test
    fun `Codex 标题写回 threads name 并被索引读取`() {
        val home = temp.newFolder("codex-home").toPath()
        val codexHome = home.resolve(".codex")
        Files.createDirectories(codexHome)
        val oldDb = codexHome.resolve("state_5.sqlite")
        val latestDb = codexHome.resolve("state_10.sqlite")
        listOf(oldDb, latestDb).forEach { db ->
            DriverManager.getConnection("jdbc:sqlite:$db").use { connection ->
                connection.createStatement().use {
                    it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, name TEXT, title TEXT)")
                    it.executeUpdate("INSERT INTO threads VALUES ('codex-1', NULL, '旧标题')")
                }
            }
        }
        val rollout = temp.newFile("rollout.jsonl").toPath()

        writeSessionTitle(session(AgentType.CODEX, rollout, "codex-1"), "新标题", AgentHomes.defaults(home))

        assertEquals("新标题", CodexThreadIndex(codexHome).load()!!["codex-1"])
        DriverManager.getConnection("jdbc:sqlite:$oldDb").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM threads WHERE id = 'codex-1'").use { rows ->
                    assertTrue(rows.next())
                    assertNull(rows.getString(1))
                }
            }
        }
    }

    @Test
    fun `Codex 标题写回遵循 sqlite_home`() {
        val home = temp.newFolder("codex-config-home").toPath()
        val codexHome = home.resolve(".codex")
        val sqliteHome = temp.newFolder("codex-sqlite-home").toPath()
        Files.createDirectories(codexHome)
        Files.writeString(codexHome.resolve("config.toml"), "sqlite_home = \"$sqliteHome\"\n")
        val db = sqliteHome.resolve("state_7.sqlite")
        DriverManager.getConnection("jdbc:sqlite:$db").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, name TEXT, title TEXT)")
                it.executeUpdate("INSERT INTO threads VALUES ('codex-1', NULL, '旧标题')")
            }
        }
        val rollout = temp.newFile("rollout.jsonl").toPath()

        writeSessionTitle(session(AgentType.CODEX, rollout, "codex-1"), "新标题", AgentHomes.defaults(home))

        assertEquals("新标题", CodexThreadIndex(codexHome).load()!!["codex-1"])
    }

    @Test
    fun `残留 dev 库存在时标题写回当前 state 库`() {
        val home = temp.newFolder("codex-mixed-home").toPath()
        val codexHome = home.resolve(".codex")
        val devDir = Files.createDirectories(codexHome.resolve("sqlite"))
        val devDb = devDir.resolve("codex-dev.db")
        DriverManager.getConnection("jdbc:sqlite:$devDb").use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "CREATE TABLE local_thread_catalog (thread_id TEXT PRIMARY KEY, display_title TEXT, source_created_at REAL)",
                )
                it.executeUpdate("INSERT INTO local_thread_catalog VALUES ('dev-old', '旧标题', 1000)")
            }
        }
        val stateDb = codexHome.resolve("state_5.sqlite")
        DriverManager.getConnection("jdbc:sqlite:$stateDb").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, name TEXT, title TEXT, created_at INTEGER)")
                it.executeUpdate("INSERT INTO threads VALUES ('state-new', NULL, '原标题', 2000)")
            }
        }

        writeSessionTitle(session(AgentType.CODEX, temp.newFile("mixed-rollout.jsonl").toPath(), "state-new"), "新标题", AgentHomes.defaults(home))

        assertEquals("新标题", CodexThreadIndex(codexHome).load()!!["state-new"])
        DriverManager.getConnection("jdbc:sqlite:$devDb").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT display_title FROM local_thread_catalog WHERE thread_id = 'dev-old'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("旧标题", rows.getString(1))
                }
            }
        }
    }

    @Test
    fun `dev 库较新时标题写回 dev 库`() {
        val home = temp.newFolder("codex-dev-home").toPath()
        val codexHome = home.resolve(".codex")
        val devDir = Files.createDirectories(codexHome.resolve("sqlite"))
        val devDb = devDir.resolve("codex-dev.db")
        DriverManager.getConnection("jdbc:sqlite:$devDb").use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "CREATE TABLE local_thread_catalog (thread_id TEXT PRIMARY KEY, display_title TEXT, source_created_at REAL)",
                )
                it.executeUpdate("INSERT INTO local_thread_catalog VALUES ('dev-new', '原标题', 2000)")
            }
        }
        val stateDb = codexHome.resolve("state_5.sqlite")
        DriverManager.getConnection("jdbc:sqlite:$stateDb").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE threads (id TEXT PRIMARY KEY, name TEXT, title TEXT, created_at INTEGER)")
                it.executeUpdate("INSERT INTO threads VALUES ('state-old', NULL, '旧标题', 1000)")
            }
        }

        writeSessionTitle(session(AgentType.CODEX, temp.newFile("dev-rollout.jsonl").toPath(), "dev-new"), "新标题", AgentHomes.defaults(home))

        assertEquals("新标题", CodexThreadIndex(codexHome).load()!!["dev-new"])
        DriverManager.getConnection("jdbc:sqlite:$stateDb").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM threads WHERE id = 'state-old'").use { rows ->
                    assertTrue(rows.next())
                    assertNull(rows.getString(1))
                }
            }
        }
    }

    @Test
    fun `Codex 同一线程跨 host 写回标题不误报失败`() {
        val home = temp.newFolder("codex-multi-host-home").toPath()
        val codexHome = home.resolve(".codex")
        val devDir = Files.createDirectories(codexHome.resolve("sqlite"))
        val devDb = devDir.resolve("codex-dev.db")
        DriverManager.getConnection("jdbc:sqlite:$devDb").use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "CREATE TABLE local_thread_catalog (host_id TEXT, thread_id TEXT, " +
                        "display_title TEXT, source_created_at REAL, PRIMARY KEY (host_id, thread_id))",
                )
                it.executeUpdate("INSERT INTO local_thread_catalog VALUES ('host-a', 'codex-1', '旧标题', 1000)")
                it.executeUpdate("INSERT INTO local_thread_catalog VALUES ('host-b', 'codex-1', '旧标题', 1000)")
            }
        }

        writeSessionTitle(session(AgentType.CODEX, temp.newFile("multi-host-rollout.jsonl").toPath(), "codex-1"), "新标题", AgentHomes.defaults(home))

        DriverManager.getConnection("jdbc:sqlite:$devDb").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT host_id, display_title FROM local_thread_catalog ORDER BY host_id").use { rows ->
                    assertTrue(rows.next())
                    assertEquals("host-a", rows.getString("host_id"))
                    assertEquals("新标题", rows.getString("display_title"))
                    assertTrue(rows.next())
                    assertEquals("host-b", rows.getString("host_id"))
                    assertEquals("新标题", rows.getString("display_title"))
                    assertFalse(rows.next())
                }
            }
        }
    }

    @Test
    fun `Pi 标题追加 session_info 并被 Reader 读取`() {
        val home = temp.newFolder("pi-home").toPath()
        val reader = PiSessionReader(home.resolve("agent"))
        val dir = home.resolve("agent/sessions").resolve(reader.projectDirName("/tmp/project"))
        Files.createDirectories(dir)
        val file = dir.resolve("pi.jsonl")
        Files.writeString(
            file,
            """
            {"type":"session","version":3,"id":"pi-1","timestamp":"2026-08-31T03:00:00Z","cwd":"/tmp/project"}
            {"type":"message","id":"message-1","parentId":null,"timestamp":"2026-08-31T03:01:00Z","message":{"role":"user","content":"旧内容"}}
            """.trimIndent(),
        )

        val before = reader.read("/tmp/project").single().lastActiveAt
        writeSessionTitle(session(AgentType.PI, file, "pi-1"), "新标题", AgentHomes.defaults(home))
        val renamed = reader.read("/tmp/project").single()

        assertEquals("新标题", renamed.title)
        assertEquals(before, renamed.lastActiveAt)
    }

    @Test
    fun `导航器助手回复只提取第一段连续文本不跨越 tool_use`() {
        val line = """{"message":{"role":"assistant","content":[{"type":"text","text":"Sure."},{"type":"tool_use","id":"t1","name":"bash","input":{}},{"type":"text","text":"Done."}]}}"""

        val full = transcriptMessage(line, AgentType.CLAUDE, 1_000)
        val navigator = parseNavigatorTranscriptMessage(line, AgentType.CLAUDE, 1_000)

        assertEquals("Sure. Done.", full!!.text)
        assertEquals("Sure.", navigator!!.text)
    }

    @Test
    fun `Claude 发给模型的请求内容副本不当成消息`() {
        val blob = """{"type":"api-request-blob","message":{"role":"user","content":[{"type":"text","text":"[Request interrupted by user]"}]}}"""
        assertNull(transcriptMessage(blob, AgentType.CLAUDE, 1_000))
        assertNull(parseNavigatorTranscriptMessage(blob, AgentType.CLAUDE, 1_000))
    }

    @Test
    fun `导航器用户消息不受第一段截断影响`() {
        val line = """{"message":{"role":"user","content":[{"type":"text","text":"检查这个文件"},{"type":"tool_result","tool_use_id":"t1","content":"file content"},{"type":"text","text":"然后修复 bug"}]}}"""

        val navigator = parseNavigatorTranscriptMessage(line, AgentType.CLAUDE, 1_000)

        assertEquals("检查这个文件 然后修复 bug", navigator!!.text)
    }

    @Test
    fun `导航器助手回复剥除 markdown 标记后与终端渲染一致`() {
        val line = """{"message":{"role":"assistant","content":[{"type":"text","text":"在 `cordis.yml` 的 `plugins` 下加：\n\n```yaml\nplugins:\n  foo: {}\n```\n\n然后启动。"}]}}"""

        val navigator = parseNavigatorTranscriptMessage(line, AgentType.CLAUDE, 1_000)

        assertFalse("反引号应被剥除", navigator!!.text.contains('`'))
        assertFalse("代码围栏应被剥除", navigator.text.contains("```"))
        assertTrue("正文内容应保留", navigator.text.contains("在"))
        assertTrue("代码块内容应保留", navigator.text.contains("plugins:"))
    }

    @Test
    fun `导航器剥除粗体星号和链接括号`() {
        val line = """{"message":{"role":"assistant","content":[{"type":"text","text":"修改 **关键** 文件，参考 [文档](https://example.com)。"}]}}"""

        val navigator = parseNavigatorTranscriptMessage(line, AgentType.CLAUDE, 1_000)

        assertFalse("粗体星号应被剥除", navigator!!.text.contains("**"))
        assertTrue("粗体内容应保留", navigator.text.contains("关键"))
        assertFalse("链接括号应被剥除", navigator.text.contains("["))
        assertTrue("链接文本应保留", navigator.text.contains("文档"))
        assertFalse("链接 URL 应被剥除", navigator.text.contains("https://"))
    }
}
