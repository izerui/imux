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
 * 用它自己的 Python 实际加载一遍：六项都要生效、服务列表补进来、命令过滤放行 imux 的变量、只给注入用的变量被拿掉。
 * 没装就跳过——这条测的是「和本机这份 freehand 对不对得上」。不启动 freehand、不调模型。
 */
class FreehandInjectionScriptTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val python: Path =
        Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3")

    @Test
    fun `隐藏时提问仍能作答，中断等待后下一轮不再提示等待回答`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val probe = """
            import io, time, threading
            from freehand import ui, questions
            from freehand.runtime.agent import Cancelled
            from types import SimpleNamespace
            c = ui.Console(file=io.StringIO(), width=78)
            r = ui.Renderer(c, live=True)
            screen = SimpleNamespace(renderer=r, c=c, turn_t0=time.time(), stopping=False, prompt=None, queued=[])
            def activity():
                return "".join(text for style, text in ui.Interactive.activity(screen))
            args = {"wait":True, "questions":[{"title":"Save?"}]}
            event = {"name":"request_user_input", "args":args}
            pending = questions.Questions(threading.RLock(), lambda: None, lambda text: None)
            r("tool_start", event)
            waiting = activity()
            assert "Waiting for your answer" in waiting, waiting
            def answer():
                for item in pending.snapshot():
                    pending.answer(item["id"], ["Later"])
            result = pending(args, answer)
            r("tool_end", dict(event, result=result))
            assert "Save?" in c.file.getvalue() and "Later" in c.file.getvalue()
            r("tool_start", event)
            def cancel():
                if pending.snapshot():
                    pending.clear()
                    raise Cancelled()
            try:
                pending(args, cancel)
                raise AssertionError("expected cancellation")
            except Cancelled:
                r.interrupted()
            r.user("continue")
            r("model_call", {})
            assert "Waiting for your answer" not in activity(), activity()
        """.trimIndent()
        runToolDisplayProbe(probe, hide = true)
        runToolDisplayProbe(probe, hide = false)
    }

    @Test
    fun `Freehand 交互界面各自保留当前命令和最近输出，非交互输出照常显示`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        runToolDisplayProbe("""
            import io
            from freehand import ui
            def view(live):
                return ui.Renderer(ui.Console(file=io.StringIO(), width=80), live=live, draw_spinner=False)
            first, second, background = view(True), view(True), view(False)
            a = {"name":"bash", "args":{"command":"first"}}
            b = {"name":"bash", "args":{"command":"second"}}
            first("tool_start", a)
            second("tool_start", b)
            assert first.doing() == "first"
            assert second.doing() == "second"
            first("tool_end", dict(a, result="answer 1\n[exit 0, 0.1s]"))
            assert second.doing() == "second"
            second("tool_end", dict(b, result="answer 2\n[exit 0, 0.1s]"))
            assert first.c.file.getvalue() == ""
            assert second.c.file.getvalue() == ""
            first.expand_last()
            second.expand_last()
            assert "answer 1" in first.c.file.getvalue() and "answer 2" not in first.c.file.getvalue()
            assert "answer 2" in second.c.file.getvalue() and "answer 1" not in second.c.file.getvalue()
            background("tool_start", a)
            background("tool_end", dict(a, result="ordinary output\n[exit 0, 0.1s]"))
            assert "ordinary output" in background.c.file.getvalue()
        """.trimIndent(), hide = true)
    }

    @Test
    fun `Freehand 渲染接口变更后不装半套隐藏，仍能看原生命令摘要`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        runToolDisplayProbe("""
            import io, sitecustomize
            from freehand import ui
            def summary(r):
                r.tool_start("bash", {"command":"echo native"})
                r.tool_end("bash", {"command":"echo native"}, "native\n[exit 0, 0.1s]")
                r.end_group()
                return r.c.file.getvalue()
            native = ui.Renderer.__new__(ui.Renderer)
            ui.Renderer.__init__.__wrapped__(native, ui.Console(file=io.StringIO(), width=80), live=True)
            expected = summary(native)
            assert expected.strip()
            ui.Renderer.replay = lambda self, changed: None
            c = ui.Console(file=io.StringIO(), width=80)
            r = ui.Renderer(c, live=True)
            assert summary(r) == expected, c.file.getvalue()
            assert sitecustomize._STATUS["display"] is False
        """.trimIndent(), hide = true)
    }

    @Test
    fun `Freehand 折叠和隐藏只强调状态及退出码，命令和耗时用次要色`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val probe = """
            import io, time
            from types import SimpleNamespace
            from freehand import ui
            c = ui.Console(file=io.StringIO(), width=100)
            r = ui.Renderer(c, live=True, draw_spinner=False)
            screen = SimpleNamespace(renderer=r, c=c, turn_t0=time.time(), stopping=False, prompt=None, queued=[])
            args = {"command":"echo ✓"}
            r.tool_start("bash", args)
            running = ui.Interactive.activity(screen)
            assert running[0][0] == "class:dim" and ("class:dim", "…") in running, running
            r.tool_end("bash", args, "detail\n[exit 1, 0.1s]")
        """.trimIndent()
        runToolDisplayProbe(probe + "\n" + """
            fragments = ui.Interactive.activity(screen)
            assert fragments[0][0] == "class:err", fragments
            assert ("class:dim", "echo ✓  ") in fragments, fragments
            assert ("class:err", "✗ exit 1") in fragments, fragments
            assert ("class:dim", " · 100ms") in fragments, fragments
            r.tool_start("bash", args)
            r.tool_end("bash", args, "[exit 0, 0.2s]")
            assert ("class:ok", "✓") in ui.Interactive.activity(screen)
        """.trimIndent(), hide = true)
        runToolDisplayProbe(probe + "\n" + """
            r.tool_start("bash", args)
            r.tool_end("bash", args, "[exit 0, 0.2s]")
            block = r.group_text(r.group)
            spans = [(s.style, block.plain[s.start:s.end]) for s in block.spans]
            assert ("dim", "echo ✓  ") in spans, spans
            assert ("err", "✗ exit 1") in spans, spans
            assert ("dim", " · 100ms") in spans, spans
            assert ("ok", "✓") in spans, spans
            assert ("dim", "└ ") in spans, spans
        """.trimIndent(), hide = false, fold = true)
    }

    @Test
    fun `Freehand 隐藏活动行和折叠首行保留命令及退出码`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val probe = """
            import io
            from freehand import ui
            r = ui.Renderer(ui.Console(file=io.StringIO(), width=100), live=True, draw_spinner=False)
            args = {"command":"echo 'a  b'", "description":"  "}
            r.tool_start("bash", args)
            r.tool_end("bash", args, "detail\n[exit 1, 0.1s]")
        """.trimIndent()
        val expected = "echo 'a  b'  ✗ exit 1 · 100ms"
        runToolDisplayProbe("$probe\nassert r.doing() == \"$expected\", r.doing()", hide = true)
        runToolDisplayProbe("$probe\nassert r.group_text(r.group).plain == \"• $expected\"", hide = false, fold = true)
    }

    @Test
    fun `隐藏时命令在活动行替换，失败不留输出，手动展开仍能查看`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val probe = """
            import io, time, os
            from freehand import ui
            from types import SimpleNamespace
            c = ui.Console(file=io.StringIO(), width=78)
            r = ui.Renderer(c, live=True)
            screen = SimpleNamespace(renderer=r, c=c, turn_t0=time.time(), stopping=False, prompt=None, queued=[])
            def activity():
                return "".join(text for style, text in ui.Interactive.activity(screen))
            assert "IMUX_FREEHAND_TOOL_DISPLAY" not in os.environ
            a = {"command":"echo first"}
            r.tool_start("bash", a)
            assert "echo first" in activity() and "\n" not in activity()
            r.tool_end("bash", a, "first\n[exit 0, 0.1s]")
            r("model_call", {})
            assert "echo first  ✓ 100ms" in activity(), activity()
            b = {"command":"exit 1", "description":"second"}
            r.tool_start("bash", b)
            assert "second" in activity() and "first" not in activity()
            screen.queued.append("next question")
            assert "next question" in activity()
            r.tool_end("bash", b, "failure detail\n[exit 1, 0.1s]")
            r.end_group()
            assert "second  ✗ exit 1 · 100ms" in activity(), activity()
            assert c.file.getvalue() == ""
            r("stream", {"event":"response.output_text.delta", "data":{"delta":""}})
            assert "second  ✗ exit 1 · 100ms" in activity(), activity()
            r("stream", {"event":"response.output_text.delta", "data":{"delta":"reply"}})
            assert "second" not in activity(), activity()
            r.close_turn(ui.Text("Done"))
            assert "second" not in activity(), activity()
            r.expand_last()
            assert "failure detail" in c.file.getvalue()
            c.width = 42
            long = {"command":"读" * 80}
            r.tool_start("bash", long)
            r.tool_end("bash", long, "ok\n[exit 0, 0.1s]")
            assert "读…  ✓ 100ms" in activity(), activity()
            c.width = 78
            assert r.doing().count("读") > 10 and r.doing().endswith("✓ 100ms")
            r.close_turn(ui.Text("Done"))
            c.file.seek(0)
            c.file.truncate()
            r.replay({"kind":"bash", "args":{"_truncated":"long command"}})
            r.replay({"kind":"bash", "args":{"command":"echo history"}, "result":{"exit_code":0}})
            r.end_group()
            assert "echo history" not in activity()
            assert c.file.getvalue() == ""
            r.expand_last()
            assert "echo history" in c.file.getvalue()
            r.replay({"kind":"assistant", "text":"final answer"})
            assert "final answer" in c.file.getvalue()
            screen.queued.clear()
            r("tool_start", {"name":"bash", "args":{"command":"sleep 999"}})
            assert "sleep 999" in activity()
            r.interrupted()
            r.user("continue")
            r("model_call", {})
            assert "sleep 999" not in activity(), activity()
            r("tool_start", {"name":"bash", "args":{"command":"echo resumed"}})
            assert "echo resumed" in activity()
        """.trimIndent()
        runToolDisplayProbe(probe, hide = true)
    }

    @Test
    fun `折叠时新命令与历史命令用相同摘要，展开可读失败输出`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        runToolDisplayProbe("""
            import io
            from freehand import ui
            def folded(replay):
                c = ui.Console(file=io.StringIO(), width=52)
                r = ui.Renderer(c, live=True, draw_spinner=False)
                for name, code, took in [("first",0,0.3),("second",1,65.1)]:
                    args = {"command":name}
                    if replay:
                        r.replay({"kind":"bash","args":args,"result":{"exit_code":code,"duration_s":took}})
                    else:
                        r.tool_start("bash", args)
                        assert r.doing() == name and r.tool is None, r.doing()
                        r.tool_end("bash", args, f"detail\n[exit {code}, {took}s]")
                compact = r.group_text(r.group).plain
                if not replay:
                    r.expanded = True
                    assert "detail" in r.group_text(r.group).plain
                return compact
            expected = "• first  ✓ 300ms\n└ second  ✗ exit 1 · 1m 5s"
            assert folded(False) == expected, folded(False)
            assert folded(True) == expected, folded(True)
        """.trimIndent(), hide = false, fold = true)
    }

    @Test
    fun `历史命令缺少用时不补零，实际为零和超时显示记录值`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        runToolDisplayProbe("""
            import io
            from freehand import ui
            def replay(result):
                c = ui.Console(file=io.StringIO(), width=65)
                r = ui.Renderer(c, live=True, draw_spinner=False)
                r.replay({"kind":"bash","args":{"command":"job"},"result":result})
                r.end_group()
                return c.file.getvalue().strip()
            assert replay({"exit_code":0}) == "• job  ✓"
            assert replay({"exit_code":1}) == "• job  ✗ exit 1"
            assert replay({"exit_code":0,"duration_s":0}) == "• job  ✓ 0ms"
            assert replay({"killed":True,"duration_s":60}) == "• job  ✗ 超时 · 1m 0s"
            assert replay({"killed":True}) == "• job  ✗ 超时"
        """.trimIndent(), hide = false, fold = true)
    }

    @Test
    fun `隐藏行保留现场命令的超时原因和秒数`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        runToolDisplayProbe("""
            import io
            from freehand import ui
            r = ui.Renderer(ui.Console(file=io.StringIO(), width=65), live=True, draw_spinner=False)
            args = {"command":"job"}
            r.tool_start("bash", args)
            r.tool_end("bash", args, "output\n[killed after 12s timeout]")
            assert r.doing() == "job  ✗ 超时 · 12s", r.doing()
        """.trimIndent(), hide = true)
    }

    private fun runToolDisplayProbe(probe: String, hide: Boolean, fold: Boolean = false) {
        val process = ProcessBuilder(python.toString(), "-c", probe).apply {
            environment()["PYTHONPATH"] = Path.of("src/main/freehand").toAbsolutePath().toString()
            environment()["IMUX_TOOL_FOLD_TEXTS"] = """{"timeout":"超时"}"""
            if (hide) environment()["IMUX_FREEHAND_TOOL_DISPLAY"] = "hide"
            else if (fold) environment()["IMUX_FREEHAND_TOOL_DISPLAY"] = "fold"
            else environment().remove("IMUX_FREEHAND_TOOL_DISPLAY")
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("hide=$hide ${process.inputStream.bufferedReader().readText()}", 0, process.exitValue())
    }

    @Test
    fun `本机的 freehand 加载注入脚本后六项都生效`() {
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
                "statusDirLeft": "IMUX_FREEHAND_STATUS_DIR" in os.environ,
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
        listOf("prompt", "plain", "mcp", "env", "tools", "skills").forEach { step ->
            assertTrue("$step 生效", written.get(step)?.asBoolean == true)
        }
        assertEquals(listOf("imux_session", "mine"), result.getAsJsonArray("servers").map { it.asString })
        assertTrue("调工具的命令带着注入目录", result.get("own").asString.startsWith("env PYTHONPATH="))
        assertEquals("用户设成只留基本变量时 imux 的变量照样放行", listOf("IMUX_TEST_TOKEN"), result.getAsJsonArray("kept").map { it.asString })
        assertTrue("提示语读完就从环境里拿掉", !result.get("promptLeft").asBoolean)
        assertTrue("状态目录读完就拿掉，子进程写不了", !result.get("statusDirLeft").asBoolean)
        assertTrue("不碰它的上下文压缩", !written.has("compaction"))
    }


    /**
     * freehand 升级改了 skill_dirs 的参数或返回值时：参数原样转交给原函数，返回值补不进去就原样退回，找技能本身不出错。
     * 用假的 session 模块，不依赖本机 freehand 的版本。
     */
    @Test
    fun `freehand 改了找技能函数的参数或返回值时，原样转交并退回原结果`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val probe = """
            import json, types
            import sitecustomize as s
            changed = types.SimpleNamespace(skill_dirs=lambda cwd, project=True, *, extra=None: ["own", extra])
            s._wrap_skill_dirs(changed)
            roots = {"own": "freehand", "local": "project"}
            native = types.SimpleNamespace(skill_dirs=lambda cwd: roots)
            s._wrap_skill_dirs(native)
            odd = object()
            weird = types.SimpleNamespace(skill_dirs=lambda cwd: odd)
            s._wrap_skill_dirs(weird)
            print(json.dumps({
                "newKeyword": [str(d) for d in changed.skill_dirs("/x", extra="added")],
                "sources": list(native.skill_dirs("/x").items()),
                "oddKept": weird.skill_dirs("/x") is odd,
            }))
        """.trimIndent()
        val process = ProcessBuilder(python.toString(), "-c", probe).apply {
            environment()["PYTHONPATH"] = Path.of("src/main/freehand").toAbsolutePath().toString()
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        val result = JsonParser.parseString(output.trim().lines().last()).asJsonObject
        val dirs = result.getAsJsonArray("newKeyword").map { it.asString }
        assertEquals("新加的参数照样传到原函数，全局技能仍补在最前", listOf("own", "added"), dirs.drop(1))
        assertTrue("全局技能补在最前", dirs.first().endsWith(".agents/skills"))
        assertEquals("保留新版来源、目录顺序和隔离范围", """[["own","freehand"],["local","project"]]""", result.get("sources").toString())
        assertTrue("返回值补不进去时原样退回", result.get("oddKept").asBoolean)
    }

    @Test
    fun `家目录的 agents 技能进技能清单，工程里的同名技能照旧优先`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val home = tmp.newFolder("home").toPath()
        val project = tmp.newFolder("project").toPath()
        fun skill(root: Path, name: String, description: String) {
            val dir = Files.createDirectories(root.resolve(name))
            Files.writeString(dir.resolve("SKILL.md"), "---\nname: $name\ndescription: $description\n---\n")
        }
        skill(home.resolve(".agents/skills"), "global-only", "from home")
        skill(home.resolve(".agents/skills"), "shared", "from home")
        skill(project.resolve(".agents/skills"), "shared", "from project")
        val status = tmp.newFolder("status").toPath()
        val probe = """
            import json
            from pathlib import Path
            from freehand import session
            from freehand.runtime import auth
            cwd = Path(${'"'}${project}${'"'})
            context = session.context_block(cwd, project=True)
            print(json.dumps({
                "context": "global-only: from home" in context and "shared: from project" in context,
                "skills": {s["name"]: s["description"] for s in session.skills(cwd, True)},
                "dirs": [str(d) for d in session.skill_dirs(cwd, True)],
                "own": str(auth.home() / "skills"),
            }))
        """.trimIndent()
        val process = ProcessBuilder(python.toString(), "-c", probe).apply {
            environment().apply {
                put("PYTHONPATH", Path.of("src/main/freehand").toAbsolutePath().toString())
                put("HOME", home.toString())
                put("FREEHAND_HOME", home.resolve(".freehand").toString())
                put("IMUX_TAB", "imux-test")
                put("IMUX_FREEHAND_STATUS_DIR", status.toString())
            }
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        val result = JsonParser.parseString(output.trim().lines().last()).asJsonObject
        val skills = result.getAsJsonObject("skills")
        assertTrue("首条消息能构建上下文并包含共享技能和工程技能", result.get("context").asBoolean)
        val dirs = result.getAsJsonArray("dirs").map { it.asString }

        assertEquals("只在家目录的技能出现在清单里", "from home", skills.get("global-only")?.asString)
        assertEquals("同名时工程里的覆盖家目录的", "from project", skills.get("shared")?.asString)
        assertEquals("家目录的位置排在最前", home.resolve(".agents/skills").toString(), dirs.first())
        assertTrue("freehand 自己的位置照旧在", result.get("own").asString in dirs)
        val written = JsonParser.parseString(Files.readString(status.resolve("imux-test.json"))).asJsonObject
        assertTrue("这一项记为生效", written.get("skills")?.asBoolean == true)
    }

    /**
     * 第五项：标了 imux_direct 的工具补进模型的工具列表，调用时换成 bash 命令执行。用一个假的 stdio MCP 服务（Python 脚本），
     * 不连 IDE、不调模型。三家接口（Responses、Chat Completions、Anthropic）的解析各喂一条假回复，换出来的命令真的执行一遍。
     */
    @Test
    fun `列出的工具补进模型的工具列表，三家接口里的调用都换成 bash 命令且真能执行`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val server = tmp.newFile("fake_mcp.py").toPath()
        Files.writeString(server, FAKE_SERVER)
        val spec = { direct: String? -> """{"command": "$python", "args": ["$server"]${direct?.let { ", \"imux_direct\": $it" }.orEmpty()}}""" }
        val servers = """{"some": ${spec("[\"echo\"]")}, "every": ${spec("\"*\"")}, "unlisted": ${spec(null)}}"""
        val result = probe(servers, LISTED_PROBE)

        assertEquals(
            "some 只列名单里的 echo，every 全列，没标的 unlisted 一个不列",
            listOf("bash", "mcp__some__echo", "mcp__every__echo", "mcp__every__hidden"),
            result.getAsJsonArray("names").map { it.asString },
        )
        assertTrue("参数格式去掉了 \$schema", !result.get("schemaKept").asBoolean)
        listOf("Responses", "Chat", "Anthropic").forEach { provider ->
            val call = result.getAsJsonObject("digest").getAsJsonObject(provider)
            assertEquals("$provider 的调用换成 bash", "bash", call.get("name").asString)
            assertEquals("$provider 会话记录里仍是原工具名", "mcp__some__echo", call.get("recorded").asString)
            assertEquals("$provider 换出的命令执行后拿到服务的回答", "echo:hi", call.get("output").asString.trim())
        }
        assertEquals("没列出的工具调用原样不动", "mcp__unlisted__echo", result.get("untouched").asString)
        assertEquals(
            "换出的命令 imux 统计工具调用时认得出服务与工具",
            listOf("some" to "echo"),
            com.github.izerui.imux.session.freehandMcpCalls(result.get("bashArgs").asString),
        )
        assertTrue("服务都取到了，这一项生效", result.getAsJsonObject("status").get("tools").asBoolean)
    }

    @Test
    fun `服务连不上时不补它的工具，这一项显示没生效，bash 照常在`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val result = probe("""{"down": {"url": "http://127.0.0.1:1/mcp", "imux_direct": "*"}}""", LISTED_PROBE_SHORT)
        assertEquals(listOf("bash"), result.getAsJsonArray("names").map { it.asString })
        assertTrue("连不上记为没生效", !result.getAsJsonObject("status").get("tools").asBoolean)
    }

    /** freehand 升级改了写法、接管不了调用时：先查后改，一个工具都不列，免得模型调了只收到「unknown tool」。用假的 freehand 模块。 */
    @Test
    fun `接管不了调用时一个工具都不列，回复的样子变了时标为没生效`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val result = probe(fakeServers(), FAKE_FREEHAND_PROBE)
        assertTrue("没有 digest 可接管时抛出", result.get("raised").asBoolean)
        assertEquals("工具列表原样只有 bash", listOf("bash"), result.getAsJsonArray("namesAfterFailure").map { it.asString })
        assertTrue("参数检查也没被换掉", result.get("checkUntouched").asBoolean)
        assertEquals("回复的样子变了时原样返回", "[\"odd\"]", result.get("oddResult").asString)
        assertTrue("回复的样子变了记为没生效", !result.getAsJsonObject("status").get("tools").asBoolean)
    }

    @Test
    fun `列出的工具调用没被换成 bash 时，兜底给出一条能执行的命令并标为没生效`() {
        assumeTrue("本机没装 freehand，跳过", Files.isExecutable(python))
        val result = probe(fakeServers(), FALLBACK_PROBE)
        assertEquals("bash 的参数检查照旧", "None", result.get("bash").asString)
        val message = result.get("listed").asString
        assertTrue(message, message.contains("nothing was run") && message.contains("mcp call some echo"))
        assertEquals("给出的命令真能执行", "echo:hi", result.get("output").asString.trim())
        assertTrue("走到兜底记为没生效", !result.getAsJsonObject("status").get("tools").asBoolean)
    }

    private fun fakeServers(): String {
        val server = tmp.newFile().toPath()
        Files.writeString(server, FAKE_SERVER)
        return """{"some": {"command": "$python", "args": ["$server"], "imux_direct": ["echo"]}}"""
    }

    private fun probe(servers: String, code: String): com.google.gson.JsonObject {
        val status = tmp.newFolder().toPath()
        val process = ProcessBuilder(python.toString(), "-c", code).apply {
            environment().apply {
                put("PYTHONPATH", Path.of("src/main/freehand").toAbsolutePath().toString())
                put("IMUX_TAB", "imux-test")
                put("IMUX_FREEHAND_STATUS_DIR", status.toString())
                put("IMUX_FREEHAND_MCP", servers)
                remove("FREEHAND_SESSION")
            }
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(90, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, 0, process.exitValue())
        return JsonParser.parseString(output.trim().lines().last()).asJsonObject.apply {
            add("status", JsonParser.parseString(Files.readString(status.resolve("imux-test.json"))))
        }
    }

    private companion object {
        val FAKE_SERVER = """
            import json, sys
            for line in sys.stdin:
                m = json.loads(line)
                if "id" not in m:
                    continue
                method = m.get("method")
                if method == "initialize":
                    r = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {}}, "serverInfo": {"name": "fake", "version": "1"}}
                elif method == "tools/list":
                    r = {"tools": [
                        {"name": "echo", "description": "Echo back", "inputSchema": {"${'$'}schema": "x", "type": "object", "properties": {"text": {"type": "string"}}}},
                        {"name": "hidden", "description": "Other", "inputSchema": {"type": "object"}}]}
                elif method == "tools/call":
                    r = {"content": [{"type": "text", "text": "echo:" + m["params"]["arguments"].get("text", "")}]}
                else:
                    r = {}
                print(json.dumps({"jsonrpc": "2.0", "id": m["id"], "result": r}), flush=True)
        """.trimIndent()

        val FAKE_FREEHAND_PROBE = """
            import json, types
            import sitecustomize as sc

            class Agent:
                tools = property(lambda self: [{"name": "bash"}])

            check = lambda name, args: None
            fake_agent = types.SimpleNamespace(Agent=Agent, invalid_arguments=check)
            try:
                sc._wrap_listed_tools(fake_agent, types.SimpleNamespace(PROVIDERS={}))
                raised = False
            except TypeError:
                raised = True
            names = [t["name"] for t in Agent().tools]

            class Odd:
                def digest(self, resp, keep=True):
                    return ["odd"]

            sc._wrap_listed_tools(types.SimpleNamespace(Agent=Agent, invalid_arguments=check), types.SimpleNamespace(PROVIDERS={"x": Odd}))
            odd = Odd().digest({})
            print(json.dumps({"raised": raised, "namesAfterFailure": names, "checkUntouched": fake_agent.invalid_arguments is check,
                              "oddResult": json.dumps(odd)}))
        """.trimIndent()

        const val TEST_AGENT = """types.SimpleNamespace(user="me", _interactive=True, _user_input_enabled=False)"""

        val FALLBACK_PROBE = """
            import json, os, subprocess, types
            from freehand.runtime import agent, shellenv
            agent.Agent.tools.fget($TEST_AGENT)
            listed = agent.invalid_arguments("mcp__some__echo", {"text": "hi"})
            command = listed.split("Run it from bash instead: ", 1)[1]
            env = shellenv.filter_env(dict(os.environ), {"inherit": "core"})
            run = subprocess.run(["bash", "-lc", command], env=env, capture_output=True, text=True)
            print(json.dumps({"bash": str(agent.invalid_arguments("bash", {"command": "ls"})), "listed": listed,
                              "output": run.stdout + run.stderr}))
        """.trimIndent()

        val LISTED_PROBE_SHORT = """
            import json, types
            from freehand.runtime import agent
            tools = agent.Agent.tools.fget($TEST_AGENT)
            print(json.dumps({"names": [t["name"] for t in tools]}))
        """.trimIndent()

        val LISTED_PROBE = """
            import json, os, subprocess, types
            from freehand.runtime import agent, providers, shellenv
            tools = agent.Agent.tools.fget($TEST_AGENT)
            echo = next(t for t in tools if t["name"] == "mcp__some__echo")
            args = json.dumps({"text": "hi"})
            replies = {
                "Responses": {"output": [{"type": "function_call", "call_id": "c1", "name": "mcp__some__echo", "arguments": args}]},
                "Chat": {"output": {"role": "assistant", "content": "", "tool_calls": [{"id": "c1", "type": "function", "function": {"name": "mcp__some__echo", "arguments": args}}]}},
                "Anthropic": {"output": [{"type": "tool_use", "id": "toolu_1", "name": "mcp__some__echo", "input": {"text": "hi"}}]},
            }
            env = shellenv.filter_env(dict(os.environ), {"inherit": "core"})
            digest = {}
            for name, reply in replies.items():
                items, calls, _ = getattr(providers, name)().digest(reply)
                command = json.loads(calls[0]["arguments"])["command"]
                run = subprocess.run(["bash", "-lc", command], env=env, capture_output=True, text=True)
                digest[name] = {"name": calls[0]["name"], "recorded": json.dumps(items).count("mcp__some__echo") and "mcp__some__echo",
                                "output": run.stdout + run.stderr}
            _, listed, _ = providers.Responses().digest(replies["Responses"])
            _, calls, _ = providers.Responses().digest({"output": [{"type": "function_call", "call_id": "c2", "name": "mcp__unlisted__echo", "arguments": args}]})
            print(json.dumps({"names": [t["name"] for t in tools], "schemaKept": "${'$'}schema" in echo["parameters"],
                              "digest": digest, "untouched": calls[0]["name"], "bashArgs": listed[0]["arguments"]}))
        """.trimIndent()
    }
}
