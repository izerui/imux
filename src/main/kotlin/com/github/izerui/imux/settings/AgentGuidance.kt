package com.github.izerui.imux.settings

import com.github.izerui.imux.model.McpToolListing

/** imux 自带的查用法、查调用链 MCP 服务名；提示词按名字提到它，服务端注册时也用它。 */
internal const val CODE_TOOLS_SERVER = "imux_code"

/**
 * 挂上某组工具后，引导词里要带上的那部分。由提供工具的功能自己声明（终端启动配置、副驾驶的凭证），
 * 终端和副驾驶只把声明交给 [agentGuidance]，不必认识具体的服务名。IDEA MCP 不在其中：它由设置直接决定。
 */
enum class GuidanceCapability {
    /** 看文件大纲、查用法、查调用链、查继承：引导词带上「摸清链路」一节。 */
    CODE_TOOLS,
    TURN_PROGRESS,

    /**
     * 终端命令的用途说明（工具参数 `description`）按 imux 界面语言写，见 [toolDescriptionLanguageGuidance]。由工具折叠声明：
     * 折叠后这句说明就是那一行的主要内容。它和挂了哪些工具无关，不走 [agentGuidance]（那条通道在一个 MCP 服务都没挂上时整段丢掉），
     * 而是并进会话工作方式引导（`sessionGuidanceOf`），只要会话终端启动就带上。
     */
    TOOL_DESCRIPTION_LANGUAGE,
}

/**
 * 让模型按 [language] 写终端命令的用途说明（Claude Code 的 Bash、PowerShell 工具的 `description` 参数）。
 * 说明是模型现写的，用什么语言全看模型；折叠后的工具行只显示这句话，所以按 imux 界面语言要求，不另做翻译
 * （翻译要等网络、会闪、要把内容发给外部服务）。只是要求，模型偶尔仍会写成别的语言。
 * 提示词正文同其它引导词只有中、英两套；要写成的语言按名字点出来（简体、繁体分开说，以免字形写错）。
 */
internal fun toolDescriptionLanguageGuidance(language: PluginLanguage): String = when (language) {
    PluginLanguage.SIMPLIFIED_CHINESE, PluginLanguage.TRADITIONAL_CHINESE -> {
        val name = if (language == PluginLanguage.SIMPLIFIED_CHINESE) "简体中文" else "繁体中文"
        "## 命令说明\n\n调用终端命令工具时，description 参数（这条命令的用途说明）用${name}写，一句简短的话说清在做什么；" +
            "用户在终端里看到的就是这句话。命令本身照常写。"
    }
    else -> {
        val name = language.locale.getDisplayName(java.util.Locale.ENGLISH)
        "## Command descriptions\n\nWhen you call a shell command tool, write its description parameter (what the command is for) in $name, " +
            "as one short sentence; it is what the user sees in the terminal. Write the command itself as usual."
    }
}

/**
 * 拿到引导词的智能体这次是来干什么的。同样的工具，干活的和只查不改的要听到不同的话：
 * 把「改名、改完构建」发给被禁止改动的审查者，是在和它自己的提示词打架，也白占字数。
 */
enum class GuidanceRole {
    /** 会话终端里干活的主智能体：查、改、验证、调试都讲。 */
    WORKER,

    /** 只查不改的角色（副驾驶审查、需求澄清）：只讲怎么用 IDE 查清事实，不提会改动状态的工具。 */
    INVESTIGATOR,
}

/**
 * 注入给智能体的引导词，按这次实际挂上了哪几组工具、[role] 是来干什么的拼装。
 *
 * - [ideaMcp]：挂了 IDEA MCP（重命名、编译检查、调试、数据库……）；
 * - [codeTools]：挂了 [CODE_TOOLS_SERVER]（文件大纲、查用法、查调用链、查继承）；
 * - [listing]：挂上的工具怎样交给模型（[com.github.izerui.imux.model.AgentType.mcpToolListing]）。不是全部直接给时，
 *   不说「都在你的列表里」，改说列表里没有的去哪里找（工具搜索或 bash 里的命令）——说错了模型会去列表里找、找不到再换路。
 *
 * 写法参照 Claude Code（Opus 5.5 精简版）、Codex、Pi、FreeHand 的官方系统提示词（见 docs/提示词）：
 * - 精简：每条一两句，只写模型自己判断不了的事——哪个时刻用哪个工具、为什么比文字搜索可靠、结果的边界；
 *   不写导航句（「下一节讲……」），不讲大道理，同一件事只说一次。
 * - 「什么时候用哪个」放最前、按智能体想知道的事写（「想知道谁在用、谁调用……」），不按它在做什么列场景，也不写「改签名」这类要它自己归类的说法：
 *   实测里客气的建议会被跳过，转头就用文字搜索。
 * - 和工具说明分工：结果里各个标记是什么意思写在工具说明里（用到时才读），这里只讲何时用、下结论前注意什么。
 * - 三个 CLI 共用一份：只说「自带的文字搜索」这类通用办法，不点任何一家自带工具或扩展的名字。
 * - 没挂的工具一个字不提：提到用不了的工具，智能体会去调、失败、再换路。只查不改的角色不提任何会改动状态的工具。
 * - 各节不编号：节按工具组合和角色取舍，编号会断。
 *
 * 不对用户开放编辑：内容和工具组合绑定，用户改过的版本跟不上工具变化。
 */
internal fun agentGuidance(
    chinese: Boolean,
    ideaMcp: Boolean,
    codeTools: Boolean,
    role: GuidanceRole = GuidanceRole.WORKER,
    listing: McpToolListing = McpToolListing.EVERY_TOOL,
): String? {
    if (!ideaMcp && !codeTools) return null
    val t = if (chinese) ZH else EN
    val worker = role == GuidanceRole.WORKER
    return buildList {
        add(t.intro(ideaMcp, codeTools, worker, listing))
        add(t.priorities(ideaMcp, codeTools, worker))
        if (codeTools) add(t.chain(worker))
        if (ideaMcp && worker) add(t.verify(codeTools))
        if (ideaMcp) add(t.more(worker))
    }.joinToString("\n\n")
}

internal fun agentGuidanceForLanguage(
    language: PluginLanguage,
    ideaMcp: Boolean,
    codeTools: Boolean,
    role: GuidanceRole = GuidanceRole.WORKER,
    listing: McpToolListing = McpToolListing.EVERY_TOOL,
): String? = agentGuidance(language.isChinese(), ideaMcp, codeTools, role, listing)

/** 提示词只有中文、英文两套：简体、繁体用中文，其余语言用英文。 */
internal fun PluginLanguage.isChinese(): Boolean =
    this == PluginLanguage.SIMPLIFIED_CHINESE || this == PluginLanguage.TRADITIONAL_CHINESE

private interface GuidanceText {
    fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean, listing: McpToolListing): String

    /** 做什么事先用哪个工具：只列挂上了的；干活的讲改前、改名、改完，只查不改的讲判断影响、认定错误、按规矩检查。 */
    fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String

    /** 查用法、调用链结果的读法和边界：只在挂了 [CODE_TOOLS_SERVER] 时给。 */
    fun chain(worker: Boolean): String

    /** 说「做完了」之前要有的证据：只给挂了 IDEA MCP 的干活角色；[codeTools] 时多一句查用法结果里的 `tests`。 */
    fun verify(codeTools: Boolean): String

    /** IDEA MCP 里特定场景才用得上的工具；只查不改的只列只读的几个。 */
    fun more(worker: Boolean): String
}

private object ZH : GuidanceText {
    override fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean, listing: McpToolListing): String = buildString {
        append("你在 JetBrains IDE 里工作，这个会话接入了 IDE 的 MCP 工具：")
        if (ideaMcp) {
            append(
                if (worker) "\n- `idea`：符号查询、重构、代码检查、构建、运行配置、调试、数据库。"
                else "\n- `idea`：符号查询、依赖源码、模块结构、代码检查。",
            )
        }
        if (codeTools) append("\n- `$CODE_TOOLS_SERVER`：文件大纲、查用法、调用链、继承关系。")
        append("\n\n它们用 IDE 解析好的索引，知道每个名字指向哪处声明、在哪里被用到；自带搜索只看得到文字。")
        append(
            // 只有 IDEA MCP 是只给常用的几个；没挂它时挂上的工具全都在列表里
            when (if (ideaMcp) listing else McpToolListing.EVERY_TOOL) {
                McpToolListing.EVERY_TOOL -> "工具已在你的列表里，直接调用。"
                // 两种说法只断言「列表里有的直接调、没有的去哪里找」：CLI 那头退回时（Pi 不认分开的设置就整组给，
                // 0.172 以前的 Codex 把常用的也放进工具搜索，Freehand 补不进列表就全用命令）只会比说的多给、改去搜索或改走命令，
                // 这句话照样对，不用两头再对一次实际结果
                McpToolListing.COMMON_THEN_SEARCH ->
                    "常用的工具已在你的列表里，直接调用；列表里没有的（`idea` 不常用的工具可能不在列表里），先用工具搜索按名字找出来再调用。"
                McpToolListing.COMMON_THEN_COMMAND ->
                    "列表里有的（名为 `mcp__服务名__工具名`）直接调用；列表里没有的（`idea` 不常用的工具，以及没能放进列表的），在 bash 里用首条消息 MCP 说明给出的命令调用。"
            },
        )
        if (!worker) append("\n\n你这次只查不改。改不改、怎么改由用户和负责干活的智能体决定；你在只读范围内把事实查实，证据不足的地方要说明。")
    }

    override fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("## 什么时候用哪个\n")
        if (ideaMcp) append("\n- 找函数、类、字段定义在哪：`idea` 的 `search_symbol`。文字搜索会混进注释、字符串和同名的东西。")
        if (codeTools) append("\n- 想知道一个代码文件里有什么、要找的东西在哪几行：`$CODE_TOOLS_SERVER` 的 `file_outline`，再按行号读。")
        val who = if (codeTools) "某个函数、类或字段谁在用、谁调用、它调用谁、谁实现或继承它" else "某个函数或方法被谁调用"
        val usage =
            if (codeTools) "`$CODE_TOOLS_SERVER` 的 `find_references`、`call_hierarchy`（一次看几层）、`type_hierarchy`"
            else "`idea` 的 `analyze_calls`，查清谁调用它（按完整限定名定位，返回 `No callable symbol found` 是没定位到，不是没人调用）"
        val missed = "文字搜索遇到常见名字会混进同名的东西，也会漏掉经过接口、父类和改名导入的用法。"
        append("\n- 想知道$who：$usage。只要需要这个答案就用，不管手头在做什么。$missed")
        if (worker) {
            if (ideaMcp) {
                append("\n- 改名：`idea` 的 `rename_refactoring`；手改容易漏改、错改。")
                append("\n- 改完、说做完之前：`idea` 的 `lint_files` 查改过的文件，改了别处在用的东西就连调用方的文件一起查，牵涉其他文件时再 `build_project`。它们按工程的完整配置检查，能查出通用工具查不出的编译和框架问题。")
            }
        } else {
            if (ideaMcp) {
                append("\n- 认定某处有错之前：`idea` 的 `lint_files` 查那个文件。")
                append("\n- 按项目规矩检查文字搜索判断不了的写法：`idea` 的 `run_inspection_kts`（只支持 Java 和 Kotlin，一次一个文件）。")
            }
        }
        append("\n- 找文件、读文件、搜文字、配置、日志或注释：用自带工具。")
        if (ideaMcp) append("`idea` 里的同类工具只在自带工具用不了时用。")
        append("\n- IDE 工具答不了时（语言不支持、还在建索引、调用出错）：换回自带工具，并在结论里说明哪一步没用 IDE 核实。")
    }

    override fun chain(worker: Boolean): String = buildString {
        append("## 摸清链路\n")
        append(if (worker) "\n- 顺着查到的调用方弄清各个入口怎样走到这段逻辑；要改时据此确定修改和验证的范围。" else "\n- 下结论前，先查清涉及的函数、类、字段被谁在用，包括改动差异之外的代码。")
        append("\n- 查到的位置要读完整再下判断；调用关系不代表当前路径一定执行它。")
        append("\n- 查不到只说明这次没找到，不等于没人用；结论依赖它时，沿接口、父类、注册位置或回调再核对。标了 `via` 的调用，落到哪个实现要看实际传入的对象。")
        append("\n- 追状态时看谁写、谁读、谁清理，以及异常退出会不会漏掉清理。改了返回值或字段的含义，沿调用处查哪些地方还按旧意思处理。")
        append("\n- `file_outline` 没列出的不代表不存在；局部读完仍看不清几处怎样配合时，通读整个文件。")
        append("\n- 只追能影响结论的关系，无关分支不必展开。")
    }

    override fun verify(codeTools: Boolean): String = buildString {
        append("## 改完以后\n\n")
        append("说做完了要有证据。看测试断言实际覆盖了哪些路径；只验证到中间一步，就从用户实际使用的入口核对最终结果；验证不了的，说清楚停在哪一步。")
        if (codeTools) append("查用法结果里的 `tests` 列出相关测试。")
        append("`get_run_configurations` 和 `execute_run_configuration` 能按已有的运行配置跑一遍。")
    }

    override fun more(worker: Boolean): String = buildString {
        append("## 用得上再用\n")
        append("\n- `get_symbol_info` 看类型和文档；`read_file` 读依赖库源码，别凭记忆推断；`get_project_modules`、`get_project_dependencies` 看模块和依赖；`get_all_open_file_paths` 看当前打开的文件。")
        if (worker) {
            append("\n- `reformat_file` 按工程的代码风格格式化。")
            append("\n- 运行时出错：`xdebug_set_breakpoint`、`xdebug_start_debugger_session` 停下，`xdebug_get_frame_values`、`xdebug_evaluate_expression` 看真实值，`xdebug_control_session` 单步。")
            append("\n- 数据库：`list_database_connections`、`execute_sql_query`。Python 解释器：`get_python_environment`、`configure_python_interpreter`。自定义结构检查：`generate_psi_tree`、`run_inspection_kts`。")
        }
    }
}

private object EN : GuidanceText {
    override fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean, listing: McpToolListing): String = buildString {
        append("You are working inside a JetBrains IDE, and this session has the IDE's MCP tools:")
        if (ideaMcp) {
            append(
                if (worker) "\n- `idea`: symbol lookup, refactoring, inspections, builds, run configurations, debugging, databases."
                else "\n- `idea`: symbol lookup, dependency sources, module structure, inspections.",
            )
        }
        if (codeTools) append("\n- `$CODE_TOOLS_SERVER`: file outlines, references, call chains, inheritance.")
        append("\n\nThey use the IDE's index, so they know which declaration each name refers to and where it is used; your own search sees only text.")
        append(
            // 只有 IDEA MCP 是只给常用的几个；没挂它时挂上的工具全都在列表里
            when (if (ideaMcp) listing else McpToolListing.EVERY_TOOL) {
                McpToolListing.EVERY_TOOL -> " The tools are already in your list; call them directly."
                McpToolListing.COMMON_THEN_SEARCH ->
                    " The common tools are already in your list; call them directly. For one not in your list (the less common `idea` tools may not be), find it by name with tool search, then call it."
                McpToolListing.COMMON_THEN_COMMAND ->
                    " Those in your tool list (named `mcp__<server>__<tool>`) you call directly. Those not in your list (the less common `idea` tools, and any that could not be listed) are called from bash with the command in the MCP note of the first message."
            },
        )
        if (!worker) append("\n\nThis time you only investigate. The user and the agent doing the work decide what to change and how; you establish the facts within your read-only scope and explain where the evidence is insufficient.")
    }

    override fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("## Which tool when\n")
        if (ideaMcp) append("\n- Finding where a function, class or field is defined: `search_symbol` from `idea`. Text search mixes in comments, strings and unrelated things with the same name.")
        if (codeTools) append("\n- What a code file contains, and on which lines: `file_outline` from `$CODE_TOOLS_SERVER`, then read by line.")
        val who = if (codeTools) "who uses or calls a function, class or field, what it calls, what implements or extends it" else "who calls a function or method"
        val usage =
            if (codeTools) "`find_references`, `call_hierarchy` (several levels at once) and `type_hierarchy` from `$CODE_TOOLS_SERVER`"
            else "`analyze_calls` from `idea`, to see who calls it (it locates by fully qualified name; `No callable symbol found` means it could not find the target, not that nothing calls it)"
        val missed = "Text search mixes in same-named things and misses uses via interfaces, base types and renamed imports."
        append("\n- ${who.replaceFirstChar(Char::uppercase)}: $usage. Use ${if (codeTools) "them" else "it"} whenever you need that answer, whatever the task. $missed")
        if (worker) {
            if (ideaMcp) {
                append("\n- Renaming: `rename_refactoring` from `idea`; renaming by hand misses or breaks some uses.")
                append("\n- After changing code, before saying it is done: `lint_files` from `idea` on the changed files, plus the callers' files when you changed something used elsewhere, and `build_project` when the change reaches other files. They use the project's full configuration, so they catch compiler and framework problems generic checkers miss.")
            }
        } else {
            if (ideaMcp) {
                append("\n- Before claiming something is an error: `lint_files` from `idea` on that file.")
                append("\n- Checking a project rule that text search cannot decide: `run_inspection_kts` from `idea` (Java and Kotlin only, one file per run).")
            }
        }
        append("\n- Finding files, reading files, searching text, configuration, logs or comments: use your own tools.")
        if (ideaMcp) append(" Use the equivalent tools in `idea` only when your own tools cannot.")
        append("\n- When an IDE tool cannot answer (unsupported language, indexing still running, an error): fall back to your own tools and say in your conclusion which step the IDE could not confirm.")
    }

    override fun chain(worker: Boolean): String = buildString {
        append("## Map the chain\n")
        append(if (worker) "\n- Follow the callers you find to see how each entry point reaches this code; when changing it, that sets what to change and verify." else "\n- Before concluding, trace who uses the functions, classes and fields involved, including code outside the diff.")
        append("\n- Read the locations you find in full before concluding; a call relationship does not prove the current path executes it.")
        append("\n- An empty result means this query found nothing, not that the code is unused; when the conclusion depends on it, check interfaces, base methods, registrations or callbacks. For a call marked `via`, inspect the receiver before claiming which implementation runs.")
        append("\n- When tracing state, check who writes, reads and clears it, and whether exceptional exits skip the cleanup. When the meaning of a return value or field changes, check the call sites for code that still assumes the old meaning.")
        append("\n- What `file_outline` does not list may still exist; when how the parts fit together is still unclear, read the whole file.")
        append("\n- Follow only relationships that can change the conclusion; unrelated branches need not be expanded.")
    }

    override fun verify(codeTools: Boolean): String = buildString {
        append("## After editing\n\n")
        append("Saying it is done takes evidence. Check which paths the test assertions actually cover; if you verified only an intermediate step, check the final result through the entry point the user actually uses; if you could not verify something, say where you stopped.")
        if (codeTools) append(" `tests` in the reference results lists related tests.")
        append(" `get_run_configurations` and `execute_run_configuration` run the project's existing run configurations.")
    }

    override fun more(worker: Boolean): String = buildString {
        append("## Use when needed\n")
        append("\n- `get_symbol_info` shows types and docs; `read_file` reads library sources instead of relying on memory; `get_project_modules` and `get_project_dependencies` show modules and dependencies; `get_all_open_file_paths` lists open files.")
        if (worker) {
            append("\n- `reformat_file` applies the project's code style.")
            append("\n- Runtime failures: `xdebug_set_breakpoint` and `xdebug_start_debugger_session` stop there, `xdebug_get_frame_values` and `xdebug_evaluate_expression` show real values, `xdebug_control_session` steps.")
            append("\n- Databases: `list_database_connections`, `execute_sql_query`. Python interpreter: `get_python_environment`, `configure_python_interpreter`. Custom structural checks: `generate_psi_tree`, `run_inspection_kts`.")
        }
    }
}
