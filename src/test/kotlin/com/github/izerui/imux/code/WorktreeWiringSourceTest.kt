package com.github.izerui.imux.code

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 不启动 IDE 的套件只守路径换算的接线；换算本身的逻辑见 `WorktreePathsTest`。 */
class WorktreeWiringSourceTest {
    private val service = SourceCode("src/main/kotlin/com/github/izerui/imux/code/CodeMcpService.kt")
    private val navigator = SourceCode("src/main/kotlin/com/github/izerui/imux/code/CodeNavigator.kt")
    private val index = SourceCode("src/main/kotlin/com/github/izerui/imux/code/design/PsiDesignIndex.kt")
    private val session = SourceCode("src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt")
    private fun SourceCode.has(fragment: String) = compact(normalized).contains(compact(fragment))
    private fun SourceCode.count(fragment: String) = compact(normalized).split(compact(fragment)).size - 1

    @Test fun `提醒的两条识别都先换算路径`() {
        session.assertSameCode("编辑文件经过公共换算入口", """
            { path -> designQuery(project, diskSync, path) { file, navigator -> navigator.designHitsOfFile(file) } }
        """, session.bodyAfter("resolveFile =", '{'))
        session.assertSameCode("领交底经过公共换算入口并保留查询位置", """
            { query -> designQuery(project, diskSync, query.file) { file, navigator -> navigator.designKeysAt(query.copy(file = file)) } }
        """, session.bodyAfter("resolveBrief =", '{'))
        val body = session.compact(session.bodyAfter("private suspend fun <T> designQuery(", '{'))
        assertTrue("复用代码工具的换算与未映射回退", body.contains(session.compact("""
            val mapped = mapQueryPath(project, file)
            val target = mapped?.mainPath ?: file
            val view = mapped?.view ?: PathView.DIRECT
            diskSync.sync(target)
        """)))
        assertTrue("读锁里识别主目录文件并按同一视角生成设计键", body.contains(session.compact("""
            constrainedReadAction(ReadConstraint.inSmartMode(project), ReadConstraint.withDocumentsCommitted(project)) {
                block(target, CodeNavigator(project, deadline, view))
            }
        """)))
    }

    @Test fun `五个查询都先换算路径再查`() {
        assertTrue("references", service.has("override suspend fun references(query: CodeQuery) = run(query) { q, navigator -> navigator.references(q) }"))
        assertTrue("callHierarchy", service.has("run(query) { q, navigator -> navigator.callHierarchy(q, direction, depth) }"))
        assertTrue("typeHierarchy", service.has("run(query) { q, navigator -> navigator.typeHierarchy(q, direction) }"))
        assertTrue("fileOutline", service.has("run(file, needsIndex = false) { path, navigator -> navigator.fileOutline(path, limit) }"))
        assertTrue("designBrief", service.has("override suspend fun designBrief(query: CodeQuery) = run(query) { q, navigator -> navigator.designBrief(q) }"))
        assertEquals("查询不能绕过换算入口自建 CodeNavigator", 0, service.count("CodeNavigator(project)"))
        val run = service.bodyAfter("private suspend fun run(file: String, needsIndex: Boolean, block: (String, CodeNavigator) -> CodeToolResult): CodeToolResult", '{')
        assertTrue("入口换算", service.compact(run).contains(service.compact("val mapped = mapQueryPath(project, file)")))
        assertTrue("同步换算后的文件", service.compact(run).contains(service.compact("diskSync.sync(target)")))
        assertTrue("查询用换算后的文件与视角", service.compact(run).contains(service.compact("block(target, CodeNavigator(project, pathView = view))")))
        val query = service.bodyAfter("private suspend fun run(query: CodeQuery, block: (CodeQuery, CodeNavigator) -> CodeToolResult): CodeToolResult", '{')
        assertTrue("带行号的查询换上换算后的文件", service.compact(query).contains(service.compact("block(query.copy(file = file), navigator)")))
    }

    @Test fun `结果路径只经一个输出函数`() {
        assertFalse("PsiDesignIndex 不再自算路径", index.has("fun relativePath"))
        assertTrue("PsiDesignIndex 用导航器给的路径函数", navigator.has("PsiDesignIndex(project, scanDeadline, { supertypesOf(it, true) }, ::topLevelTypes, ::relativePath)"))
        val body = navigator.bodyAfter("private fun relativePath(file: PsiFile): String", '{')
        assertTrue("工程文件经视角输出", navigator.compact(body).contains("pathView.present(path,relative)"))
    }

    @Test fun `库路径不随请求改写`() {
        val find = navigator.bodyAfter("private fun findFile(path: String): VirtualFile?", '{')
        val jar = find.substring(find.indexOf("if (\"!/\" in resolved)"))
        assertTrue("jar 分支还在", jar.startsWith("if (\"!/\" in resolved)"))
        assertFalse("jar、jrt 分支不经过视角", jar.substringBefore("return LocalFileSystem").contains("pathView"))
        val present = navigator.compact(navigator.bodyAfter("private fun relativePath(file: PsiFile): String", '{'))
        val local = present.indexOf("if(!vf.isInLocalFileSystem)returnrelative")
        assertTrue("库文件先原样返回", local >= 0)
        assertTrue("库文件的判断在视角输出之前", local < present.indexOf("pathView.present("))
    }

    @Test fun `行号容错只在换算过的请求里启用`() {
        assertEquals("只有一处调用（另一处是定义）", 2, navigator.count("nearestLineWithSymbol("))
        assertTrue(
            "调用被换算条件包住",
            navigator.has("if (pathView.mapped && query.symbol != null && !symbolOnLine(document, query.line, query.symbol)) { nearestLineWithSymbol("),
        )
    }

    @Test fun `换算后主目录没有的文件报未索引`() {
        val open = navigator.compact(navigator.bodyAfter("private fun openFile(path: String): Opened", '{'))
        assertTrue(open.contains(navigator.compact("if (pathView.mapped) Opened.Failed(codeFailure(\"not_indexed\", NOT_INDEXED_MESSAGE))")))
    }

    @Test fun `打开文件的失败信息都按智能体视角回显路径`() {
        val open = navigator.bodyAfter("private fun openFile(path: String): Opened", '{')
        assertTrue("回显用的路径经视角换算", navigator.compact(open).contains(navigator.compact("val shown = pathView.present(path, path)")))
        assertTrue("找不到文件", open.contains("No file at \$shown."))
        assertTrue("打不开", open.contains("The IDE cannot open \$shown."))
        assertTrue("没有文本", open.contains("The IDE has no text for \$shown."))
        assertFalse("不再直接回显主目录路径", open.contains("\$path"))
    }
}
