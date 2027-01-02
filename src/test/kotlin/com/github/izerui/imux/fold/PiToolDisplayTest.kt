package com.github.izerui.imux.fold

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class PiToolDisplayTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `Pi 从隐藏和折叠切到展开时使用原生调用与结果组件，展开后刷新可以复用`() {
        probe("""
            const theme = {fg: (_, s) => s};
            function check(mode) {
              process.env.IMUX_PI_TOOL_DISPLAY = mode;
              let view;
              const native = {
                renderCall(args, theme, ctx) {
                  const text = ctx.lastComponent ?? {setText(s) { this.line = s; }};
                  text.setText("$ " + args.command);
                  return text;
                },
                renderResult(result, options, theme, ctx) {
                  const box = ctx.lastComponent ?? {clear() { this.lines = []; }};
                  box.clear();
                  box.lines.push(result.output);
                  return box;
                }
              };
              install({on() {}, registerToolRenderer: fn => view = fn("bash", () => native)});
              const call = (expanded, lastComponent) => view.renderCall(
                {command:"echo ok"}, theme, {expanded, argsComplete:true, lastComponent});
              const result = (expanded, lastComponent) => view.renderResult(
                {output:"ok"}, {expanded}, theme, {expanded, lastComponent});
              const text = call(true, call(false));
              const box = result(true, result(false));
              assert.equal(text.line, "$ echo ok");
              assert.deepEqual(box.lines, ["ok"]);
              assert.equal(call(true, text), text);
              assert.equal(result(true, box), box);
              assert.equal(call(true, call(false, text)).line, "$ echo ok");
              assert.deepEqual(result(true, result(false, box)).lines, ["ok"]);
            }
            check("hide");
            check("fold");
        """.trimIndent())
    }

    @Test
    fun `Pi 重载时先建的工具行保持隐藏，消息组件不兼容时沿用原生显示`() {
        probe("""
            process.env.IMUX_PI_TOOL_DISPLAY = "hide";
            const original = { renderCall: () => "native" };
            const events = {};
            let resolve = () => original;
            const api = {
              registerToolRenderer(fn) { resolve = () => fn("bash", () => original); },
              on(event, fn) { events[event] = fn; }
            };
            const proto = AssistantMessageComponent.prototype;
            const nativeUpdate = proto.updateContent;
            const ctx = {mode:"tui", ui:{getToolsExpanded: () => false, setWorkingMessage() {}}};
            install(api);
            const history = resolve();
            events.session_start({reason:"reload"}, ctx);
            assert.deepEqual(history.renderCall({}, {}, {argsComplete:true}).render(80), []);
            events.session_shutdown({reason:"reload"}, ctx);
            assert.equal(proto.updateContent, nativeUpdate);
            assert.equal(resolve(), original);
            events.session_start({}, {mode:"tui", ui:{}});
            assert.equal(resolve(), original);
            assert.equal(proto.updateContent, nativeUpdate);
            const other = () => {};
            proto.setExpanded = other;
            install(api);
            events.session_start({}, ctx);
            assert.equal(resolve(), original);
            assert.equal(proto.setExpanded, other);
            assert.equal(proto.updateContent, nativeUpdate);
            delete proto.setExpanded;
            Object.freeze(proto);
            install(api);
            events.session_start({}, ctx);
            assert.equal(resolve(), original);
            assert.equal(proto.updateContent, nativeUpdate);
        """.trimIndent())
    }

    private fun probe(body: String) {
        val dir = tmp.newFolder()
        File(dir, "tools.mjs").writeText(File("src/main/js/pi-imux-tools.js").readText())
        val tui = File(dir, "node_modules/@earendil-works/pi-tui").apply { mkdirs() }
        File(tui, "index.js").writeText("exports.Text = class {}; exports.visibleWidth = s => s.length; exports.truncateToWidth = (s, w, e) => s.length > w ? s.slice(0, w-1) + e : s;")
        val agent = File(dir, "node_modules/@earendil-works/pi-coding-agent").apply { mkdirs() }
        File(agent, "index.js").writeText("""
            exports.AssistantMessageComponent = class {
              updateContent(message) { this.message = message; }
              invalidate() { this.updateContent(this.message); }
              render() {
                const {content, stopReason, errorMessage} = this.message;
                const lines = content.filter(p => p.type === "text" || (p.type === "thinking" && !this.hidden))
                                     .map(p => p.text ?? p.thinking);
                // Pi 把有工具调用的错误交给工具行显示。
                if (!content.some(p => p.type === "toolCall")) {
                  if (stopReason === "error") lines.push(errorMessage);
                  if (stopReason === "aborted") lines.push("Operation aborted");
                }
                return lines;
              }
            };
        """.trimIndent())
        val imports = """
            import install from "./tools.mjs";
            import { AssistantMessageComponent } from "@earendil-works/pi-coding-agent";
            import assert from "node:assert/strict";
        """.trimIndent()
        val node = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"
        val process = ProcessBuilder(node, "--input-type=module", "-e", "$imports\n$body")
            .directory(dir).redirectErrorStream(true).start()
        assertTrue(process.waitFor(20, TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.exitValue())
    }

    @Test
    fun `Pi 折叠和隐藏按主题区分工具文字、成功标记和失败原因`() {
        probe("""
            const hooks = {};
            const pi = {
              on: (name, handler) => hooks[name] = handler,
              registerToolRenderer: factory => pi.view = factory("bash", () => ({})),
            };
            process.env.IMUX_PI_TOOL_DISPLAY = "fold";
            install(pi);
            const fold = pi.view;
            process.env.IMUX_PI_TOOL_DISPLAY = "hide";
            install(pi);
            let latest;
            const theme = {fg:(key, value) => "[" + key + ":" + value + "]"};
            hooks.session_start({}, {mode:"tui", ui:{theme,getToolsExpanded:()=>false,setWorkingMessage:s=>latest=s}});
            const args = {command:"ls"};
            for (const [isError, expected] of [
              [false,"[muted:bash ls]  [success:✓][muted: 20ms]"],
              [true,"[muted:bash ls]  [error:✗ failed][muted: · 20ms]"]
            ]) {
              const result = {isError, durationMs:20};
              assert.deepEqual(fold.renderCall(args, theme, result).render(100), [expected]);
              hooks.tool_execution_start({toolName:"bash",toolCallId:"a",args});
              assert.equal(latest, "[muted:bash ls]  [muted:…]");
              hooks.tool_execution_end({toolCallId:"a", ...result});
              assert.equal(latest, expected);
            }
            hooks.session_shutdown();
        """.trimIndent())
    }

    @Test
    fun `Pi 隐藏活动行与折叠首行显示相同的命令和失败耗时`() {
        probe("""
            const hooks = {};
            const pi = {
              on: (name, handler) => hooks[name] = handler,
              registerToolRenderer: factory => pi.view = factory("bash", () => ({})),
            };
            const args = {command:"echo 'a  b'"};
            const result = {isError:true, durationMs:25};
            process.env.IMUX_PI_TOOL_DISPLAY = "fold";
            install(pi);
            const folded = pi.view;
            const render = input => folded.renderCall(input, {fg:(_, text) => text}, result).render(100)[0];
            const row = render(args);
            assert.equal(row, "bash echo 'a  b'  ✗ failed · 25ms");
            const described = {...args, description:"测试输出"};
            assert.equal(render(described), "测试输出  ✗ failed · 25ms");
            process.env.IMUX_PI_TOOL_DISPLAY = "hide";
            install(pi);
            let latest;
            hooks.session_start({}, {mode:"tui", ui:{getToolsExpanded:()=>false, setWorkingMessage:s=>latest=s}});
            hooks.tool_execution_start({toolName:"bash", toolCallId:"a", args});
            hooks.tool_execution_end({toolCallId:"a", ...result});
            assert.equal(latest, row);
            hooks.tool_execution_start({toolName:"bash", toolCallId:"b", args:described});
            hooks.tool_execution_end({toolCallId:"b", ...result});
            assert.equal(latest, render(described));
            hooks.tool_execution_start({toolName:"grep", toolCallId:"c", args:{pattern:"Foo", path:"src"}});
            assert.equal(latest, 'grep pattern="Foo" path="src"  …');
            hooks.tool_execution_start({toolName:"find_references", toolCallId:"d", args:{file:"app.kt", line:5, token:"secret"}});
            assert.equal(latest, 'find_references file="app.kt" line=5  …');
            hooks.session_shutdown();
        """.trimIndent())
    }

    @Test
    fun `Pi 隐藏时正文开始清行，展开显示详情，折叠时保留摘要`() {
        probe("""
            const hooks = {};
            const calls = [];
            let expanded = false;
            const ctx = { mode:"tui", hasUI:true, ui:{
              setWorkingMessage: s => calls.push(s),
              getToolsExpanded: () => expanded,
            } };
            const pi = {
              on(event, fn) {
                const previous = hooks[event];
                hooks[event] = data => { previous?.(data); fn(data, ctx); };
              },
              registerToolRenderer: fn => pi.view = fn("bash", () => ({
                renderCall: () => "original call", renderResult: () => "original output"
              }))
            };
            process.env.IMUX_PI_TOOL_DISPLAY = "hide";
            install(pi);
            const original = AssistantMessageComponent.prototype.updateContent;
            hooks.session_start();
            const reply = new AssistantMessageComponent();
            const message = {content:[{type:"thinking", thinking:"note"}, {type:"text", text:"answer"}]};
            reply.updateContent(message);
            function expand(value) {
              expanded = value;
              reply.setExpanded(value);
            }
            assert.deepEqual(reply.render(80), ["answer"]);
            expand(true);
            assert.deepEqual(reply.render(80), ["note", "answer"]);
            expand(false);
            assert.deepEqual(reply.render(80), ["answer"]);
            reply.hidden = true;
            expand(true);
            assert.deepEqual(reply.render(80), ["answer"]);
            reply.hidden = false;
            expand(false);
            const content = Object.freeze([...message.content, {type:"toolCall", id:"unfinished"}]);
            for (const [stopReason, reason] of [["error","network failure"], ["aborted","Operation aborted"]]) {
              const stopped = Object.freeze({stopReason, content, errorMessage:"network failure"});
              reply.updateContent(stopped);
              assert.deepEqual(reply.render(80), ["answer", reason]);
              expand(true);
              assert.equal(reply.message, stopped);
              assert.deepEqual(reply.render(80), ["note", "answer"]);
              expand(false);
              assert.deepEqual(reply.render(80), ["answer", reason]);
            }
            const first = { toolName:"bash", toolCallId:"a", args:{command:"echo\none"} };
            const second = { toolName:"read", toolCallId:"b", args:{path:"app.kt"} };
            hooks.tool_execution_start(first);
            hooks.tool_execution_start(second);
            hooks.tool_execution_end({...second, durationMs:25});
            hooks.tool_execution_end(first);
            assert.deepEqual(calls, ["bash echo one  …", "read app.kt  …", "read app.kt  ✓ 25ms"]);
            const update = (type, delta) => hooks.message_update({assistantMessageEvent:{type, delta}});
            update("thinking_delta", "note");
            update("text_delta", "");
            assert.equal(calls.at(-1), "read app.kt  ✓ 25ms");
            update("text_delta", "reply");
            assert.equal(calls.at(-1), undefined);
            const listeners = process.stdout.listenerCount("resize");
            Object.defineProperty(process.stdout, "columns", {value: 40, writable:true});
            hooks.tool_execution_start({...second, args:{path:"src/" + "x".repeat(150)}});
            assert.ok(calls.at(-1).startsWith("read src/"));
            assert.ok(calls.at(-1).length < 40);
            process.stdout.columns = 200;
            process.stdout.emit("resize");
            assert.equal(calls.at(-1), "read src/" + "x".repeat(150) + "  …");
            hooks.tool_execution_end({...second, isError:true, durationMs:1200});
            const full = calls.at(-1);
            process.stdout.columns = 38;
            process.stdout.emit("resize");
            assert.ok(calls.at(-1).endsWith("…  ✗ failed · 1.2s"));
            assert.ok(calls.at(-1).length <= 26);
            process.stdout.columns = 200;
            process.stdout.emit("resize");
            assert.equal(calls.at(-1), full);
            hooks.tool_execution_start(first);
            assert.equal(calls.at(-1), "bash echo one  …");
            assert.equal(process.stdout.listenerCount("resize"), listeners + 1);
            hooks.agent_end();
            assert.equal(process.stdout.listenerCount("resize"), listeners);
            assert.equal(calls.at(-1), undefined);
            const theme = {fg: (_, s) => s};
            const call = opts => pi.view.renderCall(first.args, theme, opts);
            assert.equal(pi.view.renderShell, "self");
            assert.deepEqual(call({argsComplete:true}).render(40), []);
            assert.deepEqual(pi.view.renderResult({}, {}, theme, {}).render(40), []);
            assert.equal(call({expanded:true}), "original call");
            assert.equal(pi.view.renderResult({}, {expanded:true}, theme, {}), "original output");
            hooks.tool_execution_start(second);
            hooks.tool_execution_end(second);
            hooks.session_shutdown();
            assert.equal(process.stdout.listenerCount("resize"), listeners);
            assert.equal(calls.at(-1), undefined);
            assert.equal(AssistantMessageComponent.prototype.updateContent, original);
            assert.equal(AssistantMessageComponent.prototype.setExpanded, undefined);
            hooks.session_start();
            const resumed = new AssistantMessageComponent();
            resumed.updateContent(message);
            assert.deepEqual(resumed.render(80), ["answer"]);
            hooks.session_shutdown();
            assert.equal(AssistantMessageComponent.prototype.updateContent, original);
            assert.equal(AssistantMessageComponent.prototype.setExpanded, undefined);
            process.env.IMUX_PI_TOOL_DISPLAY = "fold";
            install(pi);
            const folded = new AssistantMessageComponent();
            folded.updateContent(message);
            assert.deepEqual(folded.render(80), ["note", "answer"]);
            assert.deepEqual(call({isPartial:false, argsComplete:false}).render(40), ["bash echo one  ✓"]);
            assert.deepEqual(call({isPartial:false, isError:true}).render(40), ["bash echo one  ✗ failed"]);
            const narrow = pi.view.renderCall({command:"x".repeat(150)}, theme, {isPartial:false, durationMs:25}).render(40);
            assert.equal(narrow[0].length, 38);
            assert.ok(narrow[0].endsWith("…  ✓ 25ms"));
        """.trimIndent())
    }
}
