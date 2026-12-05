package com.github.izerui.imux.settings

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

    /** 引导词里提到的全部工具名：新增工具会自动纳入检查。 */
    private fun toolNames(text: String): Set<String> =
        Regex("""`([a-z]+(?:_[a-z]+)+)`""").findAll(text).map { it.groupValues[1] }.toSet()

    @Test
    fun `索引引导按问题选工具并将关系用于工作范围判断`() {
        for (ideaMcp in listOf(false, true)) {
            for (worker in listOf(false, true)) {
                val role = if (worker) GuidanceRole.WORKER else GuidanceRole.INVESTIGATOR
                val zh = agentGuidance(true, ideaMcp, true, role)!!
                val en = agentGuidance(false, ideaMcp, true, role)!!
                // 这两句被读成「先用文字搜索」「可以不用」，已删去，由「什么时候用哪个」一节取代。
                assertFalse(zh.contains("先用可用的搜索工具找到候选"))
                assertFalse(en.contains("use available search tools to find candidates first"))
                assertFalse(zh.contains("不必固定顺序或全部调用"))
                assertFalse(en.contains("without a fixed order or a requirement to use them all"))
                assertTrue(zh.contains("不代表当前路径一定执行它"))
                assertTrue(en.contains("does not prove the current path executes it"))
                assertTrue(zh.contains("异常退出时是否遗漏"))
                assertTrue(en.contains("whether exceptional exits skip cleanup"))
                assertTrue(zh.contains("无关分支不必展开"))
                assertTrue(en.contains("unrelated branches need not be expanded"))
                assertTrue(zh.contains("未列出不代表不存在"))
                assertTrue(en.contains("Their absence does not prove there are none"))
                if (worker) {
                    assertTrue(zh.contains("确定需要检查、修改或验证的范围"))
                    assertTrue(en.contains("determine what to inspect, change or verify"))
                } else {
                    assertTrue(zh.contains("确定需要核查的范围"))
                    assertTrue(en.contains("determine what to investigate"))
                    assertFalse(zh.contains("确定需要检查、修改或验证的范围"))
                    assertFalse(en.contains("determine what to inspect, change or verify"))
                }
            }
        }
    }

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
        assertFalse(enCodeOnly.contains("`idea` (IDEA MCP)"))
        assertTrue(enCodeOnly.contains("`imux_code`"))
        assertTrue(enCodeOnly.contains("## Map the chain"))
    }

    @Test
    fun `只挂 imux_code 时中文引导词不提任何 IDEA MCP 工具`() {
        for (tool in toolNames(zhIdeaOnly)) assertFalse(tool, zhCodeOnly.contains("`$tool`"))
        assertFalse(zhCodeOnly.contains("`idea`（IDEA MCP）"))
        assertTrue(zhCodeOnly.contains("`imux_code`"))
        assertTrue(zhCodeOnly.contains("## 摸清链路"))
    }

    @Test
    fun `只挂 IDEA MCP 时英文引导词不提 imux_code 也没有摸清链路一节`() {
        assertFalse(enIdeaOnly.contains("imux_code"))
        assertFalse(enIdeaOnly.contains("find_references"))
        assertFalse(enIdeaOnly.contains("call_hierarchy"))
        assertFalse(enIdeaOnly.contains("## Map the chain"))
        assertTrue(enIdeaOnly.contains("- `idea`"))
        assertTrue(enIdeaOnly.contains("## While editing"))
    }

    @Test
    fun `只挂 IDEA MCP 时中文引导词不提 imux_code 也没有摸清链路一节`() {
        assertFalse(zhIdeaOnly.contains("imux_code"))
        assertFalse(zhIdeaOnly.contains("find_references"))
        assertFalse(zhIdeaOnly.contains("call_hierarchy"))
        assertFalse(zhIdeaOnly.contains("## 摸清链路"))
        assertTrue(zhIdeaOnly.contains("- `idea`"))
        assertTrue(zhIdeaOnly.contains("## 改的时候"))
    }

    @Test
    fun `两组都挂时英文按看清、摸清链路、改、验证、排错的顺序排列，冷门能力放最后`() {
        val order = listOf(
            "## Which tool when",
            "## See the code clearly",
            "## Map the chain",
            "## While editing",
            "## After editing",
            "## When it fails at runtime",
            "## Use when the task calls for it",
        ).map(enFull::indexOf)
        assertTrue(order.toString(), order.all { it >= 0 })
        assertEquals(order.sorted(), order)
    }

    @Test
    fun `两组都挂时中文按看清、摸清链路、改、验证、排错的顺序排列，冷门能力放最后`() {
        val order = listOf(
            "## 什么时候用哪个", "## 看清代码", "## 摸清链路", "## 改的时候", "## 改完以后", "## 运行时出错",
            "## 用得上再用",
        ).map(zhFull::indexOf)
        assertTrue(order.toString(), order.all { it >= 0 })
        assertEquals(order.sorted(), order)
    }

    /** 节是按工具组合和角色取舍的，带编号就会断（只挂 IDEA MCP 时曾经从「2.」开始）。 */
    @Test
    fun `三种工具组合乘两种角色乘两种语言，十二份引导词的节标题都不带编号`() {
        val numbered = Regex("""(?m)^## \d""")
        val all = buildList {
            for (chinese in listOf(false, true)) for (role in GuidanceRole.entries) {
                add(agentGuidance(chinese, ideaMcp = true, codeTools = true, role = role)!!)
                add(agentGuidance(chinese, ideaMcp = true, codeTools = false, role = role)!!)
                add(agentGuidance(chinese, ideaMcp = false, codeTools = true, role = role)!!)
            }
        }
        assertEquals(12, all.size)
        for (text in all) assertFalse(
            text.lineSequence().first { it.startsWith("## ") },
            numbered.containsMatchIn(text)
        )
    }

    // endregion

    // region 只查不改的角色

    @Test
    fun `MCP初步定位和细读实现的引导按语言角色注入并随查代码开关关闭`() {
        for (zh in listOf(true, false)) for (idea in listOf(true, false)) for (role in GuidanceRole.entries) {
            val text = agentGuidance(zh, idea, true, role)!!
            val rule =
                if (zh) "先用这组 MCP 工具快速找到相关声明" else "start with these MCP tools to quickly locate relevant declarations"
            // 干活的「改前先查用法」只在「什么时候用哪个」里讲一次，摸清链路一节不再重复。
            val editing = if (zh) "动手改一个已有的函数" else "Before you change an existing function"
            val reviewing = if (zh) "先查改动涉及的函数、类、字段被谁在用" else "trace who uses the functions, classes and fields it touches"
            assertTrue(text.contains(rule))
            val intro = text.substringBefore("\n## ")
            assertTrue(intro.contains(if (zh) "比单靠文本搜索更快" else "faster than text search alone"))
            assertTrue(intro.contains(if (zh) "把相关实现仔细读完整" else "read the relevant implementations carefully and in full"))
            assertEquals(role == GuidanceRole.WORKER, text.contains(editing))
            if (role == GuidanceRole.WORKER) assertEquals("改前先查用法只讲一次", text.indexOf(editing), text.lastIndexOf(editing))
            assertEquals(role == GuidanceRole.INVESTIGATOR, text.contains(reviewing))
            assertFalse(agentGuidance(zh, idea, false, role).orEmpty().contains(rule))
        }
    }

    @Test
    fun `中英文工具引导保留空结果和实际实现的核实说明`() {
        for (zh in listOf(true, false)) for (idea in listOf(true, false)) for (role in GuidanceRole.entries) {
            val text = agentGuidance(zh, idea, true, role)!!
            assertTrue(text.contains(if (zh) "不能直接说没人用" else "not that the code is unused"))
            assertTrue(text.contains(if (zh) "具体落到哪个实现" else "inspect the receiver"))
        }
    }

    @Test
    fun `验证说明只进入开启 IDEA MCP 的工作角色且不再重复结论段`() {
        for (zh in listOf(true, false)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                val text = agentGuidance(zh, idea, code, role)!!
                val verify = if (zh) "## 改完以后" else "## After editing"
                assertEquals(idea && role == GuidanceRole.WORKER, text.contains(verify))
                assertFalse(text.contains(if (zh) "## 核对结论" else "## Check the conclusion"))
                if (idea && role == GuidanceRole.WORKER) {
                    val section = text.substringAfter(verify).substringBefore("\n## ")
                    assertTrue(section.contains(if (zh) "从实际入口核对最终结果" else "verify the final result through the entry point"))
                    assertTrue(section.contains(if (zh) "测试断言实际覆盖了哪些路径" else "which paths the test assertions actually cover"))
                }
                if (role == GuidanceRole.INVESTIGATOR) {
                    assertFalse(text.contains(if (zh) "留下能重复验证的回归案例" else "Keep the regression case reproducible"))
                    assertFalse(text.contains(if (zh) "当前运行环境是否已经用上改动" else "whether the running environment has the change"))
                }
            }
        }
    }

    @Test
    fun `只查不改的英文引导词在三种工具组合下都写明不改和判断标准，不提任何会改动状态的工具，也不说可以写文件`() {
        for ((ideaMcp, codeTools) in listOf(true to true, true to false, false to true)) {
            val text = investigator(chinese = false, ideaMcp, codeTools)
            assertTrue(text.contains("This time you only investigate."))
            assertTrue(text.contains("read-only scope"))
            assertFalse("只查不改的不能被告知可以写文件", text.contains("writing and editing files"))
            for (tool in changingTools) assertFalse("$tool ($ideaMcp, $codeTools)", text.contains("`$tool`"))
            assertFalse(text.contains("## While editing"))
            assertFalse(text.contains("## After editing"))
            assertFalse(text.contains("## When it fails at runtime"))
            assertFalse(text.contains("## Use when the task calls for it"))
            assertFalse(text.contains("Before editing, spend effort"))
        }
    }

    @Test
    fun `只查不改的中文引导词在三种工具组合下都写明不改和判断标准，不提任何会改动状态的工具，也不说可以写文件`() {
        for ((ideaMcp, codeTools) in listOf(true to true, true to false, false to true)) {
            val text = investigator(chinese = true, ideaMcp, codeTools)
            assertTrue(text.contains("你这次只查不改。"))
            assertTrue(text.contains("只读范围"))
            assertFalse("只查不改的不能被告知可以写文件", text.contains("读写和编辑文件"))
            for (tool in changingTools) assertFalse("$tool ($ideaMcp, $codeTools)", text.contains("`$tool`"))
            assertFalse(text.contains("## 改的时候"))
            assertFalse(text.contains("## 改完以后"))
            assertFalse(text.contains("## 运行时出错"))
            assertFalse(text.contains("## 用得上再用"))
            assertFalse(text.contains("改代码之前，力气花在"))
        }
    }

    @Test
    fun `会改动状态的工具名在干活的引导词里确实出现，上面两条全称断言不会恒真`() {
        assertTrue(toolNames(enFull).containsAll(changingTools))
        assertTrue(toolNames(zhFull).containsAll(changingTools))
    }

    // endregion

    // region 语言

    @Test
    fun `简中和繁中用中文，其余各语言用英文`() {
        val zh = agentGuidance(chinese = true, ideaMcp = true, codeTools = true)
        val en = agentGuidance(chinese = false, ideaMcp = true, codeTools = true)
        assertEquals(zh, agentGuidanceForLanguage(PluginLanguage.SIMPLIFIED_CHINESE, true, true))
        assertEquals(zh, agentGuidanceForLanguage(PluginLanguage.TRADITIONAL_CHINESE, true, true))
        for (language in PluginLanguage.entries - setOf(
            PluginLanguage.SIMPLIFIED_CHINESE,
            PluginLanguage.TRADITIONAL_CHINESE
        )) {
            assertEquals(language.name, en, agentGuidanceForLanguage(language, true, true))
        }
    }

    @Test
    fun `设置按当前语言、工具组合和角色取引导词`() {
        val settings = ImuxSettings()
        settings.setLanguage(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals(
            zhCodeOnly,
            settings.agentGuidance(ideaMcp = false, capabilities = setOf(GuidanceCapability.CODE_TOOLS))
        )
        assertEquals(
            investigator(chinese = true, ideaMcp = true, codeTools = true),
            settings.agentGuidance(
                ideaMcp = true,
                capabilities = setOf(GuidanceCapability.CODE_TOOLS),
                role = GuidanceRole.INVESTIGATOR
            ),
        )
        settings.setLanguage(PluginLanguage.ENGLISH)
        assertEquals(enIdeaOnly, settings.agentGuidance(ideaMcp = true, capabilities = emptySet()))
    }

    // endregion

    // region IDEA MCP 各节

    @Test
    fun `中文和英文都把看代码的工具放在看清一节，数据库、解释器、自定义检查单独放在用得上再用`() {
        for ((text, look, onDemand) in listOf(
            Triple(enIdeaOnly, "## See the code clearly", "## Use when the task calls for it"),
            Triple(zhIdeaOnly, "## 看清代码", "## 用得上再用"),
        )) {
            val lookAt = text.indexOf(look)
            val onDemandAt = text.indexOf(onDemand)
            assertTrue(lookAt >= 0 && onDemandAt > lookAt)
            // 「什么时候用哪个」一节在前面也会点到其中几个，所以按节取文字比对，不用第一次出现的位置。
            val lookSection = text.substring(lookAt, onDemandAt)
            val onDemandSection = text.substring(onDemandAt)
            // 按名字找符号只在「什么时候用哪个」里讲，看清一节不再重复。
            assertFalse("search_symbol", lookSection.contains("`search_symbol`"))
            assertTrue("search_symbol", text.substring(0, lookAt).contains("`search_symbol`"))
            for (tool in listOf(
                "get_symbol_info",
                "read_file",
                "analyze_calls",
                "get_project_modules",
                "get_all_open_file_paths"
            )) {
                assertTrue(tool, lookSection.contains("`$tool`"))
            }
            for (tool in listOf("execute_sql_query", "configure_python_interpreter", "run_inspection_kts")) {
                assertTrue(tool, onDemandSection.contains("`$tool`"))
                assertFalse(tool, lookSection.contains("`$tool`"))
            }
        }
    }

    // region 什么时候用哪个

    @Test
    fun `挂了代码工具时干活的和只查不改的各自拿到设计交底一条`() {
        fun check(chinese: Boolean, ideaMcp: Boolean, role: GuidanceRole, expected: String, previous: String) {
            val text = agentGuidance(chinese, ideaMcp, true, role)!!
            val lines = priorities(text, chinese).lines()
            val previousIndex = lines.indexOfFirst { it.startsWith(previous) }
            assertTrue("前一条存在", previousIndex >= 0)
            assertEquals(expected, lines.getOrNull(previousIndex + 1))
            assertEquals("设计交底只讲一次", 1, Regex("`design_brief`").findAll(text).count())
        }
        for (ideaMcp in listOf(false, true)) {
            check(true, ideaMcp, GuidanceRole.WORKER,
                "- 改动已有代码或新增和已有某某同类的功能之前：用 `$CODE_TOOLS_SERVER` 的 `design_brief` 领一份设计交底，按系统已有的方式扩展（照参照例子写、在登记处登记），不要在出错处加条件分支绕过。交底说没发现设计时，照常做。",
                "- 动手改一个已有的函数")
            check(false, ideaMcp, GuidanceRole.WORKER,
                "- Before changing existing code or adding something similar to what already exists: `design_brief` from `$CODE_TOOLS_SERVER`, then extend the existing design the way it is already done (follow the reference implementation, register where siblings are registered) instead of adding a conditional branch where the problem shows. If it finds no design, proceed as usual.",
                "- Before you change an existing function")
            check(true, ideaMcp, GuidanceRole.INVESTIGATOR,
                "- 审查改动时：对改动涉及的代码用 `design_brief` 领一份设计交底，检查改动是否顺着已有设计扩展，而不是用条件分支绕过。",
                "- 判断一处改动影响多大")
            check(false, ideaMcp, GuidanceRole.INVESTIGATOR,
                "- When reviewing a change: `design_brief` on the code it touches, to check whether the change extends the existing design rather than working around it with conditional branches.",
                "- Before judging how far a change reaches")
        }
    }

    @Test
    fun `没挂代码工具时引导词不提设计交底`() {
        assertFalse(zhIdeaOnly.contains("design_brief"))
        assertFalse(enIdeaOnly.contains("design_brief"))
        assertFalse(investigator(true, true, false).contains("design_brief"))
        assertFalse(investigator(false, true, false).contains("design_brief"))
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
    fun `干活的中文引导词紧接开头讲什么时候用哪个，找名字、看大纲、改前、改名、改完各有一条`() {
        val section = priorities(zhFull, chinese = true)
        assertTrue(zhFull.indexOf("## 什么时候用哪个") < zhFull.indexOf("## 看清代码"))
        assertTrue("找名字", section.contains("想知道某个函数、类、字段定义在哪、叫这个名字的有几个：用 `idea` 的 `search_symbol`"))
        assertTrue("看大纲", section.contains("打开一个不熟或较长的文件：先用 `imux_code` 的 `file_outline`"))
        assertTrue("改前", section.contains("动手改一个已有的函数、方法、类或字段之前（改名、加减参数、改返回值、改行为、删除、改字段的含义）：用 `imux_code` 的 `find_references`、`call_hierarchy`、`type_hierarchy`"))
        assertTrue("改名", section.contains("要给一个函数、类、字段或变量改名：用 `idea` 的 `rename_refactoring`"))
        assertTrue("改完", section.contains("改完代码、准备告诉用户做完了之前：用 `idea` 的 `lint_files` 查改过的文件，改动牵涉其他文件时再用 `build_project`"))
    }

    @Test
    fun `干活的英文引导词紧接开头讲什么时候用哪个，找名字、看大纲、改前、改名、改完各有一条`() {
        val section = priorities(enFull, chinese = false)
        assertTrue(enFull.indexOf("## Which tool when") < enFull.indexOf("## See the code clearly"))
        assertTrue("找名字", section.contains("To find where a function, class or field is defined, or how many things share a name: `search_symbol` from `idea`"))
        assertTrue("看大纲", section.contains("When you open an unfamiliar or long file: `file_outline` from `imux_code`"))
        assertTrue("改前", section.contains("Before you change an existing function, method, class or field (renaming it, adding or removing parameters, changing its return value or behavior, deleting it, or changing what a field means): `find_references`, `call_hierarchy` and `type_hierarchy` from `imux_code`"))
        assertTrue("改名", section.contains("To rename a function, class, field or variable: `rename_refactoring` from `idea`"))
        assertTrue("改完", section.contains("After changing code and before telling the user it is done: `lint_files` from `idea` on the changed files, and `build_project` when the change reaches other files"))
    }

    /** 「改签名」「共享状态」要智能体自己归类，它干活时想的是「给这个函数加个参数」，对不上号。 */
    @Test
    fun `两种角色两种语言的什么时候用哪个一节，都不用签名、共享状态这类要自己归类的说法`() {
        for (role in GuidanceRole.entries) {
            val zh = priorities(agentGuidance(true, true, true, role)!!, chinese = true)
            val en = priorities(agentGuidance(false, true, true, role)!!, chinese = false)
            assertTrue("$role 中文取到了这一节", zh.contains("先用 IDE"))
            assertTrue("$role 英文取到了这一节", en.contains("use the IDE first"))
            assertFalse("$role 中文", zh.contains("签名") || zh.contains("共享状态"))
            assertFalse("$role 英文", en.contains("signature") || en.contains("shared state"))
        }
    }

    @Test
    fun `只查不改的什么时候用哪个讲判断影响、认定错误、按规矩检查，不讲改前、改名、改完`() {
        val zh = priorities(investigator(chinese = true, ideaMcp = true, codeTools = true), chinese = true)
        val en = priorities(investigator(chinese = false, ideaMcp = true, codeTools = true), chinese = false)
        assertTrue(zh.contains("判断一处改动影响多大、或认定某段代码没人用之前"))
        assertTrue(en.contains("Before judging how far a change reaches, or concluding that code is unused"))
        assertTrue(zh.contains("认定某处有错之前：用 `idea` 的 `lint_files`"))
        assertTrue(en.contains("Before claiming that something is an error: `lint_files` from `idea`"))
        assertTrue(zh.contains("`run_inspection_kts`，只支持 Java 和 Kotlin，一次查一个文件"))
        assertTrue(en.contains("`run_inspection_kts`; Java and Kotlin only, one file per run"))
        assertFalse(zh.contains("动手改") || zh.contains("改名：") || zh.contains("改完代码"))
        assertFalse(en.contains("Before you change") || en.contains("To rename") || en.contains("After changing code"))
    }

    @Test
    fun `只挂 IDEA MCP 时改前那条换成 IDEA 的调用分析，只挂 imux_code 时不列 IDEA 的几条`() {
        val zhIdea = priorities(zhIdeaOnly, chinese = true)
        val enIdea = priorities(enIdeaOnly, chinese = false)
        assertTrue(zhIdea.contains("用 `idea` 的 `analyze_calls` 查清谁调用它"))
        assertTrue(enIdea.contains("`analyze_calls` from `idea`, to see who calls it"))
        assertFalse(zhIdea.contains("file_outline"))
        assertFalse(enIdea.contains("file_outline"))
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
        for (chinese in listOf(false, true)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                val section = priorities(agentGuidance(chinese, idea, code, role)!!, chinese)
                val own = if (chinese) "找文件、读文件内容、搜一段文字、配置项、日志或注释，用你自带的工具更顺手。"
                    else "Your own tools are the better fit for finding files, reading file contents and searching for text"
                val fallback = if (chinese) "换回自带工具，并在结论里说明哪一步没能用 IDE 核实。"
                    else "fall back to your own tools and say in your conclusion which step the IDE could not confirm"
                assertTrue("$chinese $role $idea $code 放手", section.contains(own))
                assertTrue("$chinese $role $idea $code 退路", section.contains(fallback))
                count++
            }
        }
        assertEquals(12, count)
    }

    /** 三个 CLI 共用一份引导词：点了某一家自带工具或扩展的名字，另外两家读到就对不上。 */
    @Test
    fun `十二份引导词都不点任何一家 CLI 自带工具或扩展的名字`() {
        val names = listOf("grep", "Grep", "ripgrep", "`rg`", "Glob", "pi-lens", "Claude", "Codex")
        var count = 0
        for (chinese in listOf(false, true)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                val text = agentGuidance(chinese, idea, code, role)!!
                for (name in names) assertFalse("$chinese $role $idea $code 提到了 $name", text.contains(name))
                count++
            }
        }
        assertEquals(12, count)
    }

    // endregion

    @Test
    fun `英文 IDEA MCP 提示词省略安全规则段落`() {
        assertFalse(enIdeaOnly.contains("## Safety"))
        assertFalse(enFull.contains("## Safety"))
    }

    @Test
    fun `中文 IDEA MCP 提示词省略安全规则段落`() {
        assertFalse(zhIdeaOnly.contains("## 安全规则"))
        assertFalse(zhFull.contains("## 安全规则"))
    }

    // endregion

    @Test
    fun `大纲之后提示细读相关实现，局部仍不清楚时通读文件`() {
        for (role in GuidanceRole.entries) for (idea in listOf(false, true)) {
            assertTrue(agentGuidance(true, idea, true, role)!!.contains("读完局部仍拿不准它们怎样配合，就通读这个文件"))
            assertTrue(
                agentGuidance(
                    false,
                    idea,
                    true,
                    role
                )!!.contains("their interaction is still unclear, read the whole file")
            )
        }
    }

    @Test
    fun `只读职责和证据缺口说明按角色注入开头`() {
        for (zh in listOf(false, true)) for (role in GuidanceRole.entries) {
            for ((idea, code) in listOf(true to true, true to false, false to true)) {
                val intro = agentGuidance(zh, idea, code, role)!!.substringBefore("\n## ")
                assertEquals(
                    role == GuidanceRole.INVESTIGATOR,
                    intro.contains(if (zh) "只读范围" else "read-only scope")
                )
                assertEquals(
                    role == GuidanceRole.INVESTIGATOR,
                    intro.contains(if (zh) "证据不足的地方要说明" else "Explain where the evidence is insufficient")
                )
            }
        }
    }
}
