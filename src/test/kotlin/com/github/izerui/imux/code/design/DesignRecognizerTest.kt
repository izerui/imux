package com.github.izerui.imux.code.design

import org.junit.Assert.*
import org.junit.Test

class DesignRecognizerTest {
    private fun type(name: String, dir: String = "app") =
        TypeRef("app.$name", name, "$dir/$name.kt", 1, true, false, false)

    private val target = type("A")
    private val other = type("B")
    private val contract = type("Handler").copy(isAbstract = true)

    private class FakeIndex : DesignIndex {
        val parents = mutableMapOf<TypeRef, List<TypeRef>>()
        val implementations = mutableMapOf<TypeRef, List<TypeRef>>()
        val references = mutableMapOf<TypeRef, Set<String>>()
        val tests = mutableMapOf<TypeRef, List<String>>()
        var neighbors = emptyList<TypeRef>()
        var remaining: () -> Boolean = { true }
        val queriedContracts = mutableListOf<TypeRef>()
        override fun supertypes(type: TypeRef) = parents[type].orEmpty()
        override fun implementations(contract: TypeRef): List<TypeRef> {
            queriedContracts += contract
            return implementations[contract].orEmpty()
        }
        val referenceQueries = mutableListOf<TypeRef>()
        val testQueries = mutableListOf<TypeRef>()
        override fun referencingFiles(type: TypeRef) = references[type].orEmpty().also { referenceQueries += type }
        override fun testFilesReferencing(type: TypeRef) = tests[type].orEmpty().also { testQueries += type }
        override fun typesInDirectory(type: TypeRef) = neighbors
        override fun timeLeft() = remaining()
    }

    private fun graph(parent: TypeRef = contract, members: List<TypeRef> = listOf(other, target)) = FakeIndex().apply {
        parents[target] = listOf(parent)
        implementations[parent] = members
    }

    private fun chain(): Pair<FakeIndex, List<TypeRef>> {
        // 故意让最具体的契约排在最后，避免靠名称排序碰巧通过。
        val contracts = listOf("ZSpecific", "MMiddle", "AGeneral").map { type(it).copy(inProject = false) }
        return FakeIndex().apply {
            parents[target] = contracts
            parents[contracts[0]] = contracts.drop(1)
            parents[contracts[1]] = contracts.drop(2)
            contracts.forEach { implementations[it] = listOf(target, other) }
            references[target] = setOf("plugin.xml")
            references[other] = setOf("plugin.xml")
        } to contracts
    }

    @Test fun `同一组同类经多层契约只算一套设计`() {
        val (index, contracts) = chain()
        val full = DesignRecognizer(index).brief(target)
        assertEquals(listOf(contracts.first().qualifiedName), full.designs.map { it.key })
        assertEquals(listOf(Registry("plugin.xml", 2)), full.designs.single().registries)
        assertEquals(listOf(target, other), index.referenceQueries)
        assertEquals(listOf(target, other), index.testQueries)
        index.referenceQueries.clear()
        index.testQueries.clear()
        val light = DesignRecognizer(index).brief(target, full = false)
        assertEquals(listOf(contracts.first().qualifiedName), light.designs.map { it.key })
        assertEquals(listOf(Registry("plugin.xml", 2)), light.designs.single().registries)
        assertEquals(listOf(target, other), index.referenceQueries)
        assertEquals(listOf(target, other), index.testQueries)
    }

    @Test fun `同类不同的多层契约仍各算一套`() {
        val (index, contracts) = chain()
        index.implementations[contracts.last()] = listOf(target, other, type("C"))
        val designs = DesignRecognizer(index).brief(target).designs
        assertEquals(listOf(contracts.last().qualifiedName, contracts.first().qualifiedName), designs.map { it.key })
        assertEquals(listOf(target, other, type("C")), designs[0].members)
        assertEquals(listOf(target, other), designs[1].members)
    }

    @Test fun `参照例子不选目标自己`() {
        val index = graph().apply { tests[target] = listOf("ATest.kt") }
        val moved = target.copy(line = 99)
        index.parents[moved] = listOf(contract)
        val design = DesignRecognizer(index).brief(moved).designs
        assertEquals(other, design.single().reference)
        assertEquals(other, DesignRecognizer(index).brief(target).designs.single().reference)
    }

    @Test fun `每个同类的引用只查一次`() {
        val (index, contracts) = chain()
        // 同时保留重叠但不同的集合，防止只做分组就误以为缓存生效。
        val extra = type("C")
        index.implementations[contracts.last()] = listOf(target, other, extra)
        DesignRecognizer(index).brief(target)
        for (member in listOf(target, other, extra)) {
            assertEquals(member.name, 1, index.referenceQueries.count { it == member })
            assertEquals(member.name, 1, index.testQueries.count { it == member })
        }
    }

    @Test fun `同名成员位于不同文件时不合并集合`() {
        val parent = type("Plugin")
        val elsewhere = other.copy(file = "elsewhere/B.kt")
        val index = graph().apply {
            parents[target] = listOf(contract, parent)
            implementations[parent] = listOf(target, other, elsewhere)
        }
        val designs = DesignRecognizer(index).brief(target).designs
        assertEquals(listOf(contract.qualifiedName, parent.qualifiedName), designs.map { it.key })
        assertEquals(setOf(target.file, other.file, elsewhere.file), designs[1].members.map { it.file }.toSet())
    }

    @Test fun `重复识别重新查询引用而不沿用上次缓存`() {
        val index = graph()
        val recognizer = DesignRecognizer(index)
        assertTrue(recognizer.brief(target).designs.single().registries.isEmpty())
        index.references[target] = setOf("plugin.xml")
        index.references[other] = setOf("plugin.xml")
        assertEquals(listOf(Registry("plugin.xml", 2)), recognizer.brief(target).designs.single().registries)
        assertEquals(listOf(target, other, target, other), index.referenceQueries)
        assertEquals(listOf(target, other, target, other), index.testQueries)
    }

    @Test fun `工程接口有两个以上实现就算一套设计`() {
        val result = DesignRecognizer(graph()).brief(target)
        assertEquals("app.Handler", result.designs.single().key)
        assertEquals(listOf("A", "B"), result.designs.single().members.map { it.name })
        assertTrue(result.complete)
    }

    @Test fun `工程接口只有一个实现不算设计`() {
        assertTrue(DesignRecognizer(graph(members = listOf(target))).brief(target).designs.isEmpty())
    }

    @Test fun `通用父类型一律排除`() {
        val excluded = listOf(
            "java.lang.Object", "kotlin.Any", "java.lang.Enum", "kotlin.Enum", "java.lang.Record",
            "java.lang.Runnable", "java.util.concurrent.Callable", "java.lang.AutoCloseable", "java.io.Closeable",
            "java.io.Serializable", "java.lang.Cloneable", "java.lang.Comparable", "kotlin.Comparable",
            "java.lang.Iterable", "kotlin.collections.Iterable", "com.intellij.openapi.Disposable",
        )
        assertEquals(excluded.toSet(), UNIVERSAL_SUPERTYPES)
        assertEquals(listOf("kotlin.Function", "kotlin.jvm.functions.Function"), UNIVERSAL_SUPERTYPE_PREFIXES)
        for (name in excluded + listOf("kotlin.Function2", "kotlin.jvm.functions.Function1")) {
            val parent = contract.copy(qualifiedName = name)
            assertTrue(name, DesignRecognizer(graph(parent)).brief(target).designs.isEmpty())
        }
    }

    @Test fun `库契约要有共同登记处才算设计`() {
        val parent = contract.copy(qualifiedName = "platform.Configurable", inProject = false)
        val index = graph(parent, listOf(target, other, type("C")))
        index.implementations.getValue(parent).forEach { index.references[it] = setOf("plugin.xml") }
        assertEquals(Registry("plugin.xml", 3), DesignRecognizer(index).brief(target).designs.single().registries.first())
    }

    @Test fun `库契约没有共同登记处不算设计`() {
        val parent = contract.copy(inProject = false)
        val index = graph(parent, listOf(target, other, type("C")))
        index.implementations.getValue(parent).forEach { index.references[it] = setOf("${it.name}.xml") }
        assertTrue(DesignRecognizer(index).brief(target).designs.isEmpty())
    }

    @Test fun `测试代码里的父类型不算设计`() {
        assertTrue(DesignRecognizer(graph(contract.copy(inTest = true))).brief(target).designs.isEmpty())
    }

    @Test fun `登记处要被至少一半且至少两个同类引用`() {
        val members = listOf(target, other, type("C"), type("D"))
        val index = graph(members = members)
        members.forEachIndexed { i, member ->
            index.references[member] = setOf("All.xml", target.file, "Test.kt") +
                (if (i < 2) setOf("X.kt") else emptySet()) + (if (i == 0) setOf("Y.kt") else emptySet())
        }
        index.tests[target] = listOf("Test.kt")
        assertEquals(listOf(Registry("All.xml", 4), Registry("X.kt", 2)),
            DesignRecognizer(index).brief(target).designs.single().registries)
        index.implementations[contract] = members + type("E")
        assertEquals(listOf(Registry("All.xml", 4)), DesignRecognizer(index).brief(target).designs.single().registries)
    }

    @Test fun `工程外实现与测试实现不凑数`() {
        val members = listOf(target, other.copy(inTest = true), type("External").copy(inProject = false))
        assertTrue(DesignRecognizer(graph(members = members)).brief(target).designs.isEmpty())
    }

    @Test fun `参照例子按非测试非抽象有测试同目录的顺序挑`() {
        val best = type("Best")
        val tested = type("Tested", "elsewhere")
        val abstract = type("Abstract").copy(isAbstract = true)
        val test = type("Test").copy(inTest = true)
        val index = graph(members = listOf(target, tested, abstract, test, best))
        listOf(best, tested, abstract, test).forEach { index.tests[it] = listOf("${it.name}Test.kt") }
        assertEquals(best, DesignRecognizer(index).brief(target).designs.single().reference)
        assertEquals(listOf("BestTest.kt"), DesignRecognizer(index).brief(target).designs.single().tests)
        index.implementations[contract] = listOf(target, tested, abstract, test)
        assertEquals(tested, DesignRecognizer(index).brief(target).designs.single().reference)
        index.tests.clear()
        assertEquals(tested, DesignRecognizer(index).brief(target).designs.single().reference)
    }

    @Test fun `没有所属设计时按同目录同后缀至少三个推测`() {
        val names = listOf("FooHandler", "BarHandler", "BazHandler").map { type(it) }
        val index = FakeIndex().apply { neighbors = names }
        val design = DesignRecognizer(index).brief(names.first()).designs.single()
        assertEquals("naming:app/*Handler", design.key)
        assertEquals("Handler", design.namingSuffix)
        assertNull(design.contract)
        assertEquals(listOf("BarHandler", "BazHandler", "FooHandler"), design.members.map { it.name })
        assertEquals(DesignHit(design.key, "*Handler", 3, "edited.kt"), design.hit("edited.kt"))
    }

    @Test fun `同后缀只有两个不推测`() {
        val names = listOf(type("FooHandler"), type("BarHandler"))
        assertTrue(DesignRecognizer(FakeIndex().apply { neighbors = names }).brief(names.first()).designs.isEmpty())
    }

    @Test fun `命名回退选择够数的最长完整词尾`() {
        val names = listOf("FooRequestHandler", "BarRequestHandler", "BazRequestHandler", "OtherHandler").map { type(it) }
        val index = FakeIndex().apply { neighbors = names }
        assertEquals("RequestHandler", DesignRecognizer(index).brief(names.first()).designs.single().namingSuffix)
        index.neighbors = listOf(type("FooHandler"), type("BarHandler"), type("Mishandler"))
        assertTrue(DesignRecognizer(index).brief(index.neighbors.first()).designs.isEmpty())
    }

    @Test fun `命名回退不混入其他目录测试和外部类型`() {
        val first = type("FooHandler")
        val index = FakeIndex().apply {
            neighbors = listOf(first, type("BarHandler"), type("ElseHandler", "elsewhere"),
                type("TestHandler").copy(inTest = true), type("ExternalHandler").copy(inProject = false))
        }
        assertTrue(DesignRecognizer(index).brief(first).designs.isEmpty())
    }

    @Test fun `一个类属于两套设计时两套都列出`() {
        val plugin = type("Plugin")
        val index = graph().apply {
            parents[target] = listOf(plugin, contract)
            implementations[plugin] = listOf(target, other)
        }
        val designs = DesignRecognizer(index).brief(target).designs
        assertEquals("app.Handler", designs[0].key)
        assertEquals("app.Plugin", designs[1].key)
        assertEquals(2, designs.size)
        assertEquals(DesignHit("app.Handler", "Handler", 2, target.file), designs[0].hit(target.file))
    }

    @Test fun `互不相干的契约同类相同时仍各算一套`() {
        val plugin = type("Plugin").copy(inProject = false)
        val handler = contract.copy(inProject = false)
        val index = graph(handler).apply {
            parents[target] = listOf(plugin, handler)
            implementations[plugin] = listOf(target, other)
            references[target] = setOf("plugin.xml")
            references[other] = setOf("plugin.xml")
        }
        for (full in listOf(true, false)) {
            index.referenceQueries.clear()
            index.testQueries.clear()
            val designs = DesignRecognizer(index).brief(target, full).designs
            assertEquals(2, designs.size)
            assertEquals(handler, designs[0].contract)
            assertEquals(plugin, designs[1].contract)
            assertEquals(listOf(Registry("plugin.xml", 2)), designs[0].registries)
            assertEquals(listOf(Registry("plugin.xml", 2)), designs[1].registries)
            assertEquals(listOf(target, other), index.referenceQueries)
            assertEquals(listOf(target, other), index.testQueries)
        }
    }

    @Test fun `指向共同接口时认出以它为键的设计且不再按命名推测`() {
        val index = FakeIndex().apply {
            implementations[contract] = listOf(target, other)
            neighbors = listOf("FooHandler", "BarHandler", "BazHandler").map { type(it) }
        }
        val result = DesignRecognizer(index).brief(contract)
        assertEquals(listOf("app.Handler"), result.designs.map { it.key })
        assertEquals(listOf("A", "B"), result.designs.single().members.map { it.name })
        assertTrue(result.designs.none { it.key.startsWith("naming:") })
        assertTrue(result.complete)
    }

    @Test fun `指向只有一个实现的接口时结果与原来一样`() {
        val index = FakeIndex().apply {
            implementations[contract] = listOf(target)
            neighbors = listOf("FooHandler", "BarHandler", "BazHandler").map { type(it) }
        }
        val result = DesignRecognizer(index).brief(contract)
        assertEquals(listOf("naming:app/*Handler"), result.designs.map { it.key })
        assertTrue(result.complete)
    }

    @Test fun `指向普通类时设计不变，只多查一次它自己有没有实现`() {
        val index = graph()
        val result = DesignRecognizer(index).brief(target)
        assertEquals(listOf("app.Handler"), result.designs.map { it.key })
        assertEquals(listOf(contract, target), index.queriedContracts)
    }

    @Test fun `把目标当契约查到一半超时标未查完`() {
        val index = FakeIndex().apply {
            implementations[contract] = listOf(target, other)
            remaining = { queriedContracts.isEmpty() }
        }
        val result = DesignRecognizer(index).brief(contract)
        assertFalse(result.complete)
        assertEquals(listOf(contract), index.queriedContracts)
    }

    @Test fun `指向共同接口时参照按接口所在目录挑`() {
        val api = contract.copy(file = "api/Handler.kt")
        val near = type("Zed", "api")
        val far = type("Abc", "impl")
        val result = DesignRecognizer(FakeIndex().apply { implementations[api] = listOf(far, near) }).brief(api)
        assertEquals("Zed", result.designs.single().reference?.name)
    }

    @Test fun `指向通用父类型或测试里的接口时不把它当契约`() {
        val runnable = contract.copy(qualifiedName = "java.lang.Runnable")
        assertTrue(DesignRecognizer(FakeIndex().apply { implementations[runnable] = listOf(target, other) }).brief(runnable).designs.isEmpty())
        val testBase = contract.copy(inTest = true)
        assertTrue(DesignRecognizer(FakeIndex().apply { implementations[testBase] = listOf(target, other) }).brief(testBase).designs.isEmpty())
    }

    @Test fun `超时返回已认出的部分并标未查完`() {
        val plugin = type("Plugin")
        val index = graph().apply {
            parents[target] = listOf(contract, plugin)
            implementations[plugin] = listOf(target, other)
            remaining = { queriedContracts.isEmpty() }
        }
        val result = DesignRecognizer(index).brief(target)
        assertFalse(result.complete)
        assertEquals(listOf("app.Handler"), result.designs.map { it.key })
        assertEquals(listOf(contract), index.queriedContracts)
    }

    @Test fun `预算开始已耗尽时不查询实现`() {
        val index = graph().apply { remaining = { false } }
        val result = DesignRecognizer(index).brief(target)
        assertFalse(result.complete)
        assertTrue(result.designs.isEmpty())
        assertTrue(index.queriedContracts.isEmpty())
    }

    @Test fun `轻量判断与完整交底认出的设计一致`() {
        fun check(index: FakeIndex, target: TypeRef, key: String) {
            val full = DesignRecognizer(index).brief(target)
            val light = DesignRecognizer(index).brief(target, full = false)
            assertEquals(listOf(key), full.designs.map { it.key })
            assertEquals(full.designs.map { it.key }, light.designs.map { it.key })
            assertNull(light.designs.single().reference)
            assertTrue(light.designs.single().tests.isEmpty())
        }
        check(graph(), target, "app.Handler")
        val library = contract.copy(inProject = false)
        check(graph(library).apply {
            references[target] = setOf("plugin.xml")
            references[other] = setOf("plugin.xml")
        }, target, "app.Handler")
        val names = listOf("FooHandler", "BarHandler", "BazHandler").map { type(it) }
        check(FakeIndex().apply { neighbors = names }, names.first(), "naming:app/*Handler")
    }

    @Test fun `轻量模式下工程内契约和命名推测不查登记处与测试，库契约照查`() {
        val project = graph()
        assertEquals(listOf("app.Handler"), DesignRecognizer(project).brief(target, full = false).designs.map { it.key })
        assertTrue("工程契约不查引用", project.referenceQueries.isEmpty())
        assertTrue("工程契约不查测试", project.testQueries.isEmpty())

        val names = listOf("FooHandler", "BarHandler", "BazHandler").map { type(it) }
        val naming = FakeIndex().apply { neighbors = names }
        assertEquals(listOf("naming:app/*Handler"), DesignRecognizer(naming).brief(names.first(), full = false).designs.map { it.key })
        assertTrue("命名推测不查引用", naming.referenceQueries.isEmpty())
        assertTrue("命名推测不查测试", naming.testQueries.isEmpty())

        val library = graph(contract.copy(inProject = false)).apply {
            references[target] = setOf("plugin.xml")
            references[other] = setOf("plugin.xml")
        }
        assertEquals(listOf("app.Handler"), DesignRecognizer(library).brief(target, full = false).designs.map { it.key })
        assertEquals("库契约对每个同类查引用", setOf(target, other), library.referenceQueries.toSet())
        assertEquals("库契约对每个同类查测试（登记处排除测试文件）", setOf(target, other), library.testQueries.toSet())

        val full = graph()
        DesignRecognizer(full).brief(target)
        assertEquals("完整交底对工程契约照查", setOf(target, other), full.referenceQueries.toSet())
    }
}
