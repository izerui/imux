package com.github.izerui.imux.keepalive

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 随插件打包的 Claude Code 保温 mod（`src/main/claude-mods/imux-cache-keepalive`）的结构约束：通道、提示原文、打包。
 * 行为（报什么、什么时候问、什么时候续）由 [KeepaliveModBehaviorTest] 在 Node 里跑真实代码验证。
 */
class KeepaliveModSourceTest {
    private val mod = SourceCode("$MOD/hooks/register.ts")

    private fun occurrences(text: String, needle: String) = Regex(Regex.escape(needle)).findAll(text).count()

    @Test
    fun `回给 imux 的请求带上 imux 会话入口要求的 Accept`() {
        val post = mod.bodyAfter("async function post(\$, event)", '{')
        assertTrue("会话入口要求同时接受 application/json 与 text/event-stream，否则回 406", "Accept: \"application/json, text/event-stream\"" in post)
    }

    @Test
    fun `mod 只在 imux 说续时发保温请求`() {
        assertEquals("全文只有一处保温请求", 1, occurrences(mod.normalized, "\$.model.fork("))
        val ask = mod.bodyAfter("async function ask(\$)", '{')
        val fork = ask.indexOf("\$.model.fork(")
        assertTrue("保温请求在问询里", fork >= 0)
        assertTrue(
            "先看回复说不说续、模型有没有在生成",
            ask.indexOf("if (!reply || !reply.warm || inflight.size > 0 || !current) return arm(\$, reply);") in 0 until fork,
        )
    }

    @Test
    fun `mod 只在 imux 说可以时续子代理`() {
        assertEquals("全文只有一处子代理的保温请求", 1, occurrences(mod.normalized, "\$.model.complete("))
        val warm = mod.bodyAfter("async function warmAgent(\$, id, agent)", '{')
        assertTrue("先看回复可不可以", warm.indexOf("if (!reply?.agents) return") in 0 until warm.indexOf("\$.model.complete("))
    }

    @Test
    fun `mod 只通过 imux 会话地址和令牌通信`() {
        assertEquals("全文只有一处 HTTP 调用", 1, occurrences(mod.normalized, "\$.http.fetch("))
        val post = mod.bodyAfter("async function post(\$, event)", '{')
        assertTrue("HTTP 调用在 post 里", "\$.http.fetch(" in post)
        assertTrue("地址取自 IMUX_SESSION_URL", "\$.env.get(\"IMUX_SESSION_URL\")" in post)
        assertTrue("令牌取自 IMUX_SESSION_TOKEN", "\$.env.get(\"IMUX_SESSION_TOKEN\")" in post)
        assertFalse("不用 MCP", "\$.mcp.call(" in mod.normalized)
    }

    @Test
    fun `mod 不往会话记录写东西`() {
        assertFalse("session.append" in mod.normalized)
    }

    @Test
    fun `保温提示是固定原文`() {
        assertTrue(PROMPT in mod.source)
    }

    @Test
    fun `打包脚本把 mod 目录复制进插件，不带生成的类型文件`() {
        val gradle = SourceCode("build.gradle.kts")
        assertTrue(
            "PrepareSandbox 复制 claude-mods 并排除 Claude Code 生成的类型目录",
            gradle.compact(gradle.normalized).contains(
                gradle.compact("""from("src/main/claude-mods") { into("${'$'}{project.name}/claude-mods"); exclude("**/.claude-plugin/types/**") }"""),
            ),
        )
    }

    private companion object {
        const val MOD = "src/main/claude-mods/imux-cache-keepalive"
        const val PROMPT =
            "[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. You have no tools here: do not call any and do not think it over; reply right away with the single word ok."
    }
}
