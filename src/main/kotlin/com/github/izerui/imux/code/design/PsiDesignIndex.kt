package com.github.izerui.imux.code.design

import com.intellij.ide.actions.QualifiedNameProviderUtil
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.TestSourcesFilter
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor

/**
 * 用平台通用的搜索接口实现 [DesignIndex]：往下找实现走 [DefinitionsScopedSearch]，谁引用了它走 [ReferencesSearch]，
 * 测试代码问 [TestSourcesFilter]，都不分语言。往上找父类型、同一文件里有哪些类型由 `CodeNavigator` 传进来
 * （[supertypesOf]、[topLevelTypes]），沿用它按结构视图和声明头部的解析与缓存，不另写一套。
 *
 * 实现和引用都只在工程范围里找：库里的实现不算同类，库里的引用也不是登记处。
 * 搜索每取一条都看 [deadline]（`System.nanoTime()` 的时刻），过了就停，识别器据 [timeLeft] 标「未查完」。
 * 要求调用方已持有读锁。
 */
internal class PsiDesignIndex(
    private val project: Project,
    private val deadline: Long,
    private val supertypesOf: (PsiElement) -> List<PsiElement>,
    private val topLevelTypes: (PsiFile) -> List<PsiElement>,
) : DesignIndex {
    private val fileIndex = ProjectFileIndex.getInstance(project)
    private val projectScope = GlobalSearchScope.projectScope(project)
    private val elements = HashMap<TypeRef, PsiElement>()
    private val refs = HashMap<PsiElement, TypeRef?>()
    private val usages = HashMap<TypeRef, Usages>()
    private val implementationCache = HashMap<TypeRef, List<TypeRef>>()

    /** 引用它的文件（工程相对路径，不含它自己的文件）和其中的测试文件。 */
    private class Usages(val files: Set<String>, val tests: Set<String>)

    override fun timeLeft(): Boolean = System.nanoTime() < deadline

    /** 声明换成识别器用的 [TypeRef]；没有名字的（匿名类、lambda）返回 null。 */
    fun ref(element: PsiElement): TypeRef? = refs.getOrPut(element) {
        val name = (element as? PsiNamedElement)?.name?.takeIf { it.isNotBlank() } ?: return@getOrPut null
        val navigation = element.navigationElement ?: element
        val file = navigation.containingFile ?: element.containingFile ?: return@getOrPut null
        val vf = file.virtualFile
        val path = relativePath(file)
        // 拿不到全名的语言（Go 等没登记全名的插件）用「文件#名字」当键：同一文件里类型名不会重复。
        val qualified = QualifiedNameProviderUtil.getQualifiedName(element)?.takeIf { it.isNotBlank() } ?: "$path#$name"
        TypeRef(
            qualifiedName = qualified,
            name = name,
            file = path,
            line = lineOf(navigation, file),
            inProject = vf != null && fileIndex.isInContent(vf),
            inTest = vf != null && isTest(vf),
            isAbstract = isAbstract(navigation),
        ).also { elements[it] = element }
    }

    override fun supertypes(type: TypeRef): List<TypeRef> {
        val element = elements[type] ?: return emptyList()
        return supertypesOf(element).mapNotNull(::ref).filter { it != type }
    }

    /** 同一契约可能被问多次（一个文件里几个类型实现同一个接口），搜一次就缓存；查到一半超时的不缓存。 */
    override fun implementations(contract: TypeRef): List<TypeRef> {
        implementationCache[contract]?.let { return it }
        val element = elements[contract] ?: return emptyList()
        val result = mutableListOf<TypeRef>()
        DefinitionsScopedSearch.search(element, projectScope).forEach(Processor { definition ->
            if (!timeLeft() || result.size >= DESIGN_IMPLEMENTATION_LIMIT) return@Processor false
            if (definition != element) ref(definition)?.takeIf { it != contract }?.let(result::add)
            true
        })
        if (timeLeft()) implementationCache[contract] = result
        return result
    }

    override fun referencingFiles(type: TypeRef): Set<String> = usagesOf(type).files

    override fun testFilesReferencing(type: TypeRef): List<String> = usagesOf(type).tests.sorted()

    override fun typesInDirectory(type: TypeRef): List<TypeRef> {
        val directory = elements[type]?.let { (it.navigationElement ?: it).containingFile?.containingDirectory } ?: return emptyList()
        val result = mutableListOf<TypeRef>()
        for (file in directory.files) {
            if (!timeLeft()) break
            topLevelTypes(file).mapNotNullTo(result, ::ref)
        }
        return result
    }

    /** 登记处和测试共用一次引用搜索：嵌入片段（字符串里注入的代码等）记到宿主文件上。查到一半超时的不缓存。 */
    private fun usagesOf(type: TypeRef): Usages {
        usages[type]?.let { return it }
        val element = elements[type] ?: return Usages(emptySet(), emptySet())
        val files = LinkedHashSet<String>()
        val tests = LinkedHashSet<String>()
        val injection = InjectedLanguageManager.getInstance(project)
        ReferencesSearch.search(element, projectScope).forEach(Processor { reference ->
            if (!timeLeft()) return@Processor false
            val file = injection.getTopLevelFile(reference.element) ?: return@Processor true
            val path = relativePath(file)
            if (path == type.file) return@Processor true
            files += path
            file.virtualFile?.takeIf(::isTest)?.let { tests += path }
            true
        })
        return Usages(files, tests).also { if (timeLeft()) usages[type] = it }
    }

    private fun isTest(vf: VirtualFile) = TestSourcesFilter.isTestSources(vf, project)

    /** 名字所在的行（1 起）；没有文本的（IDE 生成的声明）记 0。 */
    private fun lineOf(navigation: PsiElement, file: PsiFile): Int {
        val document = PsiDocumentManager.getInstance(project).getDocument(file) ?: return 0
        val anchor = (navigation as? PsiNameIdentifierOwner)?.nameIdentifier ?: navigation
        val offset = anchor.textRange?.startOffset?.takeIf { it <= document.textLength } ?: return 0
        return document.getLineNumber(offset) + 1
    }

    /**
     * 是否抽象（挑参照例子时排在后面）：看名字前面的修饰词里有没有 abstract、interface、sealed。
     * 不用 Java 的 `PsiModifierListOwner`：它属于可选依赖 Java 插件，没装时这个类加载就会失败；
     * 也不看整段文本，Java 类的文本含文档注释，注释里写了 abstract 会误判。判不出（如 Python 的 ABC）当 false。
     */
    private fun isAbstract(element: PsiElement): Boolean {
        val name = (element as? PsiNameIdentifierOwner)?.nameIdentifier ?: return false
        val stop = name.textRange?.startOffset ?: return false
        var leaf = PsiTreeUtil.firstChild(element).takeIf { it != element } ?: return false
        while (leaf.textRange.startOffset < stop) {
            if (PsiTreeUtil.getParentOfType(leaf, PsiComment::class.java, false) == null && leaf.text in ABSTRACT_WORDS) return true
            leaf = PsiTreeUtil.nextLeaf(leaf) ?: return false
        }
        return false
    }

    private fun relativePath(file: PsiFile): String {
        val path = file.virtualFile?.path ?: return file.name
        val base = project.basePath ?: return path
        return if (path.startsWith("$base/")) path.removePrefix("$base/") else path
    }

    private companion object {
        val ABSTRACT_WORDS = setOf("abstract", "interface", "sealed")
    }
}

/**
 * 一个契约最多取这么多实现：再多也只列前若干个，搜下去只会拖慢整次查询。
 * 封顶时 member_count 也就停在这里，`design_brief` 的参数说明据此如实写明，不承诺完整数量。
 */
internal const val DESIGN_IMPLEMENTATION_LIMIT = 500
