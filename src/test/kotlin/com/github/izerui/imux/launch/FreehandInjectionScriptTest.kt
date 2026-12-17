package com.github.izerui.imux.launch

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * 注入脚本依赖 freehand 的内部写法（被包装的几个函数），freehand 升级可能让它失效。本机装了 freehand（uv 的默认位置）时，
 * 用它自己的 Python 实际加载一遍：四项都要生效、服务列表补进来、命令过滤放行 imux 的变量、只给注入用的变量被拿掉。
 * 没装就跳过——这条测的是「和本机这份 freehand 对不对得上」。不启动 freehand、不调模型。
 */
class FreehandInjectionScriptTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val python: Path =
        Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3")

    @Test
    fun `本机的 freehand 加载注入脚本后四项都生效`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val status = tmp.newFolder("status").toPath()
        val probe = """
            import json, os
            from freehand import mcp, session
            from freehand.runtime import shellenv
            print(json.dumps({
                "servers": sorted(mcp.servers({"mcp_servers": {"mine": {"url": "http://x"}}})),
                "own": session.own_command(),
                "kept": sorted(k for k in shellenv.filter_env(dict(os.environ), {"inherit": "core"}) if k.startswith("IMUX_TEST")),
                "promptLeft": "IMUX_FREEHAND_PROMPT" in os.environ,
            }))
        """.trimIndent()
        val process = ProcessBuilder(python.toString(), "-c", probe).apply {
            environment().apply {
                put("PYTHONPATH", Path.of("src/main/freehand").toAbsolutePath().toString())
                put("IMUX_TAB", "imux-test")
                put("IMUX_FREEHAND_STATUS_DIR", status.toString())
                put("IMUX_FREEHAND_PROMPT", "提示语")
                put("IMUX_FREEHAND_MCP", """{"imux_session": {"url": "http://127.0.0.1:1/mcp"}}""")
                put("IMUX_TEST_TOKEN", "secret")
            }
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        val result = JsonParser.parseString(output.trim().lines().last()).asJsonObject

        val written = JsonParser.parseString(Files.readString(status.resolve("imux-test.json"))).asJsonObject
        listOf("prompt", "plain", "mcp", "env").forEach { step ->
            assertTrue("$step 生效", written.get(step)?.asBoolean == true)
        }
        assertEquals(listOf("imux_session", "mine"), result.getAsJsonArray("servers").map { it.asString })
        assertTrue("调工具的命令带着注入目录", result.get("own").asString.startsWith("env PYTHONPATH="))
        assertEquals("用户设成只留基本变量时 imux 的变量照样放行", listOf("IMUX_TEST_TOKEN"), result.getAsJsonArray("kept").map { it.asString })
        assertTrue("提示语读完就从环境里拿掉", !result.get("promptLeft").asBoolean)
        assertTrue("不碰它的上下文压缩", !written.has("compaction"))
    }
}
