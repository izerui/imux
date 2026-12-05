package com.github.izerui.imux.code

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CodeMcpProtocolTest {
    private class Backend : CodeToolsBackend {
        val calls = mutableListOf<String>()
        override suspend fun references(query: CodeQuery) = record("refs $query")
        override suspend fun callHierarchy(query: CodeQuery, direction: CallDirection, depth: Int) = record("calls ${direction.id} $depth $query")
        override suspend fun typeHierarchy(query: CodeQuery, direction: HierarchyDirection) = record("types ${direction.id} $query")
        override suspend fun fileOutline(file: String, limit: Int) = record("outline $file $limit")
        override suspend fun designBrief(query: CodeQuery) = record("brief $query")
        private fun record(call: String) = CodeToolResult(JsonObject().apply { addProperty("call", call) }).also { calls += call }
    }

    private fun json(text: String) = JsonParser.parseString(text).asJsonObject
    private fun call(name: String, args: String) =
        json("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$args}}""")

    private fun reply(backend: Backend, name: String, args: String): JsonObject = runBlocking {
        CodeMcpProtocol(backend, this).receive(call(name, args)).body!!.await()
    }

    private fun toolList(): List<JsonObject> = runBlocking {
        CodeMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).body!!.await()
            .getAsJsonObject("result").getAsJsonArray("tools").map { it.asJsonObject }
    }

    @Test fun `工具列表是查引用、调用链、继承、文件大纲、设计交底五个只读工具，调用链和继承必须给方向`() {
        val tools = toolList()
        assertEquals(listOf("find_references", "call_hierarchy", "type_hierarchy", "file_outline", "design_brief"), tools.map { it["name"].asString })
        val common = setOf("file", "line", "column", "symbol", "include_libraries", "max_results")
        fun properties(i: Int) = tools[i].getAsJsonObject("inputSchema").getAsJsonObject("properties").keySet()
        fun required(i: Int) = tools[i].getAsJsonObject("inputSchema").getAsJsonArray("required").map { it.asString }
        assertEquals(common, properties(0))
        assertEquals(common + setOf("direction", "depth"), properties(1))
        assertEquals(common + setOf("direction"), properties(2))
        assertEquals(listOf("file", "line"), required(0))
        assertEquals(listOf("file", "line", "direction"), required(1))
        assertEquals(listOf("file", "line", "direction"), required(2))
        assertTrue(tools[0].getAsJsonObject("annotations")["readOnlyHint"].asBoolean)
        assertTrue(tools[1].getAsJsonObject("annotations")["readOnlyHint"].asBoolean)
        assertTrue(tools[2].getAsJsonObject("annotations")["readOnlyHint"].asBoolean)
        assertEquals(setOf("file", "max_results"), properties(3))
        assertEquals(listOf("file"), required(3))
        assertTrue(tools[3].getAsJsonObject("annotations")["readOnlyHint"].asBoolean)
        assertEquals(setOf("file", "line", "column", "symbol", "max_results"), properties(4))
        assertEquals(listOf("file", "line"), required(4))
        assertTrue(tools[4].getAsJsonObject("annotations")["readOnlyHint"].asBoolean)
    }

    /** 实现搜索在 500 个处封顶且结果里不标记，说明不能承诺 member_count 总是完整数量。 */
    @Test fun `design_brief 的上限说明如实写出同类计数的封顶`() {
        val description = toolList()[4].getAsJsonObject("inputSchema").getAsJsonObject("properties")
            .getAsJsonObject("max_results")["description"].asString
        assertFalse("不承诺完整数量", description.contains("always"))
        assertTrue(description, description.contains("at most ${com.github.izerui.imux.code.design.DESIGN_IMPLEMENTATION_LIMIT}"))
        assertEquals(500, com.github.izerui.imux.code.design.DESIGN_IMPLEMENTATION_LIMIT)
    }

    @Test fun `五个工具都要求 Claude Code 直接加载，不藏到工具搜索后面`() {
        val tools = toolList()
        fun alwaysLoad(i: Int) = tools[i].getAsJsonObject("_meta")?.get("anthropic/alwaysLoad")?.asBoolean
        assertEquals("find_references", true, alwaysLoad(0))
        assertEquals("call_hierarchy", true, alwaysLoad(1))
        assertEquals("type_hierarchy", true, alwaysLoad(2))
        assertEquals("file_outline", true, alwaysLoad(3))
        assertEquals("design_brief", true, alwaysLoad(4))
    }

    @Test fun `design_brief 按位置定位并把上限交给后端`() {
        val backend = Backend()
        reply(backend, "design_brief", """{"file":"a.kt","line":3,"symbol":"Foo","max_results":5}""")
        assertEquals(listOf("brief CodeQuery(file=a.kt, line=3, column=null, symbol=Foo, includeLibraries=false, limit=5)"), backend.calls)
    }

    @Test fun `design_brief 未给上限时每套设计默认列 10 个同类`() {
        val backend = Backend()
        reply(backend, "design_brief", """{"file":"a.kt","line":3}""")
        assertEquals(listOf("brief ${CodeQuery("a.kt", 3, limit = 10)}"), backend.calls)
    }

    @Test fun `design_brief 不接受 include_libraries`() {
        val backend = Backend()
        val error = reply(backend, "design_brief", """{"file":"a.kt","line":3,"include_libraries":true}""").getAsJsonObject("error")
        assertEquals("Unsupported argument: include_libraries", error["message"].asString)
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test fun `design_brief 的说明以什么时候用开头，写明怎么定位和三种状态各怎么办`() {
        val d = descriptions().getValue("design_brief")
        assertTrue(d.startsWith("Use it before changing existing code or adding something similar to what already exists"))
        assertTrue(d.contains("Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`."))
        assertTrue("none", d.contains("`status: none` means no design was found, so proceed as usual"))
        assertTrue("by_naming", d.contains("`by_naming` means siblings were inferred from file names"))
        assertTrue("incomplete", d.contains("`incomplete` means the search was cut off by time"))
        assertTrue("只给名字位置", d.contains("Returns names and positions only; read the reference implementation yourself."))
    }

    @Test fun `文件大纲把文件和条数上限交给后端，未给上限取默认值，超出封顶 1000`() {
        val backend = Backend()
        reply(backend, "file_outline", """{"file":"a.go"}""")
        reply(backend, "file_outline", """{"file":"a.go","max_results":5}""")
        reply(backend, "file_outline", """{"file":"a.go","max_results":50000}""")
        assertEquals(listOf("outline a.go 1000", "outline a.go 5", "outline a.go 1000"), backend.calls)
    }

    @Test fun `文件大纲拒绝定位符号用的参数和非法值，且不调用后端`() {
        val backend = Backend()
        val rejected = listOf(
            """{}""",
            """{"file":""}""",
            """{"file":"a.go","line":1}""",
            """{"file":"a.go","symbol":"Run"}""",
            """{"file":"a.go","direction":"callers"}""",
            """{"file":"a.go","max_results":0}""",
        )
        for (args in rejected) {
            val error = reply(backend, "file_outline", args).getAsJsonObject("error")
            assertNotNull("$args 应被拒绝", error)
            assertEquals(-32602, error["code"].asInt)
        }
        assertEquals(emptyList<String>(), backend.calls)
    }

    private fun descriptions() = toolList().associate { it["name"].asString to it["description"].asString }

    /** 开头先讲什么时候用：只讲结果格式时，模型知道它能干什么，却想不起该在哪一刻用它，转头用了文字搜索。 */
    @Test fun `四个工具的说明各自以什么时候用开头`() {
        val d = descriptions()
        assertTrue(d.getValue("find_references").startsWith("Use it before changing a function, method, type, field, variable, or constant, and when reviewing or debugging code that uses it."))
        assertTrue(d.getValue("call_hierarchy").startsWith("Use it before changing a function or method, and when tracing how a behavior is reached."))
        assertTrue(d.getValue("type_hierarchy").startsWith("Use it before changing a method signature, an interface, or a base class, and to find which implementation can actually run."))
        assertTrue(d.getValue("file_outline").startsWith("Use it first when you open an unfamiliar or long file, instead of reading it top to bottom, to decide where to look."))
    }

    @Test fun `四个工具的说明各自讲清比自带的办法强在哪`() {
        val d = descriptions()
        assertTrue(d.getValue("find_references").contains("Unlike text search, which only matches names that look alike, it resolves each usage to the symbol it really means through the IDE's Find Usages index"))
        assertTrue(d.getValue("call_hierarchy").contains("Unlike text search, which only finds lines that mention the name, it follows real calls up (`direction: callers`, default 3 levels) or down (`callees`, default 1), including calls through interfaces, base methods, and renaming imports"))
        assertTrue(d.getValue("type_hierarchy").contains("A declaration names only its direct parents; this walks the whole inheritance through the IDE's index"))
        assertTrue(d.getValue("file_outline").contains("It comes from the IDE's structure view"))
    }

    /** CLI 自带的语言服务器工具在 Kotlin 等语言上常常起不来，这是实测里 IDE 索引最大的优势。 */
    @Test fun `查用法、调用链、大纲的说明都写明你那边不用另装东西`() {
        val d = descriptions()
        val note = "nothing needs to be installed on your side"
        assertTrue("查用法", d.getValue("find_references").contains(note))
        assertTrue("调用链", d.getValue("call_hierarchy").contains(note))
        assertTrue("大纲", d.getValue("file_outline").contains(note))
    }

    @Test fun `三个按位置定位的工具的说明都写明怎么定位`() {
        val d = descriptions()
        val locate = "Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`."
        assertTrue("查用法", d.getValue("find_references").contains(locate))
        assertTrue("调用链", d.getValue("call_hierarchy").contains(locate))
        assertTrue("继承", d.getValue("type_hierarchy").contains(locate))
    }

    /** 每一条都防一种实测出现过的误判：空结果当没人用、缺 SDK 当没有、语言不支持还硬查、重写没查全、没标测试当正式代码。 */
    @Test fun `三个按位置定位的工具的说明都带上下结论前的五条边界`() {
        val d = descriptions()
        val limits = listOf(
            "so an empty result does not mean unused",
            "`unresolved` usually means the IDE lacks that library's SDK or dependency",
            "`language_not_supported` means fall back to your own tools",
            "`overrides_incomplete` means check the type's interfaces yourself",
            "an entry without `in_test` is not proven to be production code",
        )
        for (limit in limits) {
            assertTrue("查用法：$limit", d.getValue("find_references").contains(limit))
            assertTrue("调用链：$limit", d.getValue("call_hierarchy").contains(limit))
            assertTrue("继承：$limit", d.getValue("type_hierarchy").contains(limit))
        }
    }

    @Test fun `查用法的说明点出注释、测试、读写、改名导入、经由接口的用法和相关测试`() {
        val d = descriptions().getValue("find_references")
        assertTrue(d.contains("plus the related `tests` (and `tested_code` when it is itself a test)"))
        assertTrue(d.contains("Marks: `in_comment`, `in_test`, `access` (read or write), `via_alias` (through a renaming import), and `references_via_overridden` (calls through an interface or base method it implements, which may run this code too)."))
    }

    @Test fun `查用法的说明写明框架调用没标不能说明什么，分析不了的文件要自己核对`() {
        val d = descriptions().getValue("find_references")
        assertTrue(d.contains("Framework calls are marked `implicit_usage` only where the IDE recognizes them, so a missing mark proves nothing."))
        assertTrue(d.contains("Mentions in files the IDE cannot analyze are listed as `unanalyzed_mentions`; check those yourself."))
    }

    @Test fun `调用链的说明点出经由接口要看实际对象、只当值传递不往上追、框架调用时链条可能断在那里`() {
        val d = descriptions().getValue("call_hierarchy")
        assertTrue(d.contains("`via` (called through an interface or base method — check which object is actually passed)"))
        assertTrue(d.contains("`referenced_without_calling` (only passed as a value, such as a callback; not walked further)"))
        assertTrue(d.contains("`implicit_usage` (a framework calls it, so the chain may end there and still be in use)"))
    }

    @Test fun `调用链的说明写明节点可以接着查，被截断的节点要再查`() {
        val d = descriptions().getValue("call_hierarchy")
        assertTrue(d.contains("Every node carries its file, line, and column, so any node can be queried again."))
        assertTrue(d.contains("Callers in files the IDE cannot analyze are listed as `unanalyzed_mentions`"))
        assertTrue(d.contains("nodes marked `not_expanded` or `unanalyzed_not_checked` were cut off by time or size — query them again if they matter."))
    }

    @Test fun `继承的说明讲清往上往下两个方向，并提醒互相重写的成员一起改`() {
        val d = descriptions().getValue("type_hierarchy")
        assertTrue(d.contains("up (`direction: supers`: what it overrides, implements, or extends)"))
        assertTrue(d.contains("down (`implementations`: what overrides, implements, or extends it)"))
        assertTrue(d.contains("Members that override or implement each other must change together."))
    }

    @Test fun `大纲的说明讲清返回什么、怎么交给另外三个工具、不替代阅读、哪些不列出、建索引时和不支持时怎样`() {
        val d = descriptions().getValue("file_outline")
        assertTrue(d.contains("Returns each declaration as a tree with its signature, kind, line, column, and end line; types also list the parents they declare (`supers`) with file and line."))
        assertTrue(d.contains("Pass any entry's `line`, `column`, and plain name as `symbol` to `find_references`, `call_hierarchy`, or `type_hierarchy`."))
        assertTrue(d.contains("It is an overview, not the code: read in full whatever you will change or draw a conclusion about."))
        assertTrue(d.contains("Inherited members and local variables are not listed, and missing `supers` does not mean there are no parents."))
        assertTrue(d.contains("it works while the IDE is still indexing (then without parents, marked `supers_skipped`)"))
        assertTrue(d.contains("Answers `language_not_supported` for file types without a structure view."))
        assertFalse("节点里没有 file 字段，不能说节点的 file", d.contains("each node's file"))
        assertFalse("不再有时限、也不会标不全", d.contains("supers_incomplete"))
        assertFalse("不能写成替代阅读", d.contains("only the parts you need"))
    }

    /** 关掉 IDEA MCP 时智能体照样读得到这些说明：提到没挂的工具，它会去调。 */
    @Test fun `每个工具的说明和参数说明都不提别的服务的工具`() {
        val tools = toolList()
        assertEquals(5, tools.size)
        for (tool in tools) {
            val text = tool.toString()
            val name = tool["name"].asString
            assertFalse(name, text.contains("analyze_calls"))
            assertFalse(name, text.contains("search_symbol"))
            assertFalse(name, text.contains("IDEA MCP"))
        }
    }

    /** 三个 CLI 共用一份说明：点了某一家自带工具或扩展的名字，另外两家读到就对不上。 */
    @Test fun `每个工具的说明都不点任何一家 CLI 自带工具或扩展的名字`() {
        val names = listOf("grep", "Grep", "ripgrep", "`rg`", "Glob", "pi-lens", "Claude", "Codex", "Pi ")
        for ((tool, text) in descriptions()) {
            for (name in names) assertFalse("$tool 提到了 $name", text.contains(name))
        }
        assertEquals(setOf("find_references", "call_hierarchy", "type_hierarchy", "file_outline", "design_brief"), descriptions().keys)
    }

    /** 说明每轮都要发给模型；越写越长会把「什么时候用」淹掉，所以给每个设一个上限。 */
    @Test fun `五个工具的说明各自不超过 1800 个字符`() {
        val d = descriptions()
        assertTrue("查用法 ${d.getValue("find_references").length}", d.getValue("find_references").length <= 1800)
        assertTrue("调用链 ${d.getValue("call_hierarchy").length}", d.getValue("call_hierarchy").length <= 1800)
        assertTrue("继承 ${d.getValue("type_hierarchy").length}", d.getValue("type_hierarchy").length <= 1800)
        assertTrue("大纲 ${d.getValue("file_outline").length}", d.getValue("file_outline").length <= 1800)
        assertTrue("交底 ${d.getValue("design_brief").length}", d.getValue("design_brief").length <= 1800)
    }

    @Test fun `列号参数的说明讲清它和名字一起给时用来挑同一行的同名符号`() {
        val column = toolList()[0].getAsJsonObject("inputSchema").getAsJsonObject("properties").getAsJsonObject("column")["description"].asString
        assertTrue(column.contains("together with symbol it picks among several occurrences of that name on the line (e.g. two overloads), nearest first."))
    }

    @Test fun `继承的两个方向原样交给后端`() {
        val backend = Backend()
        reply(backend, "type_hierarchy", """{"file":"a.go","line":3,"direction":"supers"}""")
        reply(backend, "type_hierarchy", """{"file":"a.go","line":3,"direction":"implementations"}""")
        val query = CodeQuery("a.go", 3)
        assertEquals(listOf("types supers $query", "types implementations $query"), backend.calls)
    }

    @Test fun `初始化报告代码导航服务名`() = runBlocking {
        val reply = CodeMcpProtocol(Backend(), this).receive(json("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")).body!!.await()
        assertEquals("imux_code", reply.getAsJsonObject("result").getAsJsonObject("serverInfo")["name"].asString)
    }

    @Test fun `查引用把位置参数原样交给后端，未给的取默认值`() {
        val backend = Backend()
        reply(backend, "find_references", """{"file":"a.go","line":3}""")
        reply(backend, "find_references", """{"file":"a.go","line":3,"column":7,"symbol":"Run","include_libraries":true,"max_results":5}""")
        assertEquals(listOf(
            "refs ${CodeQuery("a.go", 3)}",
            "refs ${CodeQuery("a.go", 3, 7, "Run", true, 5)}",
        ), backend.calls)
    }

    @Test fun `调用链两个方向的默认深度分别是 3 和 1，显式深度封顶 6`() {
        val backend = Backend()
        reply(backend, "call_hierarchy", """{"file":"a.go","line":3,"direction":"callers"}""")
        reply(backend, "call_hierarchy", """{"file":"a.go","line":3,"direction":"callees"}""")
        reply(backend, "call_hierarchy", """{"file":"a.go","line":3,"direction":"callers","depth":99}""")
        val query = CodeQuery("a.go", 3)
        assertEquals(listOf("calls callers 3 $query", "calls callees 1 $query", "calls callers 6 $query"), backend.calls)
    }

    @Test fun `结果条数上限封顶 1000`() {
        val backend = Backend()
        reply(backend, "find_references", """{"file":"a.go","line":3,"max_results":50000}""")
        assertEquals(listOf("refs ${CodeQuery("a.go", 3, limit = 1000)}"), backend.calls)
    }

    @Test fun `后端失败结果标为 isError，成功不标`() = runBlocking {
        val failing = object : CodeToolsBackend {
            override suspend fun references(query: CodeQuery) = CodeToolResult(JsonObject().apply { addProperty("reason", "indexing") }, failed = true)
            override suspend fun callHierarchy(query: CodeQuery, direction: CallDirection, depth: Int) = CodeToolResult(JsonObject())
            override suspend fun typeHierarchy(query: CodeQuery, direction: HierarchyDirection) = CodeToolResult(JsonObject())
            override suspend fun fileOutline(file: String, limit: Int) = CodeToolResult(JsonObject())
            override suspend fun designBrief(query: CodeQuery) = CodeToolResult(JsonObject())
        }
        val protocol = CodeMcpProtocol(failing, this)
        val refs = protocol.receive(call("find_references", """{"file":"a.go","line":1}""")).body!!.await().getAsJsonObject("result")
        assertTrue(refs["isError"].asBoolean)
        assertEquals("indexing", refs.getAsJsonObject("structuredContent")["reason"].asString)
        val calls = protocol.receive(call("call_hierarchy", """{"file":"a.go","line":1,"direction":"callers"}""")).body!!.await().getAsJsonObject("result")
        assertFalse(calls["isError"].asBoolean)
    }

    @Test fun `非法参数被拒绝且不调用后端`() {
        val backend = Backend()
        val rejected = listOf(
            "find_references" to """{"file":"a.go"}""",
            "find_references" to """{"line":1}""",
            "find_references" to """{"file":"","line":1}""",
            "find_references" to """{"file":"a.go","line":0}""",
            "find_references" to """{"file":"a.go","line":1.5}""",
            "find_references" to """{"file":"a.go","line":"1"}""",
            "find_references" to """{"file":"a.go","line":1,"column":0}""",
            "find_references" to """{"file":"a.go","line":1,"symbol":""}""",
            "find_references" to """{"file":"a.go","line":1,"include_libraries":"yes"}""",
            "find_references" to """{"file":"a.go","line":1,"max_results":0}""",
            "find_references" to """{"file":"a.go","line":1,"direction":"callers"}""",
            "call_hierarchy" to """{"file":"a.go","line":1}""",
            "call_hierarchy" to """{"file":"a.go","line":1,"direction":"up"}""",
            "call_hierarchy" to """{"file":"a.go","line":1,"direction":"callers","depth":0}""",
            "call_hierarchy" to """{"file":"a.go","line":1,"direction":"callers","session":"x"}""",
            "type_hierarchy" to """{"file":"a.go","line":1}""",
            "type_hierarchy" to """{"file":"a.go","line":1,"direction":"callers"}""",
            "type_hierarchy" to """{"file":"a.go","line":1,"direction":"supers","depth":2}""",
            "analyze_calls" to """{"file":"a.go","line":1}""",
        )
        for ((name, args) in rejected) {
            val error = reply(backend, name, args).getAsJsonObject("error")
            assertNotNull("$name $args 应被拒绝", error)
            assertEquals(-32602, error["code"].asInt)
        }
        assertEquals(emptyList<String>(), backend.calls)
    }

    @Test fun `按名字在行内定位只认完整标识符`() {
        assertEquals(listOf(5), wordOffsets("func Run(r Runner) { Run2() }", "Run"))
        assertEquals(listOf(0, 8), wordOffsets("foo.bar(foo)", "foo"))
        assertEquals(listOf(2), wordOffsets("a \$x", "\$x"))
        assertEquals(emptyList<Int>(), wordOffsets("myRun_x RunX", "Run"))
        assertEquals(emptyList<Int>(), wordOffsets("anything", ""))
    }

    @Test fun `名字不在给的行上时按远近给出附近出现它的行，只认完整标识符且不超出窗口`() {
        val lines = listOf("a", "fun acquire()", "b", "c", "myacquire2", "acquire(x)", "d")
        fun text(n: Int) = lines[n - 1]
        assertEquals(listOf(6, 2), nearbyLines(5, lines.size, "acquire", text = ::text))
        assertEquals(listOf(6), nearbyLines(5, lines.size, "acquire", max = 1, text = ::text))
        assertEquals(listOf(6), nearbyLines(7, lines.size, "acquire", window = 2, text = ::text))
        assertEquals(emptyList<Int>(), nearbyLines(4, lines.size, "missing", text = ::text))
    }
}
