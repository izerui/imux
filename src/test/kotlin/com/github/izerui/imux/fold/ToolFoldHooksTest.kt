package com.github.izerui.imux.fold

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 在 Node 里加载折叠 mod 的 `register.ts`（原样拷成 .mjs），用假的 Claude Code（`tool-fold/harness.mjs`）把注册的钩子跑一遍：
 * Claude Code 版本、读记录时有新调用开始、换会话、一轮中途插话、几个终端同时存插话、ctrl+o。
 * 断言看的是用户在屏幕上看到的那一行开头（圆点、├、└，或照原样画），以及存下来、会话重开时读回的断开点。
 */
class ToolFoldHooksTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `隐藏的命令与折叠首行一致，保留引号内空格，有用途时只留用途`() {
        val rows = run(
            """
            const hidden = await loadMod({hide:true});
            const folded = await loadMod();
            await hidden.start();
            await folded.start();
            const text = node => typeof node === "string" ? node : node.children.map(text).join("");
            const rows = [];
            for (const input of [{command:"echo 'a  b'"}, {command:"./gradlew test", description:"运行测试"}]) {
              const id = input.command;
              const tree = await folded.render("ToolUse", {tool:"Bash", tool_use_id:id, input});
              const head = input.description ? tree.children[0] : tree;
              await hidden.call(id, input, async () => {
                rows.push([text(head), text(await hidden.render("AbovePrompt", {isWorking:true}))]);
                return {result:{}};
              });
            }
            report(rows);
            """,
        )
        assertEquals("""[["⏺ echo 'a  b'  …","⏺ echo 'a  b'  …"],["⏺ 运行测试  …","⏺ 运行测试  …"]]""", rows)
    }

    @Test
    fun `MCP 隐藏和折叠跳过令牌及正文，保留后面的操作目标`() {
        val rows = run(
            """
            const tool = "mcp__idea__lookup";
            const input = {token:"TEST_TOKEN", content:"TEST_BODY", message:"private", file:"a.kt", line:5};
            const text = node => typeof node === "string" ? node : node.children.map(text).join("");
            const hidden = await loadMod({hide:true});
            const fold = await loadMod();
            await hidden.start();
            await fold.start();
            const rows = [text(await fold.render("ToolUse", {tool, tool_use_id:"A", input}))];
            await hidden.call("A", {tool, ...input}, async () => {
              rows.push(text(await hidden.render("AbovePrompt", {isWorking:true})));
              return {result:{}};
            });
            report(rows);
            """,
        )
        assertEquals("""["⏺ idea · lookup file=\"a.kt\" line=5  …","⏺ idea · lookup file=\"a.kt\" line=5  …"]""", rows)
    }

    @Test
    fun `隐藏时子代理显示任务说明，不显示完整提示词`() {
        val row = run(
            """
            const m = await loadMod({hide:true});
            await m.start();
            const text = node => typeof node === "string" ? node : node.children.map(text).join("");
            await m.call("A", {tool:"Agent", description:"检查文件", prompt:"详细指令"}, async () => {
              report(text(await m.render("AbovePrompt", {isWorking:true})));
              return {result:{}};
            });
            """,
        )
        assertEquals(""""⏺ Agent 检查文件  …"""", row)
    }

    @Test
    fun `隐藏时保留最后开始的调用，旧调用和子任务结束不覆盖，无正文时主轮结束收起`() {
        assertEquals(
            """["⏺ 测试  …","⏺ Edit foo.kt  …","⏺ Edit foo.kt  ✗ failed · 75ms","⏺ Edit foo.kt  ✗ failed · 75ms","⏺ Edit foo.kt  ✗ failed · 75ms","NATIVE",0]""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                const text = node => typeof node === "string" ? node : node.children.map(text).join("");
                const rows = [];
                const snapshot = async () => rows.push(text(await m.render("AbovePrompt", {isWorking:true})));
                await m.call("A", {description:"测试", command:"sleep 5"}, async () => {
                  await snapshot();
                  await m.call("B", {tool:"Edit", file_path:"/p/foo.kt"}, async () => {
                    await snapshot();
                    m.world.now = 75;
                    throw Error("aborted");
                  }).catch(e => { if(e.message !== "aborted") throw e; });
                  await snapshot();
                });
                await snapshot();
                await m.finish({agentId:"sub"});
                await snapshot();
                await m.finish();
                await snapshot();
                report([...rows, m.world.reads]);
                """,
            ),
        )
    }

    @Test
    fun `隐藏时主会话正文首段前清行，后续工具重新显示，中断后清行`() {
        assertEquals(
            """["⏺ first  ✓ 25ms","⏺ second  …","⏺ second  ✗ exit 2 · 1.2s","answer","NATIVE","done","⏺ third  ↗ in background","NATIVE"]""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                const text = node => typeof node === "string" ? node : node.children.map(text).join("");
                const row = async () => text(await m.render("AbovePrompt", {isWorking:true}));
                await m.call("first", {}, async () => { m.world.now = 25; return {result:{}}; });
                const before = await row();
                let during;
                await m.call("second", {description:"second", command:"x".repeat(300)}, async () => {
                  during = await row();
                  m.world.now += 1200;
                  return {isError:true, result:"Error: Exit code 2\nerror"};
                });
                async function* stream() {
                  yield {kind:"engine"};
                  yield {kind:"text", text:"answer"};
                  return "done";
                }
                for await (const part of m.step(stream(), {agentId:"sub"})) {}
                const main = m.step(stream());
                await main.next();
                const pending = await row();
                const first = (await main.next()).value.text;
                const reply = await row();
                const result = (await main.next()).value;
                await m.call("third", {}, async () => ({result:{backgroundTaskId:"bg"}}));
                const background = await row();
                await m.finish({reason:"aborted"});
                report([before, during, pending, first, reply, result, background, await row()]);
                """,
            ),
        )
    }

    @Test
    fun `隐藏时改文件保留折叠首行的增删统计`() {
        assertEquals(
            """["row",0,"⏺ Edit foo.kt  ✓ +2 −1"]""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                await m.call("edit", {tool:"Edit", file_path:"/p/foo.kt"}, async () => ({
                  result:{structuredPatch:[{lines:["-before","+after","+extra"]}]}
                }));
                const text = node => typeof node === "string" ? node : node.children.map(text).join("");
                const row = await m.render("AbovePrompt", {isWorking:true});
                report([row.props.flexDirection, row.props.marginTop, text(row)]);
                """,
            ),
        )
    }

    @Test
    fun `Claude 有最近调用时只占输入框上方一行，整轮结束后恢复原生运行行`() {
        assertEquals(
            """["NATIVE",0,41,190,36,"NATIVE","NATIVE","NATIVE","NATIVE"]""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                const spinner = () => m.render("Spinner", {});
                const row = extra => m.render("AbovePrompt", {isWorking:true, bodyColumns:41, ...extra});
                const initial = await spinner();
                await m.call("one");
                const hidden = (await spinner()).children.length;
                const width = (await row()).props.width;
                const limited = async (columns, bodyColumns) => (await m.render("AbovePrompt",
                  {isWorking:true, bodyColumns}, {viewport:{columns}})).props.width;
                const wide = await limited(200, 198);
                const narrow = await limited(42, 36);
                const survey = await row({hasSurvey:true});
                const agent = await row({view:{agentId:"sub"}});
                await m.finish({reason:"error"});
                report([initial, hidden, width, wide, narrow, survey, agent, await spinner(), await row()]);
                """,
            ),
        )
    }

    @Test
    fun `包含提问的组和计划确认保留原样，未知进度提示也交回 Claude`() {
        assertEquals(
            """["NATIVE","NATIVE","NATIVE","NATIVE","NATIVE"]""",
            run(
                """
                const m = await loadMod({hide:true});
                const calls = [bash("a"), {tool:"AskUserQuestion", tool_use_id:"ask"}];
                report(await Promise.all([
                  m.render("ToolGroup", {calls}),
                  m.render("ToolUse", {tool:"EnterPlanMode"}),
                  m.render("ToolResult", {tool:"ExitPlanMode"}),
                  m.render("ToolProgress", {kind:"future"}),
                  m.render("ToolGroup", {calls:[]}),
                ]));
                """,
            ),
        )
    }

    @Test
    fun `隐藏运行行和历史结果，展开看详情，保留回复和提问`() {
        assertEquals(
            """[0,0,0,0,0,"NATIVE","NATIVE","NATIVE","NATIVE","NATIVE","NATIVE"]""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                const done = bash("A");
                const running = {...bash("B"), isRunning:true, output:undefined};
                const group = {calls:[done,running]};
                const view = async (name, props, extra) => {
                  const node = await m.render(name, props, extra);
                  return node === NATIVE ? node : node.children.length;
                };
                report(await Promise.all([
                  view("ToolUse",running), view("ToolUse",done), view("ToolResult",done),
                  view("ToolGroup",group), view("AssistantMessage",{isSummary:true}),
                  view("ToolUse",{...done,isExpanded:true}), view("ToolResult",{...done,isExpanded:true}),
                  view("ToolGroup",{...group,isExpanded:true}), view("AssistantMessage",{text:"完成"}),
                  view("ToolUse",{tool:"AskUserQuestion"}), view("ToolUse",done,{surface:"desktop"}),
                ]));
                """,
            ),
        )
    }

    @Test
    fun `隐藏时长命令不额外占用后台快捷键提示行，折叠时保留提示`() {
        assertEquals(
            """[0,"NATIVE","NATIVE"]""",
            run(
                """
                const hidden = await loadMod({hide:true});
                const folded = await loadMod();
                const hint = {kind:"background_hint", tool_use_id:"A", hint:"ctrl+b"};
                report([
                  (await hidden.render("ToolProgress", hint)).children.length,
                  await folded.render("ToolProgress", hint),
                  await hidden.render("ToolProgress", {...hint, kind:"other"}),
                ]);
                """,
            ),
        )
    }

    @Test
    fun `隐藏时收起耗时行，保留后台等待提示和展开记录中的耗时`() {
        assertEquals(
            """[0,"NATIVE","NATIVE","NATIVE"]""",
            run(
                """
                const m = await loadMod({hide:true});
                const folded = await loadMod();
                const duration = {word:"Worked", durationMs:4000};
                report([
                  (await m.render("TurnDuration", duration)).children.length,
                  await m.render("TurnDuration", {...duration, waitingFor:{workflows:1}}),
                  await m.render("TurnDuration", {...duration, isExpanded:true}),
                  await folded.render("TurnDuration", duration),
                ]);
                """,
            ),
        )
    }

    @Test
    fun `切换会话后旧调用不占新会话的状态行`() {
        assertEquals(
            """"NATIVE"""",
            run(
                """
                const m = await loadMod({hide:true});
                await m.start();
                await m.call("A", {}, async () => {
                  await m.load("other", []);
                  report(await m.render("AbovePrompt", {isWorking:true}));
                });
                """,
            ),
        )
    }

    /** 先前的问题：正在读的那次读不到刚开始的调用，它一直按单独一串画（圆点），这一轮结束就错着留下。 */
    @Test
    fun `正在读记录时开始的新调用，读完补读一遍，它接上前一串`() {
        assertEquals(
            """[true,"└ ","⏺ "]""",
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                m.world.gate = deferred();
                const before = m.world.reads;
                await m.call("A");
                await settle();
                const stuck = m.world.reads === before + 1;
                m.world.transcript = [said("go"), ran("A", "B")];
                const b = m.lead("B");
                await settle();
                m.world.gate.resolve();
                report([stuck, await b, await m.lead("A")]);
                """,
            ),
        )
    }

    /** 换会话没有事件可等（旧版 Claude Code 不认 `session.load`）：重画新会话历史的第一行时就按会话 id 发现。 */
    @Test
    fun `换会话后读回新会话存的断开点，旧会话没认领的插话不带过去`() {
        assertEquals(
            """[["⏺ ","⏺ ","└ "],["Y"]]""",
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await m.submit({ turnId: "t1", text: "wait" });
                m.world.store.data.set("breaks:s2", { value: ["Y"], version: 1 });
                await m.load("s2", [said("go"), ran("X"), results("X"), ran("Y", "Z")], ["X"]);
                await m.call("Z");
                await settle();
                report([[await m.lead("X"), await m.lead("Y"), await m.lead("Z")], m.saved("s2")]);
                """,
            ),
        )
    }

    @Test
    fun `一轮中途插话后，主会话的下一次调用另起一串，并按会话存下来`() {
        assertEquals(
            """[["⏺ ","⏺ "],["B"]]""",
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await m.submit({ turnId: "t1", text: "also" });
                m.world.transcript = [said("go"), ran("A"), results("A"), ran("B")];
                await m.call("B");
                await settle();
                report([[await m.lead("A"), await m.lead("B")], m.saved()]);
                """,
            ),
        )
    }

    @Test
    fun `子任务的调用不认领插话，留给主会话的下一次调用`() {
        assertEquals(
            """[null,["B"],"⏺ "]""",
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await m.submit({ turnId: "t1", text: "also" });
                await m.call("S", { agentId: "sub" });
                await settle();
                const afterSub = m.saved();
                m.world.transcript = [said("go"), ran("A"), results("A"), ran("B")];
                await m.call("B");
                await settle();
                report([afterSub, m.saved(), await m.lead("B")]);
                """,
            ),
        )
    }

    @Test
    fun `被拒收的插话和空闲时发的话，两种都不断开连线`() {
        val scenario = { submit: String ->
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await $submit;
                m.world.transcript = [said("go"), ran("A"), results("A"), ran("B")];
                await m.call("B");
                await settle();
                report([m.saved(), await m.lead("B")]);
                """,
            )
        }
        assertEquals("被拒收的插话", """[null,"└ "]""", scenario("""m.submit({ turnId: "t1", text: "x" }, { drop: "blocked" })"""))
        assertEquals("空闲时发的话", """[null,"└ "]""", scenario("""m.submit({ text: "x" })"""))
    }

    @Test
    fun `会话重新打开时读回存下的插话断开点`() {
        assertEquals(
            """["⏺ ","⏺ ","└ "]""",
            run(
                """
                const m = await loadMod();
                m.world.store.data.set("breaks:s1", { value: ["B"], version: 1 });
                m.world.transcript = [said("go"), ran("A"), results("A"), ran("B", "C")];
                await m.start();
                report([await m.lead("A"), await m.lead("B"), await m.lead("C")]);
                """,
            ),
        )
    }

    /** 先前的问题：所有会话放一个键、整份读改写，两个终端同时存，后写的冲掉先写的。 */
    @Test
    fun `两个终端同时给同一个会话存插话，写入撞上时重读合并，两条都留下`() {
        assertEquals(
            """[["B1","B2"],true]""",
            run(
                """
                const store = createStore();
                const one = await loadMod({ store });
                const two = await loadMod({ store });
                for (const m of [one, two]) {
                  m.world.transcript = [said("go"), ran("A")];
                  await m.start();
                  await m.submit({ turnId: "t1", text: "also" });
                }
                await Promise.all([one.call("B1"), two.call("B2")]);
                await settle(60);
                report([[...one.saved()].sort(), store.conflicts > 0]);
                """,
            ),
        )
    }

    @Test
    fun `存过断开点的会话超过 30 个时删最早的，别的键不动`() {
        assertEquals(
            """[30,true,false,true,true]""",
            run(
                """
                const store = createStore();
                for (let i = 0; i < 30; i++) store.data.set("breaks:k" + i, { value: ["x"], version: 1 });
                store.data.set("other", { value: 1, version: 1 });
                const m = await loadMod({ store });
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await m.submit({ turnId: "t1", text: "also" });
                await m.call("B");
                await settle(60);
                const keys = [...store.data.keys()];
                report([keys.filter((k) => k.startsWith("breaks:")).length, keys.includes("breaks:s1"), keys.includes("breaks:k0"), keys.includes("breaks:k1"), keys.includes("other")]);
                """,
            ),
        )
    }

    @Test
    fun `ctrl+o 的完整记录和终端以外的界面，调用、组、结果都照原样画`() {
        val scenario = { extra: String ->
            run(
                """
                const m = await loadMod();
                await m.start();
                const shown = (tree) => tree === NATIVE ? "native" : "folded";
                const extra = $extra;
                report([
                  shown(await m.render("ToolUse", { ...bash("A"), ...extra.props }, extra.event)),
                  shown(await m.render("ToolGroup", { calls: [bash("A")], ...extra.props }, extra.event)),
                  shown(await m.render("ToolResult", { tool: "Bash", ...extra.props }, extra.event)),
                ]);
                """,
            )
        }
        assertEquals("ctrl+o", """["native","native","native"]""", scenario("""{ props: { isExpanded: true }, event: {} }"""))
        assertEquals("桌面 App", """["native","native","native"]""", scenario("""{ props: {}, event: { surface: "desktop" } }"""))
    }

    /**
     * 工具调用退到背景里：文字（连线、说明、命令、用时）不论做没做完一律主题里次要文字的灰（明暗主题各一种），
     * 只有圆点、✓ ✗ 和失败的退出码留颜色报信。说明下面必须跟着命令：只看说明会让人看不到要跑的是什么（比如删东西）。
     * 一串的第一行后面还有调用，命令那行用 │ 接下去；最后一行（└）后面没有，命令那行不画连线。
     */
    @Test
    fun `文字在做完、在跑、失败三种状态下都用次要文字的灰，圆点和记号留颜色，失败的退出码红色；说明下面一行是小圆点加命令，和说明同色`() {
        val segments = { props: String ->
            run(
                """
                const m = await loadMod();
                m.world.transcript = [said("go"), ran("first", "A")];
                await m.start();
                const call = (id) => ({ ...bash(id), input: { command: "rm -rf build", description: "Clean build output" }, ...$props });
                const out = [];
                // 每段文字连同它外面一层层 Text 的样式（变暗、颜色）一起记下：外层的样式会叠到里面。
                const walk = (node, styles) => {
                  if (node === null || node === undefined || node === "") return;
                  if (typeof node === "string") { if (node.trim() !== "") out.push([...styles, node.trim()].join(":")); return; }
                  const own = node.type === "Text" && node.props ? [node.props.dimColor === true ? "dim" : null, node.props.color ?? null].filter(Boolean) : [];
                  for (const child of node.children ?? []) walk(child, [...styles, ...own]);
                };
                // 一串的第一行（圆点）和最后一行（└），各记一份。
                const rows = [];
                for (const id of ["first", "A"]) { out.length = 0; walk(await m.render("ToolUse", call(id)), []); rows.push([...out]); }
                report(rows);
                """,
            )
        }
        val label = """"inactive:Clean build output""""
        val command = """"inactive:·","inactive:rm -rf build""""
        val rows = { bullet: String, tail: String ->
            """[["$bullet",$label,$tail,"inactive:│",$command],["inactive:└",$label,$tail,$command]]"""
        }
        assertEquals("做完", rows("success:⏺", """"success:✓""""), segments("{}"))
        assertEquals("在跑", rows("dim:⏺", """"dim:…""""), segments("{ isRunning: true, output: undefined }"))
        assertEquals("失败", rows("error:⏺", """"error:✗","error:exit 1""""), segments("""{ isErrored: true, output: "Error: Exit code 1" }"""))
    }

    /**
     * 终端窄时这一行提前截断、右边空出一截：最多占终端宽度的九成五，按 Claude Code 给的终端宽度算成格数。
     * 单独画的调用和 Claude Code 合成一组拆开的调用，两处各一组；不知道终端多宽时不限。
     */
    @Test
    fun `一行最多占终端宽度的九成五，单独的调用和合成一组拆开的调用各一组，不知道终端多宽时不限`() {
        val out = run(
            """
            const m = await loadMod();
            await m.start();
            const at = { viewport: { columns: 91, rows: 40 } };
            const single = await m.render("ToolUse", bash("A"), at);
            const group = await m.render("ToolGroup", { calls: [bash("B"), bash("C")] }, at);
            const unknown = await m.render("ToolUse", bash("D"));
            report([single.props.width, group.children.map((row) => row.props.width), unknown.props.width ?? "none"]);
            """,
        )
        assertEquals("""[86,[86,86],"none"]""", out)
    }

    /**
     * 有说明时画两行：说明一行（行尾留状态），下一行缩进、小圆点开头写命令，放不下的部分截掉；两行都不超过终端宽度的九成五。
     * 说明很长时（35 个汉字）照样只在第一行截，命令仍单独一行。没有说明时只有命令那一行。
     * 命令行开头占的格数和 Claude Code 自己插进来的附属行（`  ⎿  Loaded CLAUDE.md`）一样：记号在第 3 格、文字在第 6 格，上下才对齐。
     * 只断言交给终端排版的参数；实际截成什么样由 Claude Code 的排版定。
     */
    @Test
    fun `有说明时说明一行、命令缩进到下一行，两行都不超过九成五；说明很长也不挤掉命令；没有说明时只有命令一行`() {
        val layout = { input: String ->
            run(
                """
                const m = await loadMod();
                await m.start();
                const tree = await m.render("ToolUse", { ...bash("A"), input: $input }, { viewport: { columns: 91, rows: 40 } });
                const text = (node) => (typeof node === "string" ? node : (node?.children ?? []).map(text).join(""));
                // 每一行：[宽度, 各段 [收缩权重, 文字]]
                const row = (box) => [box.props.width, box.children.filter(Boolean).map((part) => [part.props.flexShrink, text(part)])];
                report(tree.props.flexDirection === "column" ? tree.children.map(row) : [row(tree)]);
                """,
            )
        }
        val long = "y".repeat(100)
        val done = """[0,"  ✓"]"""
        assertEquals(
            "说明短、命令长",
            """[[86,[[0,"⏺ "],[1,"Clean build output"],$done]],[86,[[0,"  "],[0,"·  "],[1,"$long"]]]]""",
            layout("""{ command: "$long", description: "Clean build output" }"""),
        )
        val han = "清".repeat(35)
        assertEquals(
            "说明很长",
            """[[86,[[0,"⏺ "],[1,"$han"],$done]],[86,[[0,"  "],[0,"·  "],[1,"$long"]]]]""",
            layout("""{ command: "$long", description: "$han" }"""),
        )
        assertEquals("没有说明", """[[86,[[0,"⏺ "],[1,"rm -rf build"],$done]]]""", layout("""{ command: "rm -rf build" }"""))
    }

    /**
     * 连成一串时命令那行接着画连线：第一行和中间行后面还有调用，命令行开头画 │；最后一行和单独一次调用后面没有，只缩进。
     * 新的调用接上来时，原来最后一行的命令行补上 │。
     */
    @Test
    fun `命令那行的连线：第一行和中间行画 │ 接下去，最后一行和单独一次只缩进，接上新调用后补上 │`() {
        val out = run(
            """
            const m = await loadMod();
            m.world.transcript = [said("solo"), ran("S"), said("go"), ran("first", "A", "B")];
            await m.start();
            const text = (node) => (typeof node === "string" ? node : (node?.children ?? []).map(text).join(""));
            const gutter = async (id) => {
              const tree = await m.render("ToolUse", { ...bash(id), input: { command: "ls", description: "List" } });
              return text(tree.children[1].children[0]);
            };
            const before = [await gutter("S"), await gutter("first"), await gutter("A"), await gutter("B")];
            m.world.transcript = [said("solo"), ran("S"), said("go"), ran("first", "A", "B", "C")];
            await m.call("C");
            await settle();
            report([before, await gutter("B"), await gutter("C")]);
            """,
        )
        // 单独一次、第一行、中间行、最后一行；接上 C 之后原来的最后一行 B 补上 │，C 成了最后一行
        assertEquals("""[["  ","│ ","│ ","  "],"│ ","  "]""", out)
    }

    /**
     * JetBrains 终端调亮太暗的字时，整段同色文字里有 ├ └ 就整段不调；连线和文字连成一段时，刚画出的最后一行比别的暗。
     * 连线单独上色，后面的空格不上色，文字那段就和连线断开：中间行（├）和最后一行（└）各查一遍。
     */
    @Test
    fun `连线后面的空格不上色，中间行和最后一行的连线都和文字断开`() {
        val out = run(
            """
            const m = await loadMod();
            m.world.transcript = [said("go"), ran("first", "A", "B")];
            await m.start();
            const rows = [];
            for (const id of ["A", "B"]) {
              const lead = (await m.render("ToolUse", bash(id))).children[0].children[0];
              rows.push([lead.props.color ?? null, lead.children.map((c) => typeof c === "string" ? ["plain", c] : [c.props.color, c.children.join("")])]);
            }
            report(rows);
            """,
        )
        assertEquals("""[[null,[["inactive","├"],["plain"," "]]],[null,[["inactive","└"],["plain"," "]]]]""", out)
    }

    /** 没写说明时这一行只写命令，同样是次要文字的灰，后面不再跟一遍。 */
    @Test
    fun `没有说明的终端命令只写命令，用次要文字的灰`() {
        val out = run(
            """
            const m = await loadMod();
            await m.start();
            const tree = await m.render("ToolUse", { ...bash("A"), input: { command: "rm -rf build" } });
            const label = tree.children[1].children[0];
            report([label.props.color, label.props.dimColor ?? null, label.children.filter((c) => c !== "")]);
            """,
        )
        assertEquals("""["inactive",null,["rm -rf build"]]""", out)
    }

    /** 旧版 Claude Code 也加载 mod（2.1.286 起），但读记录要用的接口还没有：不够新、问不到版本时一律照原样，也不去读记录。 */
    @Test
    fun `Claude Code 低于 2_1_327 或问不到版本时，调用、组、结果都照原样画，也不读记录；正好 2_1_327 时折叠`() {
        val scenario = { version: String ->
            run(
                """
                const m = await loadMod({ version: $version });
                m.world.transcript = [said("go"), ran("A")];
                await m.start();
                await m.call("A");
                await settle();
                const shown = (tree) => tree === NATIVE ? "native" : "folded";
                report([
                  shown(await m.render("ToolUse", bash("A"))),
                  shown(await m.render("ToolGroup", { calls: [bash("A")] })),
                  shown(await m.render("ToolResult", { tool: "Bash" })),
                  m.world.reads > 0,
                ]);
                """,
            )
        }
        assertEquals("2.1.326", """["native","native","native",false]""", scenario("\"2.1.326\""))
        assertEquals("问不到版本", """["native","native","native",false]""", scenario("null"))
        assertEquals("2.1.327", """["folded","folded","folded",true]""", scenario("\"2.1.327\""))
    }

    @Test
    fun `版本只问一次；还没问到时调用照常进行，不等它`() {
        assertEquals(
            """[true,1]""",
            run(
                """
                const m = await loadMod();
                m.world.versionGate = deferred();
                m.start();
                const done = await Promise.race([m.call("A").then(() => true), settle().then(() => false)]);
                m.world.versionGate.resolve();
                await settle();
                await m.render("ToolUse", bash("A"));
                await m.render("ToolGroup", { calls: [bash("A")] });
                report([done, m.world.versionAsked]);
                """,
            ),
        )
    }

    private fun run(body: String): String {
        val dir = tmp.newFolder()
        File(dir, "package.json").writeText("""{ "type": "module" }""")
        File(dir, "fold.js").writeText(File(FOLD).readText())
        File(dir, "display.js").writeText(File(FOLD).resolveSibling("display.js").readText())
        File(dir, "register.mjs").writeText(File(REGISTER).readText())
        File(dir, "harness.mjs").writeText(
            requireNotNull(javaClass.getResource("/tool-fold/harness.mjs")) { "缺 tool-fold/harness.mjs" }.readText(),
        )
        val harness = File(dir, "run.mjs").apply {
            writeText(
                "import { bash, createStore, deferred, loadMod, NATIVE, ran, results, said, settle } from \"./harness.mjs\";\n" +
                    "const report = (value) => console.log(JSON.stringify(value));\n" + body + "\n",
            )
        }
        val process = ProcessBuilder(node(), harness.absolutePath).directory(dir).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "tool-fold-hooks-test-output", isDaemon = true) {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
        }
        val finished = process.waitFor(20, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(2_000)
        val text = output.toString().trim()
        assertEquals("node 没有在 20 秒内结束：$text", true, finished)
        assertEquals("node 退出码非 0：$text", 0, process.exitValue())
        return text
    }

    private fun node(): String = File("/opt/homebrew/bin/node").takeIf { it.canExecute() }?.absolutePath ?: "node"

    private companion object {
        const val FOLD = "src/main/claude-mods/imux-tool-fold/hooks/fold.js"
        const val REGISTER = "src/main/claude-mods/imux-tool-fold/hooks/register.ts"
    }
}
