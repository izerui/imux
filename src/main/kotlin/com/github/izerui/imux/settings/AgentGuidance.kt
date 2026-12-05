package com.github.izerui.imux.settings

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
}

/**
 * 拿到引导词的智能体这次是来干什么的。同样的工具，干活的和只查不改的要听到不同的话：
 * 把「改的时候怎么重命名、改完怎么构建」发给被禁止改动的审查者，是在和它自己的提示词打架，也白占字数。
 */
enum class GuidanceRole {
    /** 会话终端里干活的主智能体：查、改、验证、调试都讲。 */
    WORKER,

    /** 只查不改的角色（副驾驶审查、需求澄清）：只讲怎么用 IDE 查清事实，不讲改、构建、调试。 */
    INVESTIGATOR,
}

/**
 * 注入给智能体的引导词，按这次实际挂上了哪几组工具、[role] 是来干什么的拼装。
 *
 * - [ideaMcp]：挂了 IDEA MCP（重命名、编译检查、调试、数据库……）；
 * - [codeTools]：挂了 [CODE_TOOLS_SERVER]（查用法、查调用链、查继承）。会话终端、副驾驶审查、需求澄清都挂
 *   （随「查用法、查调用链、查继承工具」开关）；会话报告只读会话记录，什么都不挂、也不给引导词。
 *
 * 写法上的几条约定：
 * - 介绍每项能力适用的情形以及能提供的证据；
 * - 开头先给「什么时候用哪个」：按智能体一眼就能对上号的具体动作写（「动手改一个已有的函数……之前」），不写
 *   「改签名」这类要它自己归类的说法；每条配上理由（实测里 IDE 赢在哪），并明确哪些事放手给自带工具。
 *   实测里智能体读完客气的建议仍习惯性地用文字搜索，所以这一节写得硬、放最前；
 * - 三个 CLI 共用一份：只说「自带的文字搜索」这类通用办法，不点任何一家自带工具或扩展的名字；
 * - 其后按干活的时刻排：看清 → 摸清链路 → 改 → 证明改对了 → 运行时出错，冷门能力单独放在「用得上再用」；
 * - 没挂的工具一个字不提：提到用不了的工具，智能体会去调、失败、再换路，白白浪费回合；
 * - 各节不编号：节是按工具组合和角色取舍的，编号会断（只挂 IDEA MCP 时曾经从「2.」开始）。
 *
 * 和工具说明的分工：结果里各个标记是什么意思写在工具说明里（用到时才读），这里只讲什么时候用、为什么用。
 * 不对用户开放编辑：内容和工具组合绑定，用户改过的版本跟不上工具变化。
 */
internal fun agentGuidance(
    chinese: Boolean,
    ideaMcp: Boolean,
    codeTools: Boolean,
    role: GuidanceRole = GuidanceRole.WORKER,
): String? {
    if (!ideaMcp && !codeTools) return null
    val text = if (chinese) ZH else EN
    val worker = role == GuidanceRole.WORKER
    return buildList {
        add(text.intro(ideaMcp, codeTools, worker))
        add(text.priorities(ideaMcp, codeTools, worker))
        if (ideaMcp) add(text.look(codeTools, worker))
        if (codeTools) add(text.chain(ideaMcp, worker))
        if (ideaMcp && worker) {
            add(text.whileEditing)
            add(text.verify(codeTools))
            add(text.debugging)
            add(text.onDemand)
        }
    }.joinToString("\n\n")
}

internal fun agentGuidanceForLanguage(
    language: PluginLanguage,
    ideaMcp: Boolean,
    codeTools: Boolean,
    role: GuidanceRole = GuidanceRole.WORKER,
): String? = agentGuidance(language.isChinese(), ideaMcp, codeTools, role)

/** 提示词只有中文、英文两套：简体、繁体用中文，其余语言用英文。 */
internal fun PluginLanguage.isChinese(): Boolean =
    this == PluginLanguage.SIMPLIFIED_CHINESE || this == PluginLanguage.TRADITIONAL_CHINESE

private interface GuidanceText {
    fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String

    /** 做什么事先用哪个工具：只列挂上了的；干活的讲改前、改名、改完，只查不改的讲判断影响、认定错误、按规矩检查。 */
    fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String

    /** IDEA MCP 里用来看清代码的工具：干活的在改之前用，只查不改的拿它查证事实。 */
    fun look(codeTools: Boolean, worker: Boolean): String
    fun chain(ideaMcp: Boolean, worker: Boolean): String
    val whileEditing: String
    /** [codeTools] 时多一句：说明查用法结果里的对应测试（`tests` 只在挂了查代码工具时才有）。 */
    fun verify(codeTools: Boolean): String
    val debugging: String

    /** 特定场景才用得上的能力，和每次都该用的分开放，免得冷门的冲淡常用的。 */
    val onDemand: String
}

private object EN : GuidanceText {
    private val outline = "- `file_outline` lists declarations and their lines, with parent types and interfaces when available. Their absence does not prove there are none; use `type_hierarchy` when inheritance matters to the conclusion. A method's position can go straight into a reference or call query. Read the relevant implementation in full to understand its behavior. If several parts share state and their interaction is still unclear, read the whole file."

    override fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("You are working inside a JetBrains IDE such as IntelliJ IDEA, PyCharm, WebStorm, GoLand, Rider or CLion. ")
        append(if (ideaMcp && codeTools) "This session has two sets of MCP tools." else "This session has the following MCP tools.")
        if (!worker) append("\n\nThis time you only investigate. The user and the agent doing the work decide what to change and how. Your role is to establish the facts within your read-only scope. Explain where the evidence is insufficient.")
        append("\n")
        if (ideaMcp) {
            append(
                if (worker) "\n- `idea` provides symbol lookup, refactoring, inspections, builds, run configurations, debugging, database access and formatting in the current IDE project."
                else "\n- `idea` provides symbol lookup, dependency sources, module structure and IDE diagnostics.",
            )
        }
        if (codeTools) append("\n- `$CODE_TOOLS_SERVER` provides file outlines, references, call chains and inheritance from the IDE's file structure and symbol index, which finds relevant code and its relationships faster than text search alone. Once you find where to look, read the relevant implementations carefully and in full to understand the details.")
        append("\n\nYour own text search, file reading and checking tools see only text. The IDE has resolved the whole project and knows which declaration each name refers to and where it is used. The next section says which tool to use for which task; the sections after it give the details. If a tool named here is not in your tool list yet, find it by name with tool search.")
    }

    override fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("## Which tool when\n\nFor these tasks, use the IDE first:\n")
        if (ideaMcp) append("\n- To find where a function, class or field is defined, or how many things share a name: `search_symbol` from `idea`. Text search also returns comments, strings and unrelated things with the same name, which you then have to rule out.")
        if (codeTools) append("\n- When you open an unfamiliar or long file: `file_outline` from `$CODE_TOOLS_SERVER`, to see its structure before deciding what to read.")
        val usage =
            if (codeTools) "`find_references`, `call_hierarchy` and `type_hierarchy` from `$CODE_TOOLS_SERVER`, to see who uses it, who calls it and who implements it"
            else "`analyze_calls` from `idea`, to see who calls it"
        val missed = "Text search misses uses through interfaces, base types and renamed imports."
        if (worker) {
            append("\n- Before you change an existing function, method, class or field (renaming it, adding or removing parameters, changing its return value or behavior, deleting it, or changing what a field means): $usage. $missed")
            if (codeTools) append("\n- Before changing existing code or adding something similar to what already exists: `design_brief` from `$CODE_TOOLS_SERVER`, then extend the existing design the way it is already done (follow the reference implementation, register where siblings are registered) instead of adding a conditional branch where the problem shows. If it finds no design, proceed as usual.")
            if (ideaMcp) {
                append("\n- To rename a function, class, field or variable: `rename_refactoring` from `idea`, which updates every use and tells apart same-named things in other scopes; renaming by hand misses or breaks some.")
                append("\n- After changing code and before telling the user it is done: `lint_files` from `idea` on the changed files, and `build_project` when the change reaches other files. They use the project's full IDE configuration, so they catch compiler and framework problems that generic checkers miss.")
            }
        } else {
            append("\n- Before judging how far a change reaches, or concluding that code is unused: $usage. $missed")
            if (codeTools) append("\n- When reviewing a change: `design_brief` on the code it touches, to check whether the change extends the existing design rather than working around it with conditional branches.")
            if (ideaMcp) {
                append("\n- Before claiming that something is an error: `lint_files` from `idea` on that file.")
                append("\n- To check the changed files against a project rule or by type, when text search cannot tell: the custom inspection tools from `idea` (`run_inspection_kts`; Java and Kotlin only, one file per run).")
            }
        }
        append("\n\nYour own tools are the better fit for finding files, reading file contents and searching for text, configuration keys, log messages or comments.")
        if (ideaMcp) append(" `idea` also has tools for text search, finding files, running commands and Git status; use them only when your own tools cannot do the job.")
        append("\n\nWhen an IDE tool cannot answer (unsupported language, indexing still running, an error), fall back to your own tools and say in your conclusion which step the IDE could not confirm.")
    }

    override fun look(codeTools: Boolean, worker: Boolean): String = buildString {
        append("## See the code clearly\n")
        append("\n- `get_symbol_info` shows a name's type, signature and documentation.")
        if (codeTools) append("\n$outline")
        append("\n- To see how a dependency actually behaves, `read_file` reads library sources inside JARs and decompiled classes; do not infer it from memory.")
        append("\n- To see how modules depend on each other, use `get_project_modules` and `get_project_dependencies`. When the user mentions a file they just opened, `get_all_open_file_paths` can narrow it down.")
        if (!codeTools) append("\n- `analyze_calls` looks up call relationships by fully qualified name. Resolution depends on the language plugin. `No callable symbol found` means this query could not locate the target method.")
        if (!worker) append("\n- `lint_files` shows errors and warnings in a file.")
    }

    override fun chain(ideaMcp: Boolean, worker: Boolean): String = buildString {
        if (!ideaMcp) append("## See the code clearly\n\n$outline\n\n")
        append(
            """
                ## Map the chain

                When reading, changing, reviewing or debugging code, start with these MCP tools to quickly locate relevant declarations and understand how they connect. The results show which implementations and call sites to read next. Read those in detail to establish actual behavior, and query further relationships as the investigation develops.

                - To see who relies on a method or what it relies on, use `call_hierarchy`. Follow callers up to find affected entry points and callees down to see where the work goes. Calls found through an interface or base method are marked `via`. Read the conditions, arguments, return handling and exception handling at the call sites to establish actual behavior; a call relationship does not prove the current path executes it.
                - To see which contract a method or type implements, follow `supers` in `type_hierarchy`. When the contract changes, `implementations` shows which implementations may need updating.
                - To trace a value, use `find_references` on its parameter, field or shared state and inspect the read and write sites; for state lifecycle questions, also check who clears it and whether exceptional exits skip cleanup. When the meaning of a return value changes, callers can reveal where the old meaning is still assumed.

                ${if (worker) "" else "When reviewing an existing or proposed change, trace who uses the functions, classes and fields it touches. "}Follow the locations returned by the queries and read the relevant callers and implementations, including code outside the diff, to understand how each entry point reaches the behavior and ${if (worker) "determine what to inspect, change or verify" else "determine what to investigate"}. Follow relationships that may affect the conclusion; unrelated branches need not be expanded.

                An empty result means this query found nothing, not that the code is unused. If the answer matters, check the declared interfaces, base methods, registrations or callbacks against the implementation. A call marked `via` is found through a shared contract; inspect the receiver before claiming which implementation runs.
            """.trimIndent(),
        )
    }

    override val whileEditing =
        """
            ## While editing

            - When the project configures its code style in the IDE, `reformat_file` applies those settings.
        """.trimIndent()

    override fun verify(codeTools: Boolean): String = buildString {
        append(
            """
                ## After editing

                Saying the work is done takes evidence. What result will the user get in practice? How much of that have you verified? Check which paths the test assertions actually cover. If the evidence covers only an intermediate step, verify the final result through the entry point the user normally uses. If the environment limits what you can check, say how far you got and what still needs confirmation. The IDE can help verify different aspects of the change.

                - `build_project` reports compiler errors with file and line.
                - `lint_files` also covers framework inspections enabled for the project, such as Spring annotations, Android resources and JPA mappings. When you change something other code uses, check the callers' files too.
            """.trimIndent(),
        )
        append("\n- ")
        if (codeTools) append("To find related tests, look under `tests` in the reference results. ")
        append("To reproduce what happens when the developer clicks Run, `get_run_configurations` lists existing run configurations and `execute_run_configuration` runs one with its arguments and environment.")
    }

    override val debugging =
        """
            ## When it fails at runtime

            To see values at the point of failure, set a breakpoint with `xdebug_set_breakpoint` and start debugging with `xdebug_start_debugger_session`. Once paused, `xdebug_get_frame_values` shows values in the current frame and `xdebug_evaluate_expression` evaluates an expression. Use `xdebug_control_session` to step into the next call.
        """.trimIndent()

    override val onDemand =
        """
            ## Use when the task calls for it

            - For a database query, `list_database_connections` shows saved IDE connections and `execute_sql_query` runs a query on the selected connection.
            - For Python environment questions, `get_python_environment` identifies the project's interpreter and `configure_python_interpreter` can adjust it.
            - For a custom structural inspection, `generate_psi_tree` shows how the IDE parses the code and `run_inspection_kts` can run the check.
        """.trimIndent()
}

private object ZH : GuidanceText {
    private val outline = "- `file_outline` 列出文件里的声明和各自所在的行，可用时还会标出父类和接口。未列出不代表不存在；继承关系影响判断时，用 `type_hierarchy` 确认。认准一个方法以后，它的位置可以直接交给引用或调用查询。要判断一段代码的实际行为，先把相关实现读完整。如果几处逻辑共用同一份状态，读完局部仍拿不准它们怎样配合，就通读这个文件。"

    override fun intro(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("你正在 JetBrains IDE（IntelliJ IDEA、PyCharm、WebStorm、GoLand、Rider、CLion 等）里工作。")
        append(if (ideaMcp && codeTools) "当前会话接入了两组 MCP 工具。" else "当前会话接入了以下 MCP 工具。")
        if (!worker) append("\n\n你这次只查不改。改不改、怎么改，是用户和负责干活的智能体的事。你的用处是在只读范围内把事实查实，证据不足的地方要说明。")
        append("\n")
        if (ideaMcp) {
            append(
                if (worker) "\n- `idea` 提供符号查询、重构、代码检查、构建、运行配置、调试器、数据库和格式化等能力，使用的是当前 IDE 的工程环境。"
                else "\n- `idea` 可以查询符号、依赖源码、模块结构和 IDE 诊断。",
            )
        }
        if (codeTools) append("\n- `$CODE_TOOLS_SERVER` 提供文件大纲、查谁在用、查调用链和继承关系，利用 IDE 的文件结构和符号索引，比单靠文本搜索更快找到相关代码、了解它们怎样联系。找到位置后，把相关实现仔细读完整，理解具体细节。")
        append("\n\n你自带的文字搜索、读文件和查错工具只看得到文字；IDE 已经把整个工程解析过一遍，知道每个名字指的是哪一处声明、在哪些地方被用到。下一节讲做什么事先用哪个工具，后面各节讲细节。这里提到的工具如果还不在你的工具列表里，用工具搜索按名字找到它。")
    }

    override fun priorities(ideaMcp: Boolean, codeTools: Boolean, worker: Boolean): String = buildString {
        append("## 什么时候用哪个\n\n做下面这几件事时，先用 IDE：\n")
        if (ideaMcp) append("\n- 想知道某个函数、类、字段定义在哪、叫这个名字的有几个：用 `idea` 的 `search_symbol`。文字搜索会把注释、字符串和同名的其他东西一起搜出来，还得逐个排除。")
        if (codeTools) append("\n- 打开一个不熟或较长的文件：先用 `$CODE_TOOLS_SERVER` 的 `file_outline` 看清结构，再决定读哪里。")
        val usage =
            if (codeTools) "用 `$CODE_TOOLS_SERVER` 的 `find_references`、`call_hierarchy`、`type_hierarchy` 查清谁在用它、谁调用它、谁实现了它"
            else "用 `idea` 的 `analyze_calls` 查清谁调用它"
        val missed = "文字搜索会漏掉经过接口、父类和改名导入的用法。"
        if (worker) {
            append("\n- 动手改一个已有的函数、方法、类或字段之前（改名、加减参数、改返回值、改行为、删除、改字段的含义）：$usage。$missed")
            if (codeTools) append("\n- 改动已有代码或新增和已有某某同类的功能之前：用 `$CODE_TOOLS_SERVER` 的 `design_brief` 领一份设计交底，按系统已有的方式扩展（照参照例子写、在登记处登记），不要在出错处加条件分支绕过。交底说没发现设计时，照常做。")
            if (ideaMcp) {
                append("\n- 要给一个函数、类、字段或变量改名：用 `idea` 的 `rename_refactoring`，所有用到的地方一起改，其他作用域里恰好同名的不会误改；逐处手改容易漏改、错改。")
                append("\n- 改完代码、准备告诉用户做完了之前：用 `idea` 的 `lint_files` 查改过的文件，改动牵涉其他文件时再用 `build_project` 编译一遍。它们用的是工程在 IDE 里的完整配置，能查出通用查错工具发现不了的编译器和框架问题。")
            }
        } else {
            append("\n- 判断一处改动影响多大、或认定某段代码没人用之前：$usage。$missed")
            if (codeTools) append("\n- 审查改动时：对改动涉及的代码用 `design_brief` 领一份设计交底，检查改动是否顺着已有设计扩展，而不是用条件分支绕过。")
            if (ideaMcp) {
                append("\n- 认定某处有错之前：用 `idea` 的 `lint_files` 查那个文件。")
                append("\n- 要按项目规矩或按类型精确检查改动涉及的文件、文字搜索判断不了时：用 `idea` 的自定义检查工具（`run_inspection_kts`，只支持 Java 和 Kotlin，一次查一个文件）。")
            }
        }
        append("\n\n找文件、读文件内容、搜一段文字、配置项、日志或注释，用你自带的工具更顺手。")
        if (ideaMcp) append("`idea` 里也有搜文字、找文件、执行命令、看 Git 状态的工具，只在自带工具用不了时再用。")
        append("\n\nIDE 的工具答不了时（不支持这种语言、还在建索引、调用出错），换回自带工具，并在结论里说明哪一步没能用 IDE 核实。")
    }

    override fun look(codeTools: Boolean, worker: Boolean): String = buildString {
        append("## 看清代码\n")
        append("\n- `get_symbol_info` 看一个名字的类型、签名和文档。")
        if (codeTools) append("\n$outline")
        append("\n- 依赖库里的东西到底怎么实现，用 `read_file` 读依赖库的源码和反编译出来的类，不要凭记忆推断。")
        append("\n- 模块之间怎么依赖，用 `get_project_modules` 和 `get_project_dependencies` 看工程结构。用户提到“刚才打开的那个文件”时，`get_all_open_file_paths` 可以列出 IDE 当前打开的文件，帮助缩小范围。")
        if (!codeTools) append("\n- 调用关系可以用 `analyze_calls`。它按完整限定名定位目标，解析能力取决于语言插件。返回 `No callable symbol found` 表示这次查询没有定位到目标方法。")
        if (!worker) append("\n- `lint_files` 可以查看文件里的错误和警告。")
    }

    override fun chain(ideaMcp: Boolean, worker: Boolean): String = buildString {
        if (!ideaMcp) append("## 看清代码\n\n$outline\n\n")
        append(
            """
                ## 摸清链路

                读代码、修改、审查或排查问题时，先用这组 MCP 工具快速找到相关声明，了解它们怎样连在一起。查询结果会告诉你接下来该读哪些实现、看哪些调用位置，再仔细读这些代码，判断具体行为。深入过程中需要了解更多关系时，再沿着相关符号继续查。

                - 谁在依赖它、它又依赖谁，用 `call_hierarchy`。想知道哪些入口会受影响，往上看调用方。想知道这一步把事情交给了谁，往下看被调用方。经由接口或父类方法找到的调用会标明 `via`。结合调用位置的条件、参数、返回值和异常处理判断实际行为；查到调用关系，不代表当前路径一定执行它。
                - 它重写、实现了谁，又被谁重写、实现，用 `type_hierarchy`。往上看 `supers`，能找到它得遵守的约定。改的是约定本身，往下看 `implementations`，能找到哪些实现也得跟着变。
                - 一个值从哪来、流到哪去，可以对参数、字段或共享状态用 `find_references`，沿 IDE 找到的使用位置看谁在写、谁在读；涉及状态生命周期时，还要看谁负责清理，以及异常退出时是否遗漏。改了方法返回值的含义，也可以沿调用处看，哪些地方还按旧约定处理结果。

                ${if (worker) "" else "审查已有改动或评估拟议方案时，先查改动涉及的函数、类、字段被谁在用。"}顺着查到的位置阅读相关调用方和实现，包括差异之外的代码，弄清各个入口是怎样走到这段逻辑的，并据此${if (worker) "确定需要检查、修改或验证的范围" else "确定需要核查的范围"}。可能影响结论的关系继续追查，无关分支不必展开。

                查不到，只能说明这次没找到，不能直接说没人用。这个判断关系到结论时，沿声明中的接口、父类、注册位置或回调继续核对。结果标了 `via`，说明调用经过共同的约定；具体落到哪个实现，还要看实际传入的对象。
            """.trimIndent(),
        )
    }

    override val whileEditing =
        """
            ## 改的时候

            - 工程在 IDE 里配置了代码风格时，`reformat_file` 可以按这套设置格式化文件。
        """.trimIndent()

    override fun verify(codeTools: Boolean): String = buildString {
        append(
            """
                ## 改完以后

                “做完了”是一个需要证据的判断。用户实际使用时会得到什么结果？手里的证据验证到了哪一步？看看测试断言实际覆盖了哪些路径。如果只验证了中间一段，就从实际入口核对最终结果。受环境限制时，说清楚已经验证到哪里，哪一步还有待确认。看这次改动要验证什么，IDE 能在相应的环节提供证据。

                - `build_project` 给出带文件和行号的编译错误。
                - `lint_files` 还能查到工程启用的框架规则，例如 Spring 注解、Android 资源和 JPA 映射。改了别处在用的函数或字段时，调用方所在的文件也一起查。
            """.trimIndent(),
        )
        append("\n- ")
        if (codeTools) append("哪些测试已经涉及这段行为。查用法结果里的 `tests` 会列出找到的相关测试。")
        append("想复现开发者平时点 Run 的情形，`get_run_configurations` 可以查看项目已有的运行配置，`execute_run_configuration` 可以带上对应的参数和环境运行。")
    }

    override val debugging =
        """
            ## 运行时出错

            想看出错那一刻的值，可以用 `xdebug_set_breakpoint` 设断点，用 `xdebug_start_debugger_session` 启动调试。停住以后，`xdebug_get_frame_values` 能看到当前栈帧里的值，`xdebug_evaluate_expression` 可以核对具体表达式。想知道这个值传进下一层以后发生了什么，用 `xdebug_control_session` 单步跟进去。
        """.trimIndent()

    override val onDemand =
        """
            ## 用得上再用

            - 查数据库时，`list_database_connections` 能看到 IDE 已保存的连接，`execute_sql_query` 可以在对应连接上执行查询。
            - 问题跟 Python 环境有关时，`get_python_environment` 能确认当前工程使用的解释器，需要调整时可以用 `configure_python_interpreter`。
            - 想按代码结构查一类问题，`generate_psi_tree` 能看到 IDE 怎样解析这段代码，`run_inspection_kts` 可以据此运行自定义检查。
        """.trimIndent()
}
