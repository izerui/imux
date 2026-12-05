package com.github.izerui.imux.code.design

internal class DesignRecognizer(private val index: DesignIndex) {
    /**
     * 轻量模式只为认出设计：库契约仍查登记处来判定，工程内契约与按命名推测的不查登记处和测试；都不挑参照例子、不输出对应测试。
     *
     * 目标本身也可能是契约：准备新增同类时指向的是共同接口，它的祖先里没有它自己。所以祖先查完后，
     * 再把目标当契约查一次它的实现；规则与祖先契约相同（同类至少 2 个、库契约要有登记处），参照仍按真实目标的目录挑。
     */
    fun brief(target: TypeRef, full: Boolean = true): DesignBrief {
        val designs = mutableListOf<Design>()
        if (!index.timeLeft()) return DesignBrief(target, designs, false)
        val contracts = index.supertypes(target).filter(::isContract)
            .distinctBy { it.qualifiedName }.sortedBy { it.qualifiedName }
            .filter { it.qualifiedName != target.qualifiedName }
        val candidates = if (isContract(target)) contracts + target else contracts
        val searches = Searches()
        // 先按同类身份分组，再搜登记处与测试，避免祖先链重复做昂贵查询。
        val groups = linkedMapOf<Set<Pair<String, String>>, MutableList<Pair<TypeRef, List<TypeRef>>>>()
        for (contract in candidates) {
            if (!index.timeLeft()) break
            val members = members(index.implementations(contract))
            if (members.size >= 2) {
                groups.getOrPut(members.map(::identity).toSet()) { mutableListOf() }.add(contract to members)
            }
        }
        val selectedDesigns = groups.values.flatMap { group ->
            if (group.size == 1) group else {
                val ancestors = group.associate { identity(it.first) to index.supertypes(it.first).map(::identity).toSet() }
                // 只去掉已证明存在更具体契约的祖先；互不相干或关系不明的契约分别保留。
                // 异常循环关系无法分出具体程度时，保留原顺序中的首项。
                group.filterIndexed { position, candidate ->
                    group.withIndex().none { (otherPosition, other) ->
                        otherPosition != position &&
                            identity(candidate.first) in ancestors.getValue(identity(other.first)) &&
                            (identity(other.first) !in ancestors.getValue(identity(candidate.first)) || otherPosition < position)
                    }
                }
            }
        }
        for (selected in selectedDesigns) {
            val (contract, members) = selected
            val design = design(target, contract.qualifiedName, contract, null, members, full, searches)
            if (contract.inProject || design.registries.isNotEmpty()) designs += design
            if (!index.timeLeft()) return DesignBrief(target, designs, false)
        }
        if (designs.isEmpty()) {
            if (!index.timeLeft()) return DesignBrief(target, designs, false)
            namingDesign(target, full, searches)?.let(designs::add)
        }
        return DesignBrief(target, designs, index.timeLeft())
    }

    private fun identity(type: TypeRef): Pair<String, String> = type.qualifiedName to type.file

    // 缓存仅属于本次识别，不跨调用保留可能过时或超时的搜索结果。
    private inner class Searches {
        private val references = mutableMapOf<Pair<String, String>, Set<String>>()
        private val tests = mutableMapOf<Pair<String, String>, List<String>>()
        fun references(member: TypeRef): Set<String> =
            references.getOrPut(identity(member)) { index.referencingFiles(member) }
        fun tests(member: TypeRef): List<String> =
            tests.getOrPut(identity(member)) { index.testFilesReferencing(member).distinct().sorted() }
    }

    /** 能当契约的类型：不是测试代码里的，也不在通用父类型名单里。 */
    private fun isContract(type: TypeRef): Boolean =
        !type.inTest && type.qualifiedName !in UNIVERSAL_SUPERTYPES &&
            UNIVERSAL_SUPERTYPE_PREFIXES.none(type.qualifiedName::startsWith)

    private fun members(types: List<TypeRef>): List<TypeRef> = types
        .filter { it.inProject && !it.inTest }
        .distinctBy(::identity)
        .sortedWith(compareBy<TypeRef> { it.name }.thenBy { it.qualifiedName })

    private fun design(
        target: TypeRef, key: String, contract: TypeRef?, suffix: String?, members: List<TypeRef>, full: Boolean, searches: Searches,
    ): Design {
        // 轻量模式（提醒）只要认出设计：工程内契约与按命名推测的设计不靠登记处判定，不必对每个同类搜一遍引用。
        if (!full && contract?.inProject != false) return Design(key, contract, suffix, members, emptyList(), null, emptyList())
        // 库契约要靠登记处判定；测试文件也参与登记处排除，所以这项查询轻量模式也不能跳过。
        val tests = members.associateWith { searches.tests(it) }
        val excludedFiles = members.map { it.file }.toSet() + tests.values.flatten()
        val coverage = mutableMapOf<String, Int>()
        for (member in members) {
            for (file in searches.references(member) - excludedFiles) {
                coverage[file] = coverage.getOrDefault(file, 0) + 1
            }
        }
        val threshold = maxOf(2, (members.size + 1) / 2)
        val registries = coverage.filterValues { it >= threshold }
            .map { (file, covers) -> Registry(file, covers) }
            .sortedWith(compareByDescending<Registry> { it.covers }.thenBy { it.file })
        val alternatives = members.filter { identity(it) != identity(target) }
        val reference = if (full) alternatives.ifEmpty { members }.minWithOrNull(
            compareBy<TypeRef> { it.inTest }
                .thenBy { it.isAbstract }
                .thenBy { tests.getValue(it).isEmpty() }
                .thenBy { directory(it) != directory(target) }
                .thenBy { it.name }
                .thenBy { it.qualifiedName },
        ) else null
        return Design(key, contract, suffix, members, registries, reference, reference?.let { tests.getValue(it) }.orEmpty())
    }

    private fun namingDesign(target: TypeRef, full: Boolean, searches: Searches): Design? {
        val neighbors = members(index.typesInDirectory(target)).filter { directory(it) == directory(target) }
        val words = words(target.name)
        // 从最长词尾开始，只接受完整 PascalCase 单词，不能把 Mishandler 当成 *Handler。
        for (start in words.indices) {
            val suffixWords = words.drop(start)
            val matching = neighbors.filter { words(it.name).takeLast(suffixWords.size) == suffixWords }
            if (matching.size >= 3) {
                val suffix = suffixWords.joinToString("")
                return design(target, "naming:${directory(target)}/*$suffix", null, suffix, matching, full, searches)
            }
        }
        return null
    }

    private fun directory(type: TypeRef): String = type.file.replace('\\', '/').substringBeforeLast('/', "")

    private fun words(name: String): List<String> {
        val words = Regex("[A-Z]+(?=[A-Z][a-z]|$)|[A-Z][a-z0-9]*").findAll(name).map { it.value }.toList()
        return if (words.joinToString("") == name) words else emptyList()
    }
}
