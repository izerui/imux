package com.github.izerui.imux.code.design

import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.code.isTypeDeclarationRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 不启动 IDE 的套件只守接线：平台搜索是否真的给出实现和引用，须在 IDE 里验证。 */
class PsiDesignIndexSourceTest {
    private val index = SourceCode("src/main/kotlin/com/github/izerui/imux/code/design/PsiDesignIndex.kt")
    private val navigator = SourceCode("src/main/kotlin/com/github/izerui/imux/code/CodeNavigator.kt")
    private val session = SourceCode("src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt")
    private fun SourceCode.wired(fragment: String) = assertTrue(fragment, compact(normalized).contains(compact(fragment)))
    private fun SourceCode.count(fragment: String) = compact(normalized).split(compact(fragment)).size - 1

    @Test fun `实现查询只在工程范围内找`() {
        index.wired("DefinitionsScopedSearch.search(element, projectScope)")
        index.wired("ReferencesSearch.search(element, projectScope)")
        index.wired("GlobalSearchScope.projectScope(")
        assertFalse("不能在含库的范围里找实现或登记处", index.normalized.contains("allScope("))
    }

    /**
     * 提醒按设计键记「已领过交底」：三个方法若各建一份识别器、各自认目标，键就可能对不上。
     * 索引要单独拿来把声明换成 TypeRef，所以识别器建在 `designIndex` 上，而不是 `DesignRecognizer(PsiDesignIndex(…))` 一行写完。
     */
    @Test fun `交底和设计键都经由同一个识别器`() {
        assertEquals("索引只建一份", 1, navigator.count("PsiDesignIndex("))
        assertEquals("识别器只在一处建", 1, navigator.count("DesignRecognizer(designIndex)"))
        navigator.wired("private val designIndex by lazy { PsiDesignIndex(project, scanDeadline,")
        assertTrue("交底", navigator.bodyAfter("fun designBrief(query: CodeQuery): CodeToolResult", '{').contains("designBriefOf("))
        assertTrue("设计键", navigator.bodyAfter("fun designKeysAt(query: CodeQuery): List<String>", '{').contains("designBriefOf("))
        assertTrue("文件提醒", navigator.bodyAfter("fun designHitsOfFile(path: String): List<DesignHit>", '{').contains("designBriefOf("))
    }

    /**
     * 外层超时会整个取消识别、结果为空（编辑侧不提醒、领单侧记不上「已领」）；识别器自己的时限更早，
     * 才能到点截断、交回已认出的部分。两个提醒入口都要把这个时限传给 CodeNavigator，而不是用它默认的 40 秒。
     */
    @Test fun `提醒识别交给识别器的时限短于外层超时且两个入口都传了`() {
        fun millis(name: String) = Regex("""const val $name = ([\d_]+)L""").find(session.normalized)!!
            .groupValues[1].replace("_", "").toLong()
        val scan = millis("DESIGN_SCAN_BUDGET_MS")
        val outer = millis("DESIGN_QUERY_TIMEOUT_MS")
        assertTrue("识别器时限 $scan ms 须短于外层 $outer ms", scan < outer)
        val query = session.compact(session.bodyAfter("private suspend fun <T> designQuery(", '{'))
        assertTrue("时限按识别器预算计算", query.contains(session.compact("val deadline = System.nanoTime() + DESIGN_SCAN_BUDGET_MS * 1_000_000")))
        assertTrue("外层用另一个超时兜底", query.contains(session.compact("withTimeoutOrNull(DESIGN_QUERY_TIMEOUT_MS)")))
        assertTrue("读锁里把时限交给识别", query.contains(session.compact("{ block(target, CodeNavigator(project, deadline, view)) }")))
        session.wired("resolveFile = { path -> designQuery(project, diskSync, path) { file, navigator -> navigator.designHitsOfFile(file) } }")
        session.wired("resolveBrief = { query -> designQuery(project, diskSync, query.file) { file, navigator -> navigator.designKeysAt(query.copy(file = file)) } }")
        assertEquals("提醒路径不能再用默认时限新建 CodeNavigator", 0, session.count("CodeNavigator(project)"))
        navigator.wired("private val scanDeadline: Long = System.nanoTime() + QUERY_SCAN_BUDGET_NANOS")
    }

    @Test fun `交底按请求的上限列同类并封顶`() {
        navigator.wired("designBriefJson(brief, query.limit.coerceAtMost(CodeMcpProtocol.BRIEF_MAX_LIMIT))")
    }

    @Test fun `类型声明按语法节点认出，XML 标签和函数不算`() {
        assertTrue("Kotlin/Java 类", isTypeDeclarationRole("CLASS"))
        assertTrue("Kotlin object", isTypeDeclarationRole("OBJECT_DECLARATION"))
        assertTrue("Python 类", isTypeDeclarationRole("Py:CLASS_DECLARATION"))
        assertTrue("Go 类型", isTypeDeclarationRole("TYPE_SPEC"))
        assertTrue("TS 类", isTypeDeclarationRole("TypeScript:TYPESCRIPT_CLASS"))
        assertTrue("TS 接口", isTypeDeclarationRole("TypeScript:TYPESCRIPT_INTERFACE"))
        assertFalse("XML 标签", isTypeDeclarationRole("XML_TAG"))
        assertFalse("函数", isTypeDeclarationRole("FUN"))
        assertFalse("方法", isTypeDeclarationRole("METHOD"))
        assertFalse("没有节点", isTypeDeclarationRole(null))
    }

    /** Java 插件是可选依赖：没装时，引用了它的类一加载就失败，整个交底工具跟着坏。 */
    @Test fun `判断抽象不依赖可选的 Java 插件`() {
        assertFalse(index.normalized.contains("PsiModifierListOwner"))
        assertFalse(index.normalized.contains("com.intellij.psi.PsiClass"))
    }
}
