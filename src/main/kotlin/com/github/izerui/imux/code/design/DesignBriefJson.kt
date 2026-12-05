package com.github.izerui.imux.code.design

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** 交底单仅输出名字、位置和建议，不读取代码正文。 */
internal fun designBriefJson(brief: DesignBrief, limit: Int = 10): JsonObject = JsonObject().apply {
    val status = when {
        !brief.complete -> "incomplete"
        brief.designs.isEmpty() -> "none"
        else -> "found"
    }
    addProperty("status", status)
    add("target", brief.target.positionJson())
    add("designs", JsonArray().apply {
        brief.designs.forEach { add(it.toJson(limit)) }
    })
    if (status == "none") addProperty("message", "No design found for this code. Proceed as usual.")
}

private fun TypeRef.positionJson() = JsonObject().apply {
    addProperty("name", name)
    addProperty("file", file)
    addProperty("line", line)
}

private fun Design.toJson(limit: Int) = JsonObject().apply {
    contract?.let {
        add("contract", it.positionJson().apply {
            addProperty("qualified_name", it.qualifiedName)
            addProperty("in_project", it.inProject)
        })
    } ?: namingSuffix?.let { addProperty("by_naming", "*$it") }
    addProperty("member_count", members.size)
    add("members", JsonArray().apply {
        members.take(limit).forEach { add(it.positionJson()) }
    })
    val directories = members.map { it.file.substringBeforeLast('/', "") }.distinct()
    add("directories", JsonArray().apply { directories.forEach { add(it) } })
    reference?.let { add("reference", it.positionJson()) }
    add("registries", JsonArray().apply {
        registries.forEach {
            add(JsonObject().apply {
                addProperty("file", it.file)
                addProperty("covers", it.covers)
            })
        }
    })
    add("tests", JsonArray().apply { tests.forEach { add(it) } })
    val steps = buildList {
        reference?.let { add("follow `${it.name}`") }
        directories.singleOrNull()?.takeIf { it.isNotEmpty() }?.let { add("put it in $it") }
        registries.firstOrNull()?.let { add("register it in ${it.file}") }
    }
    val advice = when (steps.size) {
        0 -> ""
        1 -> "To add another one, ${steps.single()}. "
        else -> "To add another one, ${steps.dropLast(1).joinToString(", ")} and ${steps.last()}. "
    }
    addProperty("advice", advice + "Do not add branches to existing implementations to fit new behavior.")
}
