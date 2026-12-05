package com.github.izerui.imux.code.design

import com.google.gson.JsonElement
import org.junit.Assert.*
import org.junit.Test

class DesignBriefJsonTest {
    private fun type(name: String, dir: String = "settings/ui") =
        TypeRef("app.$name", name, "$dir/$name.kt", 12, true, false, false)

    private val target = type("ImuxConfigurable")
    private val reference = type("ImuxLspConfigurable")
    private val contract = type("Configurable", "platform").copy(inProject = false)
    private val design = Design(
        "app.Configurable", contract, null, listOf(target, reference),
        listOf(Registry("plugin.xml", 2)), reference, listOf("test/ConfigurableTest.kt"),
    )
    private fun render(value: Design = design, limit: Int = 10) =
        designBriefJson(DesignBrief(target, listOf(value), true), limit)
    private fun first(value: Design = design, limit: Int = 10) = render(value, limit).getAsJsonArray("designs")[0].asJsonObject
    private fun strings(value: JsonElement): List<String> = when {
        value.isJsonObject -> value.asJsonObject.entrySet().flatMap { strings(it.value) }
        value.isJsonArray -> value.asJsonArray.flatMap { strings(it) }
        value.isJsonPrimitive && value.asJsonPrimitive.isString -> listOf(value.asString)
        else -> emptyList()
    }

    @Test fun `认出设计时列出契约同类参照登记处和测试`() {
        val result = render()
        assertEquals("found", result["status"].asString)
        assertFalse(result.has("message"))
        val position = result.getAsJsonObject("target")
        assertEquals(setOf("name", "file", "line"), position.keySet())
        assertEquals(target.name, position["name"].asString)
        assertEquals(target.file, position["file"].asString)
        assertEquals(target.line, position["line"].asInt)
        val output = first()
        val parent = output.getAsJsonObject("contract")
        assertEquals(contract.name, parent["name"].asString)
        assertEquals(contract.qualifiedName, parent["qualified_name"].asString)
        assertEquals(contract.file, parent["file"].asString)
        assertEquals(contract.line, parent["line"].asInt)
        assertFalse(parent["in_project"].asBoolean)
        assertFalse(output.has("by_naming"))
        assertEquals(2, output["member_count"].asInt)
        assertEquals(listOf(target.name, reference.name), output.getAsJsonArray("members").map { it.asJsonObject["name"].asString })
        assertEquals(listOf(target.file, reference.file), output.getAsJsonArray("members").map { it.asJsonObject["file"].asString })
        assertEquals(listOf(12, 12), output.getAsJsonArray("members").map { it.asJsonObject["line"].asInt })
        assertEquals(listOf("settings/ui"), output.getAsJsonArray("directories").map { it.asString })
        assertEquals(reference.name, output.getAsJsonObject("reference")["name"].asString)
        assertEquals(reference.file, output.getAsJsonObject("reference")["file"].asString)
        assertEquals(reference.line, output.getAsJsonObject("reference")["line"].asInt)
        assertEquals("plugin.xml", output.getAsJsonArray("registries")[0].asJsonObject["file"].asString)
        assertEquals(2, output.getAsJsonArray("registries")[0].asJsonObject["covers"].asInt)
        assertEquals(listOf("test/ConfigurableTest.kt"), output.getAsJsonArray("tests").map { it.asString })
        assertEquals("To add another one, follow `ImuxLspConfigurable`, put it in settings/ui and register it in plugin.xml. Do not add branches to existing implementations to fit new behavior.", output["advice"].asString)
    }

    @Test fun `没认出设计时状态为 none 并说明照常做`() {
        val output = designBriefJson(DesignBrief(target, emptyList(), true), 10)
        assertEquals("none", output["status"].asString)
        assertEquals("No design found for this code. Proceed as usual.", output["message"].asString)
        assertEquals(0, output.getAsJsonArray("designs").size())
    }

    @Test fun `超时时状态为 incomplete 并保留已认出的部分`() {
        val output = designBriefJson(DesignBrief(target, listOf(design), false), 10)
        assertEquals("incomplete", output["status"].asString)
        assertEquals(first(), output.getAsJsonArray("designs")[0])
        assertFalse(output.has("message"))
    }

    @Test fun `超时且没有结果仍为 incomplete`() {
        val output = designBriefJson(DesignBrief(target, emptyList(), false), 10)
        assertEquals("incomplete", output["status"].asString)
        assertFalse(output.has("message"))
        assertEquals(0, output.getAsJsonArray("designs").size())
    }

    @Test fun `命名推测不带契约而带 by_naming`() {
        val output = first(design.copy(contract = null, namingSuffix = "Handler"))
        assertFalse(output.has("contract"))
        assertEquals("*Handler", output["by_naming"].asString)
    }

    @Test fun `同类超过上限只列上限个而数量照实`() {
        val members = (1..15).map { type("Member$it") }
        val output = first(design.copy(members = members))
        assertEquals(10, output.getAsJsonArray("members").size())
        assertEquals(members.take(10).map { it.name }, output.getAsJsonArray("members").map { it.asJsonObject["name"].asString })
        assertEquals(15, output["member_count"].asInt)
        val defaultOutput = designBriefJson(DesignBrief(target, listOf(design.copy(members = members)), true))
        assertEquals(10, defaultOutput.getAsJsonArray("designs")[0].asJsonObject.getAsJsonArray("members").size())
    }

    @Test fun `目录来自未截断同类且多目录不建议放置位置`() {
        val output = first(design.copy(members = listOf(target, reference, type("Other", "other"))), 1)
        assertEquals(listOf("settings/ui", "other"), output.getAsJsonArray("directories").map { it.asString })
        assertEquals("To add another one, follow `ImuxLspConfigurable` and register it in plugin.xml. Do not add branches to existing implementations to fit new behavior.", output["advice"].asString)
    }

    @Test fun `缺少参照和登记处时只建议目录`() {
        val output = first(design.copy(reference = null, registries = emptyList()))
        assertFalse(output.has("reference"))
        assertEquals(0, output.getAsJsonArray("registries").size())
        assertEquals("To add another one, put it in settings/ui. Do not add branches to existing implementations to fit new behavior.", output["advice"].asString)
    }

    @Test fun `没有可用建议线索时只保留行为约束`() {
        val output = first(design.copy(members = emptyList(), reference = null, registries = emptyList()))
        assertEquals("Do not add branches to existing implementations to fit new behavior.", output["advice"].asString)
    }

    @Test fun `登记建议使用第一个登记处`() {
        val output = first(design.copy(registries = listOf(Registry("first.xml", 2), Registry("second.xml", 2))))
        assertEquals(2, output.getAsJsonArray("registries").size())
        assertTrue(output["advice"].asString.contains("register it in first.xml."))
        assertFalse(output["advice"].asString.contains("second.xml"))
    }

    @Test fun `输出不含代码正文`() {
        val values = strings(render()) + strings(render(design.copy(contract = null, namingSuffix = "Handler")))
        assertTrue(values.isNotEmpty())
        values.forEach {
            assertFalse(it, it.contains('\n'))
            assertFalse(it, it.contains('{'))
        }
    }
}
