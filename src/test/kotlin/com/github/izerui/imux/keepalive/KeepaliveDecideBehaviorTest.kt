package com.github.izerui.imux.keepalive

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** 在 Node 里加载保温 mod 的 `decide.js`：前缀大小、续的结果、imux 回复的解析。 */
class KeepaliveDecideBehaviorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `前缀是未缓存输入、读缓存、写缓存之和，不算输出；没有用量时为 0`() {
        assertEquals("1110", run("""report(promptTokensOf({ input_tokens: 10, output_tokens: 5000, cache_read_input_tokens: 1000, cache_creation_input_tokens: 100 }))"""))
        assertEquals("0", run("""report(promptTokensOf(undefined))"""))
    }

    @Test
    fun `续的结果按读到的缓存判断：请求没做完算失败，读到的缓存够一半算续上，不够算缓存已丢失`() {
        assertEquals("\"failed\"", run("""report(outcomeOf({ cacheRead: 1000, promptTokens: 1000, responded: false }))"""))
        assertEquals("\"warmed\"", run("""report(outcomeOf({ cacheRead: 500, promptTokens: 1000, responded: true }))"""))
        assertEquals("\"lost\"", run("""report(outcomeOf({ cacheRead: 499, promptTokens: 1000, responded: true }))"""))
    }

    @Test
    fun `imux 的回复：编号、时刻和续不续照读，没有时刻、没有编号为 null`() {
        assertEquals("""{"seq":3,"wakeAt":5,"warm":false,"compact":false,"agents":false}""", run("""report(parseReply('{"seq":3,"wakeAt":5,"warm":false}'))"""))
        assertEquals("""{"seq":null,"wakeAt":null,"warm":true,"compact":false,"agents":false}""", run("""report(parseReply('{"wakeAt":null,"warm":true}'))"""))
    }

    @Test
    fun `imux 的回复：说续又说压缩才压缩；不续时说压缩、压缩不是 true 都按不压缩`() {
        assertEquals("""{"seq":4,"wakeAt":null,"warm":true,"compact":true,"agents":false}""", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":true,"compact":true}'))"""))
        assertEquals("""{"seq":4,"wakeAt":null,"warm":false,"compact":false,"agents":false}""", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":false,"compact":true}'))"""))
        assertEquals("""{"seq":4,"wakeAt":null,"warm":true,"compact":false,"agents":false}""", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":true,"compact":"yes"}'))"""))
    }

    @Test
    fun `imux 的回复：明说可以才可以续子代理`() {
        assertEquals("true", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":false,"agents":true}').agents)"""))
        assertEquals("false", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":true,"agents":"yes"}').agents)"""))
        assertEquals("false", run("""report(parseReply('{"seq":4,"wakeAt":null,"warm":true}').agents)"""))
    }

    @Test
    fun `imux 的回复读不到、不是 JSON、时刻不是数字时作废`() {
        assertEquals("null", run("""report(parseReply(null))"""))
        assertEquals("null", run("""report(parseReply("{"))"""))
        assertEquals("null", run("""report(parseReply('"x"'))"""))
        assertEquals("null", run("""report(parseReply('{"wakeAt":"soon","warm":false}'))"""))
    }

    private fun run(body: String): String {
        val module = tmp.newFile("decide.mjs").apply { writeText(File(DECIDE).readText()) }
        val harness = tmp.newFile("run.mjs").apply {
            writeText(
                "import { parseReply, outcomeOf, promptTokensOf } from ${jsString(module.toURI().toString())};\n" +
                    "const report = (value) => console.log(JSON.stringify(value));\n" + body + "\n",
            )
        }
        val process = ProcessBuilder(node(), harness.absolutePath).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "keepalive-decide-test-output", isDaemon = true) {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
        }
        val finished = process.waitFor(10, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        val text = output.toString().trim()
        assertEquals("node 没有在 10 秒内结束：$text", true, finished)
        assertEquals("node 退出码非 0：$text", 0, process.exitValue())
        tmp.root.listFiles()?.forEach { it.delete() }
        return text
    }

    private fun node(): String = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"

    private fun jsString(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private companion object {
        const val DECIDE = "src/main/claude-mods/imux-cache-keepalive/hooks/decide.js"
    }
}
