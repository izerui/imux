package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 保温的随机模拟：两头都用真代码，中间的网络故意不可靠，让电脑去撞各种先后组合。
 *
 * - imux 这头：本地起一个小服务，把续问器的报告交给真的 [CacheKeepaliveService]（规则就是 KeepaliveRules.kt），
 *   也接模拟的用户操作（在按钮上选时长、点关）和设置改动（默认时长、起步值），能问按钮现在显示什么。
 * - 续问器这头：Claude Code 的保温 mod 在 Node 里用假的 Claude Code 跑（`src/test/resources/keepalive-fuzz/claude-fuzz.mjs`），
 *   Freehand 的续问器在 Python 里跑（`freehand-fuzz.py`），报告经真的 HTTP 发到上面的服务。
 * - 模拟器随机走：发请求、做完、一轮结束、打断、清空换会话、压缩、换模型、子代理、用户选时长与点关、改设置、时间流逝；
 *   网络随机丢报告、服务处理了却丢回复、扣住一阵再乱序送到。它另记一份「实情」（缓存实际几点最后被用到、该保温到几点），
 *   每次真的续缓存时检查几条硬性条件（不在生成时续、不续已作废的缓存、用户关了不续、过了截止不续、不到起步值不续、
 *   不续已经过期的缓存）；网络正常、只偶尔丢一份报告的那几轮另外检查「该保温时缓存不会真的过期」「按钮显示的开关和截止与实情一致」。
 *
 * 违反时打印种子和最后几步，照着把那段操作写成普通用例。本机没有 node / python3 时跳过对应的一边。
 */
class KeepaliveFuzzTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `Claude Code 的保温 mod：网络正常时随机走，不违反硬性条件，该保温时缓存不过期，按钮与实情一致`() =
        claude(mode = "calm", seeds = 60, steps = 400)

    @Test
    fun `Claude Code 的保温 mod：偶尔丢一份报告时随机走，不违反硬性条件，该保温时缓存不过期，按钮很快与实情一致`() =
        claude(mode = "lossy", seeds = 60, steps = 400)

    @Test
    fun `Claude Code 的保温 mod：网络丢报告、丢回复、乱序时随机走，不违反硬性条件`() =
        claude(mode = "faulty", seeds = 60, steps = 400)

    @Test
    fun `Freehand 的续问器：网络正常时随机走，不违反硬性条件，该保温时缓存不过期，按钮与实情一致`() =
        freehand(mode = "calm", seeds = 30, steps = 300)

    @Test
    fun `Freehand 的续问器：偶尔丢一份报告时随机走，不违反硬性条件，该保温时缓存不过期，按钮很快与实情一致`() =
        freehand(mode = "lossy", seeds = 30, steps = 300)

    @Test
    fun `Freehand 的续问器：网络丢报告、丢回复、乱序、后台线程排队时随机走，不违反硬性条件`() =
        freehand(mode = "faulty", seeds = 40, steps = 300)

    private fun claude(mode: String, seeds: Int, steps: Int) {
        val node = listOf("/opt/homebrew/bin/node", "node").firstOrNull { runs(it, "--version") }
        assumeTrue("本机没有 node，跳过", node != null)
        val dir = tmp.newFolder()
        File(MOD, "hooks/decide.js").copyTo(File(dir, "decide.js"))
        File(MOD, "hooks/register.ts").copyTo(File(dir, "register.mjs"))
        File(FUZZ, "claude-fuzz.mjs").copyTo(File(dir, "fuzz.mjs"))
        // Claude 另有弹出确认、作答（Freehand 一轮中途不问人）
        verdict(simulate(listOf(node!!, File(dir, "fuzz.mjs").absolutePath), mode, seeds, steps), extra = listOf("ask", "answer"))
    }

    private fun freehand(mode: String, seeds: Int, steps: Int) {
        val python = listOf(
            File(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3").absolutePath, "python3",
        ).firstOrNull { runs(it, "--version") }
        assumeTrue("本机没有 Python，跳过", python != null)
        verdict(
            simulate(listOf(python!!, File(FUZZ, "freehand-fuzz.py").absolutePath), mode, seeds, steps) {
                environment()["PYTHONPATH"] = File("src/main/freehand").absolutePath
            },
        )
    }

    /** 模拟器最后一行打印的总结：违反了哪些条件，以及各种情形撞到了多少次（撞得太少说明模拟器自己没走到）。 */
    private fun verdict(summary: JsonObject, extra: List<String> = emptyList()) {
        val violations = summary.getAsJsonArray("violations")
        assertEquals("违反硬性条件：\n" + violations.joinToString("\n\n") { it.asString }, 0, violations.size())
        val seen = summary.getAsJsonObject("seen")
        for (case in listOf("fork", "turnEnd", "sessionEnd", "compact", "enable", "disable") + extra) {
            assertTrue("模拟器没走到「$case」：${seen}", (seen.get(case)?.asInt ?: 0) > 0)
        }
    }

    private fun simulate(command: List<String>, mode: String, seeds: Int, steps: Int, setup: ProcessBuilder.() -> Unit = {}): JsonObject =
        FuzzImux().use { imux ->
            val process = ProcessBuilder(command).apply {
                environment().putAll(
                    mapOf("FUZZ_PORT" to imux.port.toString(), "FUZZ_MODE" to mode, "FUZZ_SEEDS" to "$seeds", "FUZZ_STEPS" to "$steps"),
                )
                redirectErrorStream(true)
                setup()
            }.start()
            val output = StringBuilder()
            val reader = thread(name = "keepalive-fuzz-output", isDaemon = true) {
                process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
            }
            val finished = process.waitFor(300, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(2_000)
            val text = output.toString().trim()
            assertTrue("模拟器没有在 300 秒内结束：${text.takeLast(3000)}", finished)
            assertEquals("模拟器退出码非 0：${text.takeLast(3000)}", 0, process.exitValue())
            JsonParser.parseString(text.lines().last()).asJsonObject
        }

    private fun runs(exe: String, vararg args: String): Boolean =
        runCatching { ProcessBuilder(exe, *args).start().waitFor(10, TimeUnit.SECONDS) }.getOrDefault(false)

    /**
     * 模拟的 imux：真的 [CacheKeepaliveService]，时间由模拟器给（报告带 `X-Now`），档位固定 5 分钟（真 imux 从会话记录读，这里没有记录）。
     * `/mcp` 收续问器的报告；`/control` 收模拟器的指令：登记标签、用户选时长与点关、改设置、问按钮显示什么。
     */
    private class FuzzImux : AutoCloseable {
        @Volatile private var auto: Duration? = Duration.ofMinutes(30)
        @Volatile private var minTokens: Long = 0
        private val service = CacheKeepaliveService({ minTokens }) { auto }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port: Int get() = server.address.port

        init {
            service.setIdleCompaction(AgentType.CLAUDE, false)
            service.setIdleCompaction(AgentType.FREEHAND, false)
            server.createContext("/mcp") { exchange -> answer(exchange) { mcp(it, exchange) } }
            server.createContext("/control") { exchange -> answer(exchange) { control(it) } }
            server.start()
        }

        private fun mcp(body: JsonObject, exchange: HttpExchange): JsonObject {
            val now = Instant.ofEpochMilli(exchange.requestHeaders.getFirst("X-Now").toLong())
            val tab = exchange.requestHeaders.getFirst("X-Tab")
            val event = body.getAsJsonObject("imux_keepalive")
            val bare = parseKeepaliveReport(event, null) ?: return idleKeepaliveReply()
            val report = bare.copy(tier = KeepaliveTier.FIVE_MINUTES.takeIf { bare.lastAt != null })
            return service.onMod(tab, report, now).toJson(report.seq)
        }

        private fun control(body: JsonObject): JsonObject {
            val tab = body.get("tab")?.asString ?: ""
            val now = body.get("now")?.asLong?.let(Instant::ofEpochMilli) ?: Instant.EPOCH
            val result = JsonObject()
            when (body.get("op").asString) {
                "launch" -> service.launched(tab, AgentType.valueOf(body.get("agent").asString), null, now)
                "enable" -> service.enable(tab, Duration.ofMinutes(body.get("minutes").asLong), running = true, now = now)
                "disable" -> service.disable(tab, now)
                "settings" -> {
                    auto = body.get("auto")?.takeIf { !it.isJsonNull }?.asLong?.let(Duration::ofMinutes)
                    minTokens = body.get("minTokens").asLong
                }
                "view" -> when (val view = service.view(tab, running = true, now = now)) {
                    is KeepaliveView.On -> {
                        result.addProperty("kind", "On")
                        result.addProperty("until", view.until.toEpochMilli())
                    }
                    is KeepaliveView.Off -> {
                        result.addProperty("kind", "Off")
                        result.addProperty("stop", view.stopReason)
                    }
                    is KeepaliveView.Blocked -> result.addProperty("kind", "Blocked")
                }
            }
            return result
        }

        private fun answer(exchange: HttpExchange, handle: (JsonObject) -> JsonObject) {
            val reply = runCatching {
                handle(JsonParser.parseString(exchange.requestBody.bufferedReader().readText()).asJsonObject)
            }.getOrElse { JsonObject().apply { addProperty("error", it.toString()) } }
            val bytes = reply.toString().toByteArray()
            exchange.sendResponseHeaders(if (reply.has("error")) 500 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        override fun close() = server.stop(0)
    }

    private companion object {
        const val MOD = "src/main/claude-mods/imux-cache-keepalive"
        const val FUZZ = "src/test/resources/keepalive-fuzz"
    }
}
