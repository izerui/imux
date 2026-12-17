package com.github.izerui.imux.launch

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * imux_wrap.around 是注入脚本包装 freehand 函数的唯一写法，承诺「出了问题照 freehand 原样走」。这里用假函数逐条钉住每一条退路，
 * 不依赖本机装没装 freehand、装的是哪一版：只要有 python3。
 */
class FreehandWrapScriptTest {
    private val python: Path? = listOf(
        Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3"),
        Path.of("/usr/bin/python3"), Path.of("/opt/homebrew/bin/python3"), Path.of("/usr/local/bin/python3"),
    ).firstOrNull(Files::isExecutable)

    private fun run(body: String): JsonObject {
        assumeTrue("本机没有 python3，跳过", python != null)
        val code = "import json\nfrom imux_wrap import around\nfailures = []\nfailed = lambda where, error: failures.append(where)\n" +
            body.trimIndent() + "\nprint(json.dumps(out))"
        val process = ProcessBuilder(python.toString(), "-I", "-c", "import sys; sys.path.insert(0, sys.argv[1]); exec(sys.argv[2])",
            Path.of("src/main/freehand").toAbsolutePath().toString(), code).redirectErrorStream(true).start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        return JsonParser.parseString(output.trim().lines().last()).asJsonObject
    }

    @Test
    fun `装的时候要用的参数名原函数没有，当场抛出、不包`() {
        val out = run("""
            def original(env): return env
            try:
                around(original, needs=("console",), failed=failed)
                out = {"raised": False}
            except TypeError:
                out = {"raised": True}
        """)
        assertTrue(out.get("raised").asBoolean)
    }

    @Test
    fun `imux 加的部分出错：after 失败交回原函数的结果并报告`() {
        val out = run("""
            def after(result, args, ctx): raise KeyError("shape changed")
            wrapped = around(lambda x: [x], after=after, failed=failed)
            out = {"result": wrapped(1), "failures": failures}
        """)
        assertEquals("[1]", out.get("result").toString())
        assertEquals("[\"after\"]", out.get("failures").toString())
    }

    @Test
    fun `before 改参数改到一半出错：用原参数调原函数并报告`() {
        val out = run("""
            def before(args, ctx):
                args["x"] = "changed"
                raise RuntimeError("half way")
            wrapped = around(lambda x: x, before=before, failed=failed)
            out = {"result": wrapped("given"), "failures": failures}
        """)
        assertEquals("given", out.get("result").asString)
        assertEquals("[\"before\"]", out.get("failures").toString())
    }

    @Test
    fun `before 成功时改过的参数交给原函数`() {
        val out = run("""
            def before(args, ctx):
                if args["console"] is None: args["console"] = "plain"
            wrapped = around(lambda self, *, console=None: console, needs=("console",), before=before, failed=failed)
            out = {"result": wrapped("self"), "kept": wrapped("self", console="mine"), "failures": failures}
        """)
        assertEquals("没传时换成 imux 的", "plain", out.get("result").asString)
        assertEquals("传了就不动", "mine", out.get("kept").asString)
        assertEquals("[]", out.get("failures").toString())
    }

    @Test
    fun `原函数自己出错照原样抛出，收尾照跑，不算 imux 的失败`() {
        val out = run("""
            seen = []
            def original(x): raise ValueError("freehand's own")
            wrapped = around(original, after=lambda r, a, c: r, always=lambda a, c, e: seen.append(type(e).__name__), failed=failed)
            try:
                wrapped(1)
                out = {"raised": None}
            except ValueError as e:
                out = {"raised": str(e)}
            out.update({"always": seen, "failures": failures})
        """)
        assertEquals("freehand's own", out.get("raised").asString)
        assertEquals("[\"ValueError\"]", out.get("always").toString())
        assertEquals("[]", out.get("failures").toString())
    }

    @Test
    fun `收尾出错：结果照常返回并报告`() {
        val out = run("""
            def always(args, ctx, error): raise RuntimeError("cleanup")
            wrapped = around(lambda x: x * 2, always=always, failed=failed)
            out = {"result": wrapped(2), "failures": failures}
        """)
        assertEquals(4, out.get("result").asInt)
        assertEquals("[\"always\"]", out.get("failures").toString())
    }

    @Test
    fun `调用方传的参数对不上签名：原函数照常报它自己的错`() {
        val out = run("""
            wrapped = around(lambda x: x, after=lambda r, a, c: r, failed=failed)
            try:
                wrapped(1, 2)
                out = {"raised": False}
            except TypeError:
                out = {"raised": True}
        """)
        assertTrue(out.get("raised").asBoolean)
    }

    /**
     * 对着本机真实的 freehand，在注入装上之前把它的函数改成「升级后变了样」（`src/test/resources/freehand/fault_check.py`），
     * 七项（含保温）各模拟装时对不上或用时变样：原函数不被换或照原样返回、freehand 自己的错照样抛出、会话信息里标为没生效。
     */
    @Test
    fun `本机的 freehand 变了样时，每个模拟场景都退回原样`() {
        val freehand = Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3")
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(freehand))
        val process = ProcessBuilder(freehand.toString(), "-I", Path.of("src/test/resources/freehand/fault_check.py").toAbsolutePath().toString(),
            Path.of("src/main/freehand").toAbsolutePath().toString(), freehand.toString()).redirectErrorStream(true).start()
        assertTrue(process.waitFor(300, TimeUnit.SECONDS))
        val lines = process.inputStream.bufferedReader().readLines().filter { it.startsWith("通过 ") || it.startsWith("失败 ") }
        assertEquals("11 个场景都跑到了：$lines", 11, lines.size)
        listOf("提示语", "显示模式", "工具服务", "环境变量", "全局技能", "工具列表", "保温").forEach { step ->
            assertTrue("$step 至少有一个场景", lines.any { it.substringAfter(' ').startsWith(step) })
        }
        lines.forEach { assertTrue(it, it.startsWith("通过 ")) }
    }

    @Test
    fun `原函数新加的参数不经 imux 改动照样传到`() {
        val out = run("""
            def original(cwd, project=True, *, extra=None): return [cwd, extra]
            wrapped = around(original, after=lambda r, a, c: ["first"] + r, failed=failed)
            out = {"result": wrapped("/x", extra="added"), "failures": failures}
        """)
        assertEquals("[\"first\",\"/x\",\"added\"]", out.get("result").toString())
    }
}
