package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ModelWindowsTest {
    @get:Rule val temp = TemporaryFolder()

    private val catalog = """{
        "vendor":{"models":{"sample":{"limit":{"context":200000,"input":190000}}}},
        "vendor-coding-plan":{"models":{"sample":{"limit":{"context":64000}}}}
    }"""

    @Test fun `Codex 本地覆盖值只用于配置中的服务和模型`() {
        val home = temp.newFolder().toPath()
        Files.writeString(home.resolve("config.toml"), """
            model_provider = "custom"
            model = "gpt-6.3-astra"
            model_context_window = 1_000_000
        """.trimIndent())
        assertEquals(1000000L, codexConfiguredWindow(home, "gpt-6.3-astra", "custom"))
        assertNull(codexConfiguredWindow(home, "gpt-6.3-astra", "openai"))
        assertNull(codexConfiguredWindow(home, "other", "custom"))
    }

    @Test fun `Pi 同名模型按本地服务商选择窗口`() {
        val home = temp.newFolder().toPath()
        Files.writeString(home.resolve("models.json"), """{"providers":{
          "api":{"models":[{"id":"sample","contextWindow":1000000}]},
          "plan":{"models":[{"id":"sample","contextWindow":128000}]}
        }}""")
        assertEquals(1000000L, piConfiguredWindow(home, "api", "sample"))
        assertEquals(128000L, piConfiguredWindow(home, "plan", "sample"))
        assertNull(piConfiguredWindow(home, "unknown", "sample"))
    }

    @Test fun `Pi 仅为已定义且未填容量的自定义聊天模型使用默认窗口`() {
        val home = temp.newFolder().toPath()
        Files.writeString(home.resolve("models.json"), """{"providers":{"custom":{"models":[
            {"id":"sample"},{"id":"invalid","contextWindow":0},{"id":"other","type":"image"}
        ]}}}""")
        assertEquals(128000L, piConfiguredWindow(home, "custom", "sample"))
        assertNull(piConfiguredWindow(home, "custom", "missing"))
        assertNull(piConfiguredWindow(home, "custom", "invalid"))
        assertNull(piConfiguredWindow(home, "custom", "other"))
    }

    @Test fun `Claude 禁用百万窗口优先于型号和目录，项目设置能解除限制`() {
        val home = temp.newFolder().toPath()
        val project = temp.newFolder().toPath()
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("session.jsonl")
        val cwd = com.google.gson.Gson().toJson(project.toString())
        Files.writeString(file, """{"type":"assistant","cwd":$cwd,"message":{"role":"assistant","model":"claude-opus-4-7","usage":{"input_tokens":180000}}}""")
        Files.writeString(home.resolve("settings.json"), """{"env":{"CLAUDE_CODE_DISABLE_1M_CONTEXT":"1"}}""")
        fun verify(expected: Long) {
            val popup = readSessionUsage(AgentType.CLAUDE, file) {}.reading(AgentType.CLAUDE)
            assertEquals(expected, popup.window)
            assertEquals(popup, CacheLedgers.read(AgentType.CLAUDE, file)!!.reading)
        }
        verify(200000L)
        val local = Files.createDirectories(project.resolve(".claude")).resolve("settings.local.json")
        Files.writeString(local, """{"env":{"CLAUDE_CODE_DISABLE_1M_CONTEXT":"0"}}""")
        verify(1000000L)
        Files.writeString(local, """{"env":{"CLAUDE_CODE_DISABLE_1M_CONTEXT":"1"},"model":"opus[1m]"}""")
        verify(200000L)
        assertNull(claudeConfiguredWindow(file, "unknown-model", project.toString()))
    }

    @Test fun `Claude 按配置项合并用户和项目设置，删除覆盖后恢复继承`() {
        val home = temp.newFolder().toPath()
        val project = temp.newFolder().toPath()
        val config = Files.createDirectories(project.resolve(".claude"))
        val shared = config.resolve("settings.json")
        val local = config.resolve("settings.local.json")
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("session.jsonl")
        val cwd = com.google.gson.Gson().toJson(project.toString())
        Files.writeString(file, """{"type":"assistant","cwd":$cwd,"message":{"role":"assistant","model":"claude-opus-4-5","usage":{"input_tokens":180000}}}""")
        fun verify(expected: Double) {
            val popup = readSessionUsage(AgentType.CLAUDE, file) {}.reading(AgentType.CLAUDE)
            assertEquals(expected, popup.fraction!!, 1e-9)
            assertEquals(popup, CacheLedgers.read(AgentType.CLAUDE, file)!!.reading)
        }
        Files.writeString(home.resolve("settings.json"), """{"model":"opus[1m]","env":{"ANTHROPIC_DEFAULT_SONNET_MODEL":"sonnet[1m]"}}""")
        Files.writeString(shared, """{"model":"claude-opus-4-5"}""")
        verify(0.9)
        Files.writeString(local, """{"model":"opus[1m]","env":{"ANTHROPIC_DEFAULT_SONNET_MODEL":"sonnet"}}""")
        verify(0.18)
        assertNull(claudeConfiguredWindow(file, "claude-sonnet-4-5", project.toString()))
        Files.delete(local)
        verify(0.9)
        assertEquals(1000000L, claudeConfiguredWindow(file, "claude-sonnet-4-5", project.toString()))
        Files.delete(shared)
        verify(0.18)
    }

    @Test fun `Pi 内置模型优先读取对应服务商的本地覆盖值`() {
        val home = temp.newFolder().toPath()
        Files.writeString(home.resolve("models.json"), """{"providers":{
            "openai":{"modelOverrides":{"gpt-6.3-astra":{"contextWindow":230000},"invalid":{"contextWindow":0}}},
            "other":{"models":[{"id":"gpt-6.3-astra","contextWindow":100000}]},
            "custom":{"models":[{"id":"sample","contextWindow":300000},{"id":"fallback","contextWindow":50000}],
                "modelOverrides":{"sample":{"contextWindow":125000},"fallback":{"contextWindow":0}}}
        }}""")
        assertEquals(230000L, piConfiguredWindow(home, "openai", "gpt-6.3-astra"))
        assertEquals(100000L, piConfiguredWindow(home, "other", "gpt-6.3-astra"))
        assertEquals(125000L, piConfiguredWindow(home, "custom", "sample"))
        assertEquals(50000L, piConfiguredWindow(home, "custom", "fallback"))
        assertNull(piConfiguredWindow(home, "openai", "invalid"))
        assertNull(piConfiguredWindow(home, "unknown", "gpt-6.3-astra"))
    }

    @Test fun `Claude 按请求服务商选容量，增量读取压缩记录后仍保留服务商`() {
        val file = temp.newFile().toPath()
        val agent = AgentType.CLAUDE
        val row = """{"timestamp":"2026-12-17T00:00:00Z","type":"assistant","message":{"role":"assistant","id":"a","provider":"abacus","model":"gpt-6.3-astra","usage":{"input_tokens":100000}}}"""
        Files.write(file, listOf(row))
        fun verify(expected: ContextReading) {
            assertEquals(expected, readSessionUsage(agent, file) {}.reading(agent))
            assertEquals(expected, CacheLedgers.read(agent, file)!!.reading)
        }
        verify(ContextReading(100000, 1000000, 0.1, WindowSource.PROVIDER))
        val compact = """{"type":"system","subtype":"compact_boundary","compactMetadata":{"postTokens":20000}}"""
        Files.write(file, listOf(compact), java.nio.file.StandardOpenOption.APPEND)
        verify(ContextReading(20000, 1000000, 0.02, WindowSource.PROVIDER))
    }

    @Test fun `Pi 只上报总用量时更新上下文，不虚增缓存统计或续期`() {
        val file = temp.newFile().toPath()
        val agent = AgentType.PI
        val first = """{"timestamp":"2026-12-17T00:00:00Z","id":"a","type":"message","message":{"role":"assistant","provider":"abacus","model":"gpt-6.3-astra","usage":{"input":10000,"cacheRead":10000}}}"""
        val second = """{"timestamp":"2026-12-17T00:01:00Z","id":"b","type":"message","message":{"role":"assistant","provider":"abacus","model":"gpt-6.3-astra","usage":{"totalTokens":120000}}}"""
        Files.write(file, listOf(first))
        val before = CacheLedgers.read(agent, file)!!
        assertEquals(20000L, before.reading.used)
        assertNotNull(before.estimate)
        assertNotNull(before.sessionHit)
        Files.write(file, listOf(second), java.nio.file.StandardOpenOption.APPEND)
        val after = CacheLedgers.read(agent, file)!!
        val expected = ContextReading(120000, 1000000, 0.12, WindowSource.PROVIDER, "b")
        assertEquals(expected, readSessionUsage(agent, file) {}.reading(agent))
        assertEquals(expected, after.reading)
        assertEquals(before.estimate, after.estimate)
        assertEquals(before.sessionHit, after.sessionHit)
    }

    @Test fun `Pi 精简回复无需时间和分项，用户输入与保温不会替换读数`() {
        val reply = """{"id":"a","message":{"role":"assistant","model":"private-unknown","usage":{"totalTokens":321}}}"""
        val user = """{"id":"b","message":{"role":"user","usage":{"totalTokens":900}}}"""
        val warm = """{"timestamp":"2026-12-17T00:00:00Z","type":"usage","kind":"cache_warm","usage":{"input":500}}"""
        val expected = ContextReading(321, null, null, entryId = "a")
        assertEquals(expected, checkReading(AgentType.PI, reply, user))
        assertEquals(expected, checkReading(AgentType.PI, reply, warm))
    }

    @Test fun `套餐和普通接口容量不同，未指明来源就不猜`() {
        val windows = ModelWindows.parse(catalog)
        assertEquals(200000L, windows.lookup("vendor", "sample")?.size)
        assertEquals(64000L, windows.lookup("vendor-coding-plan", "sample")?.size)
        assertNull(windows.lookup(null, "vendor-coding-plan/sample"))
        assertNull(windows.lookup(null, "sample"))
    }

    @Test fun `带原厂前缀的模型通过中转站调用时不冒充原厂服务`() {
        val windows = ModelWindows.parse("""{
            "lab":{"models":{"sample":{"limit":{"context":1000000}}}},
            "gateway":{"models":{"lab/sample":{"limit":{"context":128000}}}}
        }""", """{"lab/sample":{"limit":{"context":262144}}}""")
        val publisher = WindowLimit(262144, WindowSource.PUBLISHER)
        assertEquals(publisher, windows.lookup("private", "lab/sample"))
        assertEquals(publisher, windows.lookup(null, "lab/sample"))
        assertEquals(WindowLimit(128000, WindowSource.PROVIDER), windows.lookup("gateway", "lab/sample"))
        assertEquals(WindowLimit(1000000, WindowSource.PROVIDER), windows.lookup("lab", "sample"))
    }

    private val channels = """{
        "openai":{"models":{"sample":{"canonical_id":"lab/base","limit":{"context":200000}}}},
        "openai-codex":{"models":{"sample":{"canonical_id":"lab/base","limit":{"context":64000}}}},
        "openai-chatgpt":{"models":{"sample":{"canonical_id":"lab/base","limit":{"context":96000}}}},
        "google-ai-plan":{"models":{"sample":{"canonical_id":"lab/base","limit":{"context":32000}}}}
    }"""
    private val labs = """{"lab/base":{"limit":{"context":300000}}}"""

    @Test fun `更新器请求压缩目录，解压后可离线读取订阅和原厂容量`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                if (it.requestHeaders.getFirst("Accept-Encoding") != "gzip") {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                val json = if (it.requestURI.path == "/models.json") labs else channels
                it.responseHeaders.add("Content-Encoding", "gzip")
                it.sendResponseHeaders(200, 0)
                java.util.zip.GZIPOutputStream(it.responseBody).use { out -> out.write(json.toByteArray()) }
            }
        }
        val file = temp.root.toPath().resolve("catalog.json")
        server.start()
        try {
            WindowCatalog.refresh(file) { url ->
                WindowCatalog.download(url.replace("https://models.dev", "http://127.0.0.1:${server.address.port}"))
            }
        } finally {
            server.stop(0)
        }
        val windows = ModelWindows.fromCompact(Files.readString(file))
        assertEquals(64000L, windows.lookup("openai-codex", "sample")?.size)
        assertEquals(300000L, windows.lookup(null, "sample")?.size)
    }

    @Test fun `按渠道选择同名模型，未知渠道按原厂编号查询`() {
        val urls = mutableListOf<String>()
        val file = temp.root.toPath().resolve("catalog.json")
        WindowCatalog.refresh(file) { url ->
            urls.add(url)
            if ("experimental" in url) channels.toByteArray() else labs.toByteArray()
        }
        assertEquals(listOf("https://models.dev/experimental/v2.0/api.json?include=openai-codex,openai-chatgpt,google-ai-plan",
            "https://models.dev/models.json?type=all"), urls)
        val windows = ModelWindows.fromCompact(Files.readString(file))
        assertEquals(200000L, windows.lookup("openai", "sample")?.size)
        assertEquals(64000L, windows.lookup("openai-codex", "sample")?.size)
        assertEquals(96000L, windows.lookup("openai-chatgpt", "sample")?.size)
        assertEquals(32000L, windows.lookup("google-ai-plan", "sample")?.size)
        assertEquals(WindowLimit(300000, WindowSource.PUBLISHER), windows.lookup(null, "sample"))
    }

    @Test fun `缺少订阅目录、原厂规格无效或下载失败时保留上次缓存`() {
        val file = temp.root.toPath().resolve("models.json")
        fun refresh(providers: String, models: String?) = WindowCatalog.refresh(file) { url ->
            if ("experimental" in url) providers.toByteArray() else models?.toByteArray() ?: throw java.io.IOException()
        }
        refresh(channels, labs)
        val previous = Files.readString(file)
        for ((providers, models) in listOf(catalog to labs, channels to "{}", channels to "{", channels to null)) {
            assertTrue(runCatching { refresh(providers, models) }.isFailure)
            assertEquals(previous, Files.readString(file))
        }
    }

    @Test fun `离线表保留订阅渠道和原厂容量`() {
        for (provider in listOf("openai", "openai-codex", "openai-chatgpt")) {
            assertEquals(provider, WindowLimit(1050000, WindowSource.PROVIDER), WindowCatalog.lookup(provider, "gpt-6.3-astra"))
        }
        assertEquals(WindowSource.PROVIDER, WindowCatalog.lookup("google-ai-plan", "gemini-4-carbon")?.source)
        assertEquals(WindowSource.PUBLISHER, WindowCatalog.lookup(null, "glm-5")?.source)
        assertEquals(WindowSource.PUBLISHER, WindowCatalog.lookup(null, "glm-4.6")?.source)
    }

    @Test fun `Codex 官方套餐信号只影响对应服务的目录选择`() {
        fun read(provider: String, plan: String) = sessionUsage(AgentType.CODEX, sequenceOf(
            """{"type":"session_meta","payload":{"model_provider":"$provider"}}""",
            """{"type":"turn_context","payload":{"model":"sample"}}""",
            """{"type":"event_msg","payload":{"type":"token_count","rate_limits":{"plan_type":"$plan"},"info":{"last_token_usage":{"total_tokens":100}}}}"""
        ))
        val plan = read("openai", "plus")
        assertEquals("openai", plan.provider)
        assertEquals("openai-codex", plan.catalogProvider)
        assertNull(read("openai", "unknown").catalogProvider)
        assertNull(read("custom", "plus").catalogProvider)
        val windows = ModelWindows.parse(channels, labs)
        fun resolved(usage: SessionUsage) = usage.resolveWindow(CodexUsageFormat, temp.root.toPath(), lookup = windows::lookup)
        assertEquals(64000L, resolved(plan).window)
        assertEquals(200000L, resolved(read("openai", "unknown")).window)
        assertEquals(300000L, resolved(read("custom", "plus")).window)
        assertEquals(16000L, resolved(plan.copy(window = 16000)).window)
    }

    @Test fun `Codex 套餐先到或后到时按订阅查表，切换服务后清除订阅`() {
        val meta = """{"type":"session_meta","payload":{"model_provider":"openai"}}"""
        val turn = """{"type":"turn_context","payload":{"model":"sample"}}"""
        val plan = """{"type":"event_msg","payload":{"type":"token_count","info":null,"rate_limits":{"plan_type":"plus"}}}"""
        val usage = """{"type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":45000}}}}"""
        val windows = ModelWindows.parse(channels, labs)
        fun size(vararg rows: String) = sessionUsage(AgentType.CODEX, sequenceOf(meta, turn, *rows))
            .resolveWindow(CodexUsageFormat, temp.root.toPath(), lookup = windows::lookup).window
        assertEquals(64000L, size(plan, usage))
        assertEquals(64000L, size(usage, plan))
        assertEquals(64000L, size(usage, plan.replace("\"info\":null,", "")))
        assertEquals(300000L, size(plan, usage, meta.replace("openai", "custom"), turn, usage.replace("45000", "46000")))
        val actual = usage.replace("\"info\":{", "\"info\":{\"model_context_window\":96000,")
        assertEquals(96000L, size(actual, plan))
    }

    @Test fun `Codex 追加套餐记录后小表和弹窗按新渠道查表且不改变缓存计时`() {
        val file = temp.newFile().toPath()
        val agent = AgentType.CODEX
        // 离线表中 gpt-4o 有 API 记录，订阅目录未收录，切换后应改用原厂估值。
        Files.write(file, listOf(
            """{"type":"session_meta","payload":{"model_provider":"openai"}}""",
            """{"type":"turn_context","payload":{"model":"gpt-4o"}}""",
            """{"timestamp":"2026-12-17T10:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":45000}}}}""",
        ))
        val before = CacheLedgers.read(agent, file)!!
        assertEquals(WindowSource.PROVIDER, before.reading.source)
        assertNotNull(before.estimate)
        val plan = """{"timestamp":"2026-12-17T10:01:00Z","type":"event_msg","payload":{"type":"token_count","info":null,"rate_limits":{"plan_type":"plus"}}}"""
        Files.write(file, listOf(plan), java.nio.file.StandardOpenOption.APPEND)
        val after = CacheLedgers.read(agent, file)!!
        assertEquals(WindowSource.PUBLISHER, after.reading.source)
        assertEquals(45000L, after.reading.used)
        assertEquals(after.reading, readSessionUsage(agent, file) {}.reading(agent))
        assertEquals(before.estimate, after.estimate)
    }

    @Test fun `Freehand 区分同一地址的 ChatGPT 登录和 API 密钥，不猜自动登录`() {
        val dir = temp.newFolder().toPath()
        val journal = Files.createDirectory(dir.resolve("log")).resolve("journal.jsonl")
        Files.writeString(journal, """{"ts":1,"kind":"model_call","model":"gpt-6.3-astra","input_tokens":1000}""")
        fun read(auth: String, base: String = "https://api.openai.com/v1"): SessionUsage {
            Files.writeString(dir.resolve("config.json"), """{"provider":"openai-responses","model":"gpt-6.3-astra","api_base":"$base","auth":"$auth"}""")
            val usage = readSessionUsage(AgentType.FREEHAND, journal) {}
            assertEquals(usage.reading(AgentType.FREEHAND), CacheLedgers.read(AgentType.FREEHAND, journal)!!.reading)
            return usage
        }
        assertEquals("openai-chatgpt", read("chatgpt").catalogProvider)
        assertEquals("openai", read("api_key").catalogProvider)
        assertNull(read("auto").catalogProvider)
        assertNull(read("chatgpt", "https://example.invalid/v1").catalogProvider)
    }

    private fun checkReading(agent: AgentType, vararg lines: String): ContextReading {
        val file = temp.newFolder().toPath().resolve("journal.jsonl")
        Files.write(file, lines.toList())
        val popup = readSessionUsage(agent, file) {}.reading(agent)
        val strip = CacheLedgers.read(agent, file)!!.reading
        assertEquals(agent.name, popup, strip)
        return strip
    }

    @Test fun `Claude 显式环境型号覆盖设置中的百万别名，其他家族映射不干扰`() {
        val home = temp.newFolder().toPath()
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("session.jsonl")
        Files.writeString(file, """{"type":"assistant","message":{"role":"assistant","model":"claude-opus-4-5","usage":{"input_tokens":180000}}}""")
        val config = home.resolve("settings.json")
        fun check(json: String, fraction: Double) {
            Files.writeString(config, json)
            val popup = readSessionUsage(AgentType.CLAUDE, file) {}.reading(AgentType.CLAUDE)
            assertEquals(fraction, popup.fraction!!, 1e-9)
            assertEquals(popup, CacheLedgers.read(AgentType.CLAUDE, file)!!.reading)
        }
        check("""{"model":"opus[1m]","env":{"ANTHROPIC_MODEL":"claude-opus-4-5"}}""", 0.9)
        check("""{"model":"opus","env":{"ANTHROPIC_DEFAULT_OPUS_MODEL":"claude-opus-4-5[1m]"}}""", 0.18)
        check("""{"model":"claude-opus-4-5","env":{"ANTHROPIC_DEFAULT_OPUS_MODEL":"opus[1m]"}}""", 0.9)
        check("""{"model":"opus","env":{"ANTHROPIC_MODEL":"opus[1m]"}}""", 0.18)
    }

    @Test fun `Claude 当前进程环境优先于普通型号设置，同一文件的读数不跨标签复用`() {
        val home = temp.newFolder().toPath()
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("session.jsonl")
        val config = home.resolve("settings.json")
        Files.writeString(config, """{"model":"opus[1m]"}""")
        Files.writeString(file, """{"type":"assistant","message":{"role":"assistant","model":"claude-opus-4-5","usage":{"input_tokens":180000}}}""")
        fun verify(env: Map<String, String>, expected: Double) {
            val popup = readSessionUsage(AgentType.CLAUDE, file, modelEnv = env) {}.reading(AgentType.CLAUDE)
            val strip = CacheLedgers.read(AgentType.CLAUDE, file, track = {}, modelEnv = env)!!.reading
            assertEquals(expected, popup.fraction!!, 1e-9)
            assertEquals(expected, strip.fraction!!, 1e-9)
        }
        val ordinary = mapOf("ANTHROPIC_MODEL" to "claude-opus-4-5")
        verify(ordinary, 0.90)
        verify(emptyMap(), 0.18)
        verify(mapOf("ANTHROPIC_MODEL" to "opus", "ANTHROPIC_DEFAULT_OPUS_MODEL" to "claude-opus-4-5[1m]"), 0.18)
        Files.writeString(config, """{"env":{"ANTHROPIC_MODEL":"opus[1m]"}}""")
        verify(ordinary, 0.18)
    }

    @Test fun `Codex 已切轮后迟到的请求不改变上下文、累计、缓存计时和命中统计`() {
        val agent = AgentType.CODEX
        val file = temp.newFile().toPath()
        fun turn(id: String, model: String) = """{"type":"turn_context","payload":{"turn_id":"$id","model":"$model"}}"""
        fun count(id: String, minute: String, total: Int) =
            """{"timestamp":"2026-12-21T10:$minute:00Z","type":"event_msg","payload":{"type":"token_count","turn_id":"$id","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":30000,"input_tokens":30000,"cached_input_tokens":10000},"model_context_window":200000}}}"""
        Files.write(file, listOf(turn("a", "gpt-6.3-astra"), count("a", "00", 30000), turn("b", "gpt-5.5")))
        val before = CacheLedgers.read(agent, file)!!
        assertNotNull(before.estimate)
        assertNotNull(before.sessionHit)
        Files.write(file, listOf(count("a", "15", 60000)), java.nio.file.StandardOpenOption.APPEND)
        val stale = CacheLedgers.read(agent, file)!!
        assertEquals(before.estimate, stale.estimate)
        assertEquals(before.sessionHit, stale.sessionHit)
        assertEquals(before.reading, stale.reading)
        assertEquals(30000L, readSessionUsage(agent, file) {}.total)
        Files.write(file, listOf(count("b", "16", 60000)), java.nio.file.StandardOpenOption.APPEND)
        val next = CacheLedgers.read(agent, file)!!
        assertEquals(java.time.Instant.parse("2026-12-21T10:16:00Z"), next.estimate!!.lastRequest)
        assertEquals("openai/gpt-5.5", next.estimate.source)
        assertEquals(20000L, next.sessionHit!!.read)
        assertEquals(60000L, readSessionUsage(agent, file) {}.total)
    }

    @Test fun `Codex 轮次窗口只补本轮请求，实报优先且换轮重播不污染旧请求`() {
        fun start(id: String, size: Long) = """{"type":"event_msg","payload":{"type":"task_started","turn_id":"$id","model_context_window":$size}}"""
        fun turn(id: String) = """{"type":"turn_context","payload":{"turn_id":"$id","model":"private-model"}}"""
        fun count(total: Long, extra: String = "") =
            """{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":180000}$extra}}}"""
        val first = arrayOf(start("a", 200000), turn("a"), count(200000))
        val expected = ContextReading(180000, 200000, 0.89, WindowSource.REPORTED)
        assertEquals(expected, checkReading(AgentType.CODEX, *first))
        assertEquals(expected, checkReading(AgentType.CODEX, *first, start("b", 500000), turn("b"), count(200000)))
        assertEquals(500000L, checkReading(AgentType.CODEX, *first, start("b", 500000), turn("b"), count(400000)).window)
        assertNull(checkReading(AgentType.CODEX, *first, turn("b"), count(400000)).window)
        assertEquals(300000L, checkReading(AgentType.CODEX, *first, count(200000, ""","model_context_window":300000""")).window)
    }

    @Test fun `Pi 追加新分支时继承分叉处的读数，回到根后清空旧用量`() {
        val file = temp.newFile().toPath()
        val first = """{"type":"message","id":"a","parentId":null,"message":{"role":"assistant","model":"private","usage":{"totalTokens":20000}}}"""
        val second = """{"type":"message","id":"b","parentId":"a","message":{"role":"assistant","model":"private","usage":{"totalTokens":180000}}}"""
        val fork = """{"type":"message","id":"c","parentId":"a","message":{"role":"user"}}"""
        val root = """{"type":"message","id":"d","parentId":null,"message":{"role":"user"}}"""
        fun append(row: String, expected: Long?) {
            Files.write(file, listOf(row), java.nio.file.StandardOpenOption.APPEND)
            val popup = readSessionUsage(AgentType.PI, file) {}.reading(AgentType.PI)
            assertEquals(expected, popup.used)
            assertEquals(popup, CacheLedgers.read(AgentType.PI, file)!!.reading)
        }
        append(first, 20000)
        append(second, 180000)
        append(fork, 20000)
        append(root, null)
    }

    @Test fun `Claude 同名模型按服务商目录估算，明确配置优先`() {
        val row = """{"type":"assistant","message":{"role":"assistant","provider":"frogbot","model":"claude-sonnet-4-6","usage":{"input_tokens":180000}}}"""
        val reading = checkReading(AgentType.CLAUDE, row)
        assertEquals(200000L, reading.window)
        assertEquals(0.9, reading.fraction!!, 0.00001)
        assertTrue(reading.estimated)
        val home = temp.newFolder().toPath()
        val transcript = Files.createDirectories(home.resolve("projects/test")).resolve("session.jsonl")
        Files.write(transcript, listOf(row))
        Files.writeString(home.resolve("settings.json"), """{"model":"sonnet[1m]"}""")
        val configured = CacheLedgers.read(AgentType.CLAUDE, transcript)!!.reading
        assertEquals(1000000L, configured.window)
        assertFalse(configured.estimated)
    }

    @Test fun `Codex 重复上报保留实际窗口，换请求不继承，迟到的旧用量不回滚`() {
        val turn = """{"type":"turn_context","payload":{"model":"gpt-6.3-astra"}}"""
        fun count(total: Int, used: Int, extra: String = "") =
            """{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"total_tokens":$total},"last_token_usage":{"total_tokens":$used}$extra}}}"""
        val first = count(350000, 180000, ""","model_context_window":200000""")
        val duplicate = count(350000, 180000)
        val switch = turn.replace("gpt-6.3-astra", "private-unknown")
        val next = count(400000, 50000)
        assertEquals(200000L, checkReading(AgentType.CODEX, turn, first, switch, duplicate).window)
        val conflict = count(350000, 180000, ""","model_context_window":1050000""")
        assertEquals(WindowSource.PUBLISHER, checkReading(AgentType.CODEX, turn, duplicate, switch, conflict).source)
        val repeated = checkReading(AgentType.CODEX, turn, first, switch, conflict)
        assertEquals(200000L, repeated.window)
        assertEquals(0.89, repeated.fraction!!, 1e-9)
        val fresh = count(400000, 50000, ""","model_context_window":1050000""")
        assertEquals(1050000L, checkReading(AgentType.CODEX, turn, first, switch, conflict, fresh).window)
        assertEquals(200000L, checkReading(AgentType.CODEX, turn, duplicate, first).window)
        assertNull(checkReading(AgentType.CODEX, turn, first, switch, next).window)
        assertEquals(50000L, checkReading(AgentType.CODEX, turn, first, switch, next, first).used)
    }

    @Test fun `Freehand 压缩后用离线表补窗口，下一次正常请求恢复实际输入量`() {
        val call = """{"ts":1,"kind":"model_call","model":"gpt-6.3-astra","input_tokens":238533}"""
        val compact = """{"ts":2,"kind":"compaction","estimated_tokens_after":15220}"""
        val next = """{"ts":3,"kind":"model_call","model":"gpt-6.3-astra","input_tokens":45322}"""
        assertEquals(ContextReading(15220, 1050000, 15220.0 / 1050000, WindowSource.PUBLISHER), checkReading(AgentType.FREEHAND, call, compact))
        assertEquals(ContextReading(45322, 1050000, 45322.0 / 1050000, WindowSource.PUBLISHER), checkReading(AgentType.FREEHAND, call, compact, next))
    }

    @Test fun `Claude Code 使用第三方模型时补窗口，未知模型仍有输入量`() {
        fun row(model: String) = """{"timestamp":"2026-12-17T00:00:00Z","type":"assistant","message":{"role":"assistant","id":"1","model":"$model","usage":{"input_tokens":105000,"output_tokens":12}}}"""
        assertEquals(ContextReading(105000, 1050000, 0.1, WindowSource.PUBLISHER), checkReading(AgentType.CLAUDE, row("gpt-6.3-astra")))
        assertEquals(ContextReading(105000, null, null), checkReading(AgentType.CLAUDE, row("private-unknown")))
    }

    @Test fun `Codex 有实际上报时覆盖标称容量`() {
        val model = """{"type":"turn_context","payload":{"model":"gpt-6.3-astra"}}"""
        fun count(extra: String) = """{"timestamp":"2026-12-17T00:00:00Z","type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"total_tokens":115800}$extra}}}"""
        assertEquals(ContextReading(115800, 1050000, 0.1, WindowSource.PUBLISHER), checkReading(AgentType.CODEX, model, count("")))
        assertEquals(ContextReading(115800, 219600, 0.5, WindowSource.REPORTED), checkReading(AgentType.CODEX, model, count(""","model_context_window":219600""")))
        val switch = """{"type":"turn_context","payload":{"model":"private-unknown"}}"""
        assertEquals(ContextReading(115800, 1050000, 0.1, WindowSource.PUBLISHER), checkReading(AgentType.CODEX, model, count(""), switch, count("")))
    }

    @Test fun `Pi 按服务商补容量，扩展上报后去掉估算值`() {
        val row = """{"timestamp":"2026-12-17T00:00:00Z","id":"a","type":"message","message":{"role":"assistant","provider":"abacus","model":"gpt-6.3-astra","usage":{"input":100000,"totalTokens":100000}}}"""
        val reading = checkReading(AgentType.PI, row)
        assertEquals(ContextReading(100000, 1000000, 0.1, WindowSource.PROVIDER, "a"), reading)
        val report = PiSessionReport(PiReportType.CONTEXT_UPDATE, "tab", "s", "/tmp", messageId = "a",
            contextPercent = 25, contextTokens = 110000, contextWindow = 440000)
        assertEquals(ContextReading(110000, 440000, 0.25, WindowSource.REPORTED, "a"), reading.withReport(report))
        assertEquals(reading, reading.withReport(report.copy(messageId = "old")))
        assertEquals(reading, reading.withReport(report.copy(messageId = null)))
        val compact = """{"type":"compaction","id":"c","tokensBefore":100000}"""
        val pending = checkReading(AgentType.PI, row, compact)
        assertNull(pending.used)
        assertNull(pending.withReport(report).fraction)
        val next = row.replace("\"a\"", "\"b\"").replace("100000", "20000")
        assertEquals(0.02, checkReading(AgentType.PI, row, compact, next).withReport(report).fraction!!, 0.00001)
    }

    @Test fun `Pi 超限时保留实际容量，百分比损坏时仍能按用量计算`() {
        val base = ContextReading(102000, 1050000, 0.097, WindowSource.PUBLISHER, "a")
        fun report(percent: String) = parsePiReport(
            """{"type":"context_update","tabId":"tab","sessionId":"s","cwd":"/tmp","messageId":"a","contextPercent":"$percent","contextTokens":"102000","contextWindow":"100000"}"""
        )!!
        assertEquals(102, report("102").contextPercent)
        val expected = ContextReading(102000, 100000, 1.02, WindowSource.REPORTED, "a")
        assertEquals(expected, base.withReport(report("102")))
        assertEquals(expected, base.withReport(report("bad")))
        assertEquals(expected, base.withReport(report("-1")))
        assertEquals(base, base.withReport(report("102").copy(messageId = "old")))
        assertEquals(1.2, contextFraction(AgentType.PI, 120000, 100000)!!, 1e-9)
    }

    private fun awaitChange(sub: WindowConfigWatch.Subscription) {
        val until = System.nanoTime() + 15_000_000_000L
        while (!sub.changed() && System.nanoTime() < until) Thread.sleep(25)
        assertTrue("配置变更未通知", sub.changed())
    }

    @Test fun `软链接配置跟随目标修改、换绑与目标重建`() {
        val home = temp.newFolder().toPath()
        val targets = Files.createDirectory(home.resolve("targets"))
        val first = Files.writeString(targets.resolve("first"), """{"model":"opus"}""")
        val second = Files.writeString(targets.resolve("second"), """{"model":"opus"}""")
        val settings = home.resolve("settings.json")
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("test.jsonl")
        Files.writeString(file, """{"type":"assistant","message":{"role":"assistant","model":"claude-opus-4-5","usage":{"input_tokens":100000}}}""")
        try {
            Files.createSymbolicLink(settings, home.relativize(first))
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException("当前系统不允许创建符号链接", e)
        }
        WindowConfigWatch().use { watch ->
            watch.Subscription().use { sub ->
                fun read(): Long? {
                    sub.beginRead()
                    return try { CacheLedgers.read(AgentType.CLAUDE, file, track = sub::track)!!.reading.window }
                    finally { sub.endRead() }
                }
                assertEquals(200000L, read())
                Files.writeString(first, """{"model":"opus[1m]"}""")
                awaitChange(sub)
                assertEquals(1000000L, read())
                Files.delete(settings)
                Files.createSymbolicLink(settings, second)
                awaitChange(sub)
                assertEquals(200000L, read())
                assertFalse(first in sub.files)
                Files.delete(second)
                awaitChange(sub)
                assertEquals(200000L, read())
                Files.writeString(second, """{"model":"opus[1m]"}""")
                awaitChange(sub)
                assertEquals(1000000L, read())
            }
        }
    }

    @Test fun `修改和删除配置后重算容量，无需新消息`() {
        val home = temp.newFolder().toPath()
        val file = Files.createDirectories(home.resolve("projects/test")).resolve("test.jsonl")
        Files.writeString(file, """{"type":"assistant","message":{"role":"assistant","model":"claude-opus-4-5","usage":{"input_tokens":100000}}}""")
        val settings = home.resolve("settings.json")
        WindowConfigWatch().use { watch ->
            watch.Subscription().use { sub ->
                fun read(): ContextReading {
                    sub.beginRead()
                    return try { CacheLedgers.read(AgentType.CLAUDE, file, track = sub::track)!!.reading }
                    finally { sub.endRead() }
                }
                assertEquals(200000L, read().window)
                Files.writeString(settings, """{"model":"opus[1m]"}""")
                awaitChange(sub)
                assertEquals(WindowSource.CONFIG, read().source)
                assertEquals(1000000L, read().window)
                Files.writeString(settings, """{"model":"opus"}""")
                awaitChange(sub)
                assertEquals(200000L, read().window)
                Files.delete(settings)
                awaitChange(sub)
                assertEquals(WindowSource.PUBLISHER, read().source)
            }
        }
    }
}
