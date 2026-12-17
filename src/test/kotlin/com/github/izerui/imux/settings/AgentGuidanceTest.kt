package com.github.izerui.imux.settings

import com.github.izerui.imux.model.McpToolListing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGuidanceTest {
    private val enFull = agentGuidance(chinese = false, ideaMcp = true, codeTools = true)!!
    private val zhFull = agentGuidance(chinese = true, ideaMcp = true, codeTools = true)!!
    private val enCodeOnly = agentGuidance(chinese = false, ideaMcp = false, codeTools = true)!!
    private val zhCodeOnly = agentGuidance(chinese = true, ideaMcp = false, codeTools = true)!!
    private val enIdeaOnly = agentGuidance(chinese = false, ideaMcp = true, codeTools = false)!!
    private val zhIdeaOnly = agentGuidance(chinese = true, ideaMcp = true, codeTools = false)!!

    private fun investigator(chinese: Boolean, ideaMcp: Boolean, codeTools: Boolean) =
        agentGuidance(chinese, ideaMcp, codeTools, GuidanceRole.INVESTIGATOR)!!

    /** 三种工具组合乘两种角色乘两种语言，共十二份。 */
    private fun all12(): List<Triple<String, String, String>> = buildList {
        for (chinese in listOf(false, true)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                add(Triple("chinese=$chinese role=$role idea=$idea code=$code", agentGuidance(chinese, idea, code, role)!!, if (chinese) "zh" else "en"))
            }
        }
    }

    /** 只属于 IDEA MCP 的工具名：没挂 IDEA MCP 时一个都不能出现。 */
    private val ideaOnlyTools = listOf(
        "rename_refactoring", "build_project", "lint_files", "xdebug_set_breakpoint", "execute_sql_query",
        "search_symbol", "get_symbol_info", "analyze_calls", "reformat_file",
    )

    /**
     * 会改动项目或外部状态的 IDEA 工具：只查不改的角色一个都不能听到。
     * `run_inspection_kts` 不在其中：它只编译一段检查脚本并分析指定文件，不写文件；审查时按项目规矩检查改动正要用它。
     */
    private val changingTools = listOf(
        "rename_refactoring", "reformat_file", "build_project", "execute_run_configuration", "execute_sql_query",
        "xdebug_set_breakpoint", "xdebug_start_debugger_session", "xdebug_control_session",
        "configure_python_interpreter",
    )

    private fun priorities(text: String, chinese: Boolean): String =
        text.substringAfter(if (chinese) "## 什么时候用哪个" else "## Which tool when", "").substringBefore("\n## ")

    private fun section(text: String, header: String): String = text.substringAfter(header, "").substringBefore("\n## ")

    /** 引导词里提到的全部工具名：新增工具会自动纳入检查。 */
    private fun toolNames(text: String): Set<String> =
        Regex("""`([a-z]+(?:_[a-z]+)+)`""").findAll(text).map { it.groupValues[1] }.toSet()

    // region 篇幅与写法

    /**
     * 参照 Claude Code 精简版、Codex、Pi、FreeHand 的官方提示词，引导词要精简：最长的一份（干活、两组都挂）
     * 中文不超过 1750 字、英文不超过 4000 个字符。重写前分别约 3400 字、7600 个字符；剩下的篇幅大半是工具名本身。
     * 复查时补回了两条精简中误删的规则（改了别处在用的东西连调用方一起查、改了返回值含义沿调用处查），上限随之放宽。
     */
    @Test
    fun `两组都挂的干活引导词中文和英文都控制在精简篇幅内`() {
        assertTrue("中文 ${zhFull.length}", zhFull.length <= 1750)
        assertTrue("英文 ${enFull.length}", enFull.length <= 4000)
    }

    /** 导航句（「下一节讲……」）和产品名单在官方提示词里都没有，只占字数。 */
    @Test
    fun `十二份引导词都不写导航句和 IDE 产品名单`() {
        for ((context, text, _) in all12()) {
            for (word in listOf("下一节", "后面各节", "next section", "sections after", "IntelliJ IDEA", "PyCharm", "WebStorm")) {
                assertFalse("$context 含 $word", text.contains(word))
            }
        }
    }

    /** 工具一开始就加载好（Claude alwaysLoad、Codex omit_tools_from、Pi exposure direct）：让它直接调用，别先搜一轮。 */
    @Test
    fun `十二份引导词都让模型直接调用工具`() {
        for ((context, text, lang) in all12()) {
            assertTrue(context, text.contains(if (lang == "zh") "直接调用" else "call them directly"))
        }
    }

    // endregion

    // region 工具组合

    @Test
    fun `两组工具都没挂时，干活的和只查不改的、中文和英文四种情形都不注入引导词`() {
        assertNull(agentGuidance(chinese = false, ideaMcp = false, codeTools = false))
        assertNull(agentGuidance(chinese = true, ideaMcp = false, codeTools = false))
        assertNull(agentGuidance(chinese = false, ideaMcp = false, codeTools = false, role = GuidanceRole.INVESTIGATOR))
        assertNull(agentGuidance(chinese = true, ideaMcp = false, codeTools = false, role = GuidanceRole.INVESTIGATOR))
    }

    @Test
    fun `IDEA MCP 部分的工具名能被提取到，下面两条全称断言不会恒真`() {
        assertTrue(toolNames(enIdeaOnly).containsAll(ideaOnlyTools))
        assertTrue(toolNames(zhIdeaOnly).containsAll(ideaOnlyTools))
    }

    @Test
    fun `只挂 imux_code 时英文引导词不提任何 IDEA MCP 工具`() {
        for (tool in toolNames(enIdeaOnly)) assertFalse(tool, enCodeOnly.contains("`$tool`"))
        assertFalse(enCodeOnly.contains("`idea`"))
        assertTrue(enCodeOnly.contains("`imux_code`"))
        assertTrue(enCodeOnly.contains("## Map the chain"))
    }

    @Test
    fun `只挂 imux_code 时中文引导词不提任何 IDEA MCP 工具`() {
        for (tool in toolNames(zhIdeaOnly)) assertFalse(tool, zhCodeOnly.contains("`$tool`"))
        assertFalse(zhCodeOnly.contains("`idea`"))
        assertTrue(zhCodeOnly.contains("`imux_code`"))
        assertTrue(zhCodeOnly.contains("## 摸清链路"))
    }

    @Test
    fun `只挂 IDEA MCP 时英文引导词不提 imux_code 也没有摸清链路一节`() {
        assertFalse(enIdeaOnly.contains("imux_code"))
        assertFalse(enIdeaOnly.contains("find_references"))
        assertFalse(enIdeaOnly.contains("call_hierarchy"))
        assertFalse(enIdeaOnly.contains("file_outline"))
        assertFalse(enIdeaOnly.contains("## Map the chain"))
        assertTrue(enIdeaOnly.contains("- `idea`"))
        assertTrue(enIdeaOnly.contains("## After editing"))
    }

    @Test
    fun `只挂 IDEA MCP 时中文引导词不提 imux_code 也没有摸清链路一节`() {
        assertFalse(zhIdeaOnly.contains("imux_code"))
        assertFalse(zhIdeaOnly.contains("find_references"))
        assertFalse(zhIdeaOnly.contains("call_hierarchy"))
        assertFalse(zhIdeaOnly.contains("file_outline"))
        assertFalse(zhIdeaOnly.contains("## 摸清链路"))
        assertTrue(zhIdeaOnly.contains("- `idea`"))
        assertTrue(zhIdeaOnly.contains("## 改完以后"))
    }

    @Test
    fun `两组都挂时英文按什么时候用、摸清链路、改完以后、用得上再用的顺序排列`() {
        val order = listOf("## Which tool when", "## Map the chain", "## After editing", "## Use when needed").map(enFull::indexOf)
        assertTrue(order.toString(), order.all { it >= 0 })
        assertEquals(order.sorted(), order)
    }

    @Test
    fun `两组都挂时中文按什么时候用、摸清链路、改完以后、用得上再用的顺序排列`() {
        val order = listOf("## 什么时候用哪个", "## 摸清链路", "## 改完以后", "## 用得上再用").map(zhFull::indexOf)
        assertTrue(order.toString(), order.all { it >= 0 })
        assertEquals(order.sorted(), order)
    }

    /** 节是按工具组合和角色取舍的，带编号就会断（只挂 IDEA MCP 时曾经从「2.」开始）。 */
    @Test
    fun `三种工具组合乘两种角色乘两种语言，十二份引导词的节标题都不带编号`() {
        val numbered = Regex("""(?m)^## \d""")
        val all = all12()
        assertEquals(12, all.size)
        for ((context, text, _) in all) assertFalse(context, numbered.containsMatchIn(text))
    }

    // endregion

    // region 摸清链路

    /** 每一条都防一种实测出现过的误判，十二份里凡是挂了 imux_code 的都要有。 */
    @Test
    fun `挂了 imux_code 的中英文引导词都带下结论前的边界`() {
        for (zh in listOf(true, false)) for (idea in listOf(true, false)) for (role in GuidanceRole.entries) {
            val text = agentGuidance(zh, idea, true, role)!!
            val context = "zh=$zh idea=$idea role=$role"
            val rules = if (zh) listOf(
                "查到的位置要读完整再下判断",
                "调用关系不代表当前路径一定执行它",
                "不等于没人用",
                "落到哪个实现要看实际传入的对象",
                "异常退出会不会漏掉清理",
                "改了返回值或字段的含义，沿调用处查哪些地方还按旧意思处理",
                "`file_outline` 没列出的不代表不存在",
                "通读整个文件",
                "无关分支不必展开",
            ) else listOf(
                "Read the locations you find in full before concluding",
                "a call relationship does not prove the current path executes it",
                "not that the code is unused",
                "inspect the receiver before claiming which implementation runs",
                "whether exceptional exits skip the cleanup",
                "check the call sites for code that still assumes the old meaning",
                "What `file_outline` does not list may still exist",
                "read the whole file",
                "unrelated branches need not be expanded",
            )
            for (rule in rules) assertTrue("$context：$rule", text.contains(rule))
        }
    }

    @Test
    fun `摸清链路一节在两种语言下都随查代码开关出现，下结论前先查用法的那条只给只查不改的角色，按入口定范围的那条只给干活的`() {
        for (zh in listOf(true, false)) for (idea in listOf(true, false)) for (role in GuidanceRole.entries) {
            val header = if (zh) "## 摸清链路" else "## Map the chain"
            val reviewing = if (zh) "下结论前，先查清涉及的函数、类、字段被谁在用" else "Before concluding, trace who uses the functions, classes and fields involved"
            val text = agentGuidance(zh, idea, true, role)!!
            assertTrue(text.contains(header))
            assertEquals(role == GuidanceRole.INVESTIGATOR, text.contains(reviewing))
            val scope = if (zh) "要改时据此确定修改和验证的范围" else "when changing it, that sets what to change and verify"
            assertEquals("干活的按入口确定范围", role == GuidanceRole.WORKER, text.contains(scope))
            assertFalse(agentGuidance(zh, idea, false, role).orEmpty().contains(header))
        }
    }

    // endregion

    // region 改完以后

    @Test
    fun `验证一节只进入开启 IDEA MCP 的工作角色，中英文都要求看断言覆盖和从实际入口核对`() {
        for (zh in listOf(true, false)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                val text = agentGuidance(zh, idea, code, role)!!
                val header = if (zh) "## 改完以后" else "## After editing"
                assertEquals(idea && role == GuidanceRole.WORKER, text.contains(header))
                if (idea && role == GuidanceRole.WORKER) {
                    val verify = section(text, header)
                    assertTrue(verify.contains(if (zh) "测试断言实际覆盖了哪些路径" else "which paths the test assertions actually cover"))
                    assertTrue(verify.contains(if (zh) "从用户实际使用的入口核对最终结果" else "check the final result through the entry point the user actually uses"))
                    assertTrue(verify.contains(if (zh) "说清楚停在哪一步" else "say where you stopped"))
                    assertEquals("查用法结果里的 tests 只在挂了 imux_code 时提", code, verify.contains("`tests`"))
                }
            }
        }
    }

    // endregion

    // region 只查不改的角色

    @Test
    fun `只查不改的英文引导词在三种工具组合下都写明不改和证据缺口，不提任何会改动状态的工具`() {
        for ((ideaMcp, codeTools) in listOf(true to true, true to false, false to true)) {
            val text = investigator(chinese = false, ideaMcp, codeTools)
            val intro = text.substringBefore("\n## ")
            assertTrue(intro.contains("This time you only investigate."))
            assertTrue(intro.contains("read-only scope"))
            assertTrue(intro.contains("explain where the evidence is insufficient"))
            for (tool in changingTools) assertFalse("$tool ($ideaMcp, $codeTools)", text.contains("`$tool`"))
            assertFalse(text.contains("## After editing"))
        }
    }

    @Test
    fun `只查不改的中文引导词在三种工具组合下都写明不改和证据缺口，不提任何会改动状态的工具`() {
        for ((ideaMcp, codeTools) in listOf(true to true, true to false, false to true)) {
            val text = investigator(chinese = true, ideaMcp, codeTools)
            val intro = text.substringBefore("\n## ")
            assertTrue(intro.contains("你这次只查不改。"))
            assertTrue(intro.contains("只读范围"))
            assertTrue(intro.contains("证据不足的地方要说明"))
            for (tool in changingTools) assertFalse("$tool ($ideaMcp, $codeTools)", text.contains("`$tool`"))
            assertFalse(text.contains("## 改完以后"))
        }
    }

    @Test
    fun `干活的角色在两种语言下开头都不说只查不改`() {
        for (zh in listOf(true, false)) for ((idea, code) in listOf(true to true, true to false, false to true)) {
            val intro = agentGuidance(zh, idea, code, GuidanceRole.WORKER)!!.substringBefore("\n## ")
            assertFalse(intro.contains(if (zh) "只读范围" else "read-only scope"))
        }
    }

    @Test
    fun `会改动状态的工具名在干活的引导词里确实出现，上面两条全称断言不会恒真`() {
        assertTrue(toolNames(enFull).containsAll(changingTools))
        assertTrue(toolNames(zhFull).containsAll(changingTools))
    }

    @Test
    fun `只查不改且挂了 IDEA MCP 时，中英文都留下只读的看代码工具`() {
        for (zh in listOf(true, false)) {
            val text = investigator(zh, ideaMcp = true, codeTools = true)
            for (tool in listOf("get_symbol_info", "read_file", "get_project_modules", "get_all_open_file_paths")) {
                assertTrue("$zh $tool", text.contains("`$tool`"))
            }
        }
    }

    // endregion

    // region 语言

    @Test
    fun `简中和繁中用中文，其余各语言用英文`() {
        val zh = agentGuidance(chinese = true, ideaMcp = true, codeTools = true)
        val en = agentGuidance(chinese = false, ideaMcp = true, codeTools = true)
        assertEquals(zh, agentGuidanceForLanguage(PluginLanguage.SIMPLIFIED_CHINESE, true, true))
        assertEquals(zh, agentGuidanceForLanguage(PluginLanguage.TRADITIONAL_CHINESE, true, true))
        for (language in PluginLanguage.entries - setOf(PluginLanguage.SIMPLIFIED_CHINESE, PluginLanguage.TRADITIONAL_CHINESE)) {
            assertEquals(language.name, en, agentGuidanceForLanguage(language, true, true))
        }
    }

    @Test
    fun `设置按当前语言、工具组合和角色取引导词`() {
        val settings = ImuxSettings()
        settings.setLanguage(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals(zhCodeOnly, settings.agentGuidance(ideaMcp = false, capabilities = setOf(GuidanceCapability.CODE_TOOLS)))
        assertEquals(
            investigator(chinese = true, ideaMcp = true, codeTools = true),
            settings.agentGuidance(ideaMcp = true, capabilities = setOf(GuidanceCapability.CODE_TOOLS), role = GuidanceRole.INVESTIGATOR),
        )
        settings.setLanguage(PluginLanguage.ENGLISH)
        assertEquals(enIdeaOnly, settings.agentGuidance(ideaMcp = true, capabilities = emptySet()))
    }

    @Test
    fun `工具没全部直接给时，中英文各按工具搜索与命令两种说法改写`() {
        val search = agentGuidance(chinese = true, ideaMcp = true, codeTools = true, listing = McpToolListing.COMMON_THEN_SEARCH)!!
        assertTrue(search, search.contains("列表里没有的（`idea` 不常用的工具可能不在列表里），先用工具搜索按名字找出来再调用"))
        val command = agentGuidance(chinese = true, ideaMcp = true, codeTools = true, listing = McpToolListing.COMMON_THEN_COMMAND)!!
        assertTrue(command, command.contains("列表里有的（名为 `mcp__服务名__工具名`）直接调用；列表里没有的（`idea` 不常用的工具，以及没能放进列表的），在 bash 里"))
        val searchEn = agentGuidance(chinese = false, ideaMcp = true, codeTools = true, listing = McpToolListing.COMMON_THEN_SEARCH)!!
        assertTrue(searchEn, searchEn.contains("find it by name with tool search, then call it"))
        val commandEn = agentGuidance(chinese = false, ideaMcp = true, codeTools = true, listing = McpToolListing.COMMON_THEN_COMMAND)!!
        assertTrue(commandEn, commandEn.contains("are called from bash with the command in the MCP note"))
        listOf(search, command).forEach { assertFalse(it, it.contains("只看得到文字。工具已在你的列表里")) }
        listOf(searchEn, commandEn).forEach { assertFalse(it, it.contains("The tools are already in your list")) }
        // 设置这一层把它原样传下去；不传时是全部直接给
        val settings = ImuxSettings()
        settings.setLanguage(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals(search, settings.agentGuidance(ideaMcp = true, capabilities = setOf(GuidanceCapability.CODE_TOOLS), listing = McpToolListing.COMMON_THEN_SEARCH))
        assertTrue(settings.agentGuidance(ideaMcp = true, capabilities = setOf(GuidanceCapability.CODE_TOOLS))!!.contains("只看得到文字。工具已在你的列表里"))
    }

    @Test
    fun `没挂 idea 时两种只给常用的说法都退回全部在列表里`() {
        val all = agentGuidance(chinese = true, ideaMcp = false, codeTools = true)
        assertEquals(all, agentGuidance(chinese = true, ideaMcp = false, codeTools = true, listing = McpToolListing.COMMON_THEN_SEARCH))
        assertEquals(all, agentGuidance(chinese = true, ideaMcp = false, codeTools = true, listing = McpToolListing.COMMON_THEN_COMMAND))
    }

    // endregion

    // region 什么时候用哪个

    @Test
    fun `中英文工作与审查引导不再要求设计交底，四个代码工具随查代码开关出现`() {
        for ((context, text, _) in all12()) {
            assertFalse(context, text.contains("design_brief"))
            assertFalse(context, text.contains("设计交底"))
            assertFalse(context, text.contains("design brief", ignoreCase = true))
            val code = context.endsWith("code=true")
            for (tool in listOf("file_outline", "find_references", "call_hierarchy", "type_hierarchy")) {
                assertEquals("$context $tool", code, text.contains("`$tool`"))
            }
        }
    }

    /** 「什么时候用哪个」已经讲了的，后面各节不再重复；重复会拉长篇幅、冲淡重点。 */
    @Test
    fun `干活的中文和英文引导词里，按名字找符号和改名各只点名一次`() {
        assertEquals("中文 search_symbol", 1, Regex("`search_symbol`").findAll(zhFull).count())
        assertEquals("英文 search_symbol", 1, Regex("`search_symbol`").findAll(enFull).count())
        assertEquals("中文 rename_refactoring", 1, Regex("`rename_refactoring`").findAll(zhFull).count())
        assertEquals("英文 rename_refactoring", 1, Regex("`rename_refactoring`").findAll(enFull).count())
    }

    @Test
    fun `干活的中文引导词紧接开头讲什么时候用哪个，找名字、看大纲、查用法、改名、改完各有一条`() {
        val section = priorities(zhFull, chinese = true)
        assertTrue(zhFull.indexOf("## 什么时候用哪个") < zhFull.indexOf("## 摸清链路"))
        assertTrue("找名字", section.contains("找函数、类、字段定义在哪：`idea` 的 `search_symbol`"))
        assertTrue("看大纲", section.contains("想知道一个代码文件里有什么、要找的东西在哪几行：`imux_code` 的 `file_outline`"))
        assertTrue("查用法", section.contains("想知道某个函数、类或字段谁在用、谁调用、它调用谁、谁实现或继承它：`imux_code` 的 `find_references`、`call_hierarchy`（一次看几层）、`type_hierarchy`。只要需要这个答案就用，不管手头在做什么。"))
        assertTrue("改名", section.contains("改名：`idea` 的 `rename_refactoring`"))
        assertTrue("改完", section.contains("改完、说做完之前：`idea` 的 `lint_files` 查改过的文件，改了别处在用的东西就连调用方的文件一起查，牵涉其他文件时再 `build_project`"))
        assertTrue("改完的理由", section.contains("能查出通用工具查不出的编译和框架问题"))
    }

    @Test
    fun `干活的英文引导词紧接开头讲什么时候用哪个，找名字、看大纲、查用法、改名、改完各有一条`() {
        val section = priorities(enFull, chinese = false)
        assertTrue(enFull.indexOf("## Which tool when") < enFull.indexOf("## Map the chain"))
        assertTrue("找名字", section.contains("Finding where a function, class or field is defined: `search_symbol` from `idea`"))
        assertTrue("看大纲", section.contains("What a code file contains, and on which lines: `file_outline` from `imux_code`"))
        assertTrue("查用法", section.contains("Who uses or calls a function, class or field, what it calls, what implements or extends it: `find_references`, `call_hierarchy` (several levels at once) and `type_hierarchy` from `imux_code`. Use them whenever you need that answer, whatever the task."))
        assertTrue("改名", section.contains("Renaming: `rename_refactoring` from `idea`"))
        assertTrue("改完", section.contains("After changing code, before saying it is done: `lint_files` from `idea` on the changed files, plus the callers' files when you changed something used elsewhere, and `build_project` when the change reaches other files"))
        assertTrue("改完的理由", section.contains("they catch compiler and framework problems generic checkers miss"))
    }

    /** 「改签名」「共享状态」要智能体自己归类，它干活时想的是「给这个函数加个参数」，对不上号。 */
    @Test
    fun `两种角色两种语言的什么时候用哪个一节，都不用签名、共享状态这类要自己归类的说法`() {
        for (role in GuidanceRole.entries) {
            val zh = priorities(agentGuidance(true, true, true, role)!!, chinese = true)
            val en = priorities(agentGuidance(false, true, true, role)!!, chinese = false)
            assertTrue("$role 中文取到了这一节", zh.contains("`search_symbol`"))
            assertTrue("$role 英文取到了这一节", en.contains("`search_symbol`"))
            assertFalse("$role 中文", zh.contains("签名") || zh.contains("共享状态"))
            assertFalse("$role 英文", en.contains("signature") || en.contains("shared state"))
        }
    }

    @Test
    fun `只查不改的什么时候用哪个讲查用法、认定错误、按规矩检查，不讲改前、改名、改完`() {
        val zh = priorities(investigator(chinese = true, ideaMcp = true, codeTools = true), chinese = true)
        val en = priorities(investigator(chinese = false, ideaMcp = true, codeTools = true), chinese = false)
        assertTrue(zh.contains("想知道某个函数、类或字段谁在用、谁调用、它调用谁、谁实现或继承它：`imux_code` 的 `find_references`"))
        assertTrue(en.contains("Who uses or calls a function, class or field, what it calls, what implements or extends it: `find_references`"))
        assertTrue(zh.contains("认定某处有错之前：`idea` 的 `lint_files`"))
        assertTrue(en.contains("Before claiming something is an error: `lint_files` from `idea`"))
        assertTrue(zh.contains("`run_inspection_kts`（只支持 Java 和 Kotlin，一次一个文件）"))
        assertTrue(en.contains("`run_inspection_kts` from `idea` (Java and Kotlin only, one file per run)"))
        assertFalse(zh.contains("改一个已有的") || zh.contains("改名：") || zh.contains("改完、"))
        assertFalse(en.contains("Before changing") || en.contains("Renaming:") || en.contains("After changing code"))
    }

    @Test
    fun `只挂 IDEA MCP 时改前那条换成 IDEA 的调用分析并说明没定位到的含义，只挂 imux_code 时不列 IDEA 的几条`() {
        val zhIdea = priorities(zhIdeaOnly, chinese = true)
        val enIdea = priorities(enIdeaOnly, chinese = false)
        assertTrue(zhIdea.contains("`idea` 的 `analyze_calls`，查清谁调用它"))
        assertTrue(zhIdea.contains("`No callable symbol found` 是没定位到，不是没人调用"))
        assertTrue(enIdea.contains("`analyze_calls` from `idea`, to see who calls it"))
        assertTrue(enIdea.contains("`No callable symbol found` means it could not find the target, not that nothing calls it"))
        val zhCode = priorities(zhCodeOnly, chinese = true)
        val enCode = priorities(enCodeOnly, chinese = false)
        assertTrue(zhCode.contains("`find_references`"))
        assertTrue(enCode.contains("`find_references`"))
        assertFalse(zhCode.contains("`idea`"))
        assertFalse(enCode.contains("`idea`"))
    }

    @Test
    fun `三种工具组合乘两种角色乘两种语言，十二份都写明哪些事交给自带工具，以及 IDE 答不了时的退路`() {
        var count = 0
        for ((context, text, lang) in all12()) {
            val zh = lang == "zh"
            val section = priorities(text, zh)
            val own = if (zh) "找文件、读文件、搜文字、配置、日志或注释：用自带工具。" else "Finding files, reading files, searching text, configuration, logs or comments: use your own tools."
            val fallback = if (zh) "换回自带工具，并在结论里说明哪一步没用 IDE 核实。" else "fall back to your own tools and say in your conclusion which step the IDE could not confirm"
            assertTrue("$context 放手", section.contains(own))
            assertTrue("$context 退路", section.contains(fallback))
            count++
        }
        assertEquals(12, count)
    }

    /** 三个 CLI 共用一份引导词：点了某一家自带工具或扩展的名字，另外两家读到就对不上。 */
    @Test
    fun `十二份引导词都不点任何一家 CLI 自带工具或扩展的名字`() {
        val names = listOf("grep", "Grep", "ripgrep", "`rg`", "Glob", "pi-lens", "Claude", "Codex")
        var count = 0
        for ((context, text, _) in all12()) {
            for (name in names) assertFalse("$context 提到了 $name", text.contains(name))
            count++
        }
        assertEquals(12, count)
    }

    // endregion

    // region 用得上再用

    @Test
    fun `干活的中英文把看代码、调试、数据库、解释器、自定义检查放在用得上再用，不在前面重复按名字找符号`() {
        for ((text, header) in listOf(enIdeaOnly to "## Use when needed", zhIdeaOnly to "## 用得上再用")) {
            val more = section(text, header)
            assertFalse("search_symbol", more.contains("`search_symbol`"))
            for (tool in listOf(
                "get_symbol_info", "read_file", "get_project_modules", "get_all_open_file_paths", "reformat_file",
                "xdebug_set_breakpoint", "execute_sql_query", "configure_python_interpreter", "run_inspection_kts",
            )) {
                assertTrue(tool, more.contains("`$tool`"))
            }
        }
    }

    // endregion
}
