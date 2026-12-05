package com.github.izerui.imux.code.design

internal data class TypeRef(
    val qualifiedName: String, val name: String,
    val file: String, val line: Int, // file：工程相对路径
    val inProject: Boolean, val inTest: Boolean, val isAbstract: Boolean,
)

internal data class Registry(val file: String, val covers: Int)

internal data class Design(
    val key: String,
    val contract: TypeRef?,
    val namingSuffix: String?,
    val members: List<TypeRef>,
    val registries: List<Registry>,
    val reference: TypeRef?,
    val tests: List<String>,
)

internal data class DesignBrief(val target: TypeRef, val designs: List<Design>, val complete: Boolean)

/** 提醒用的精简结果；file 是触发提醒的文件，不是契约文件。 */
internal data class DesignHit(val key: String, val label: String, val memberCount: Int, val file: String)

internal interface DesignIndex {
    fun supertypes(type: TypeRef): List<TypeRef> // 全部祖先，不含自身
    fun implementations(contract: TypeRef): List<TypeRef> // 工程范围
    fun referencingFiles(type: TypeRef): Set<String> // 不含自身文件
    fun testFilesReferencing(type: TypeRef): List<String>
    fun typesInDirectory(type: TypeRef): List<TypeRef>
    fun timeLeft(): Boolean
}

internal val UNIVERSAL_SUPERTYPES: Set<String> = setOf(
    "java.lang.Object", "kotlin.Any", "java.lang.Enum", "kotlin.Enum", "java.lang.Record",
    "java.lang.Runnable", "java.util.concurrent.Callable", "java.lang.AutoCloseable", "java.io.Closeable",
    "java.io.Serializable", "java.lang.Cloneable", "java.lang.Comparable", "kotlin.Comparable",
    "java.lang.Iterable", "kotlin.collections.Iterable", "com.intellij.openapi.Disposable",
)

internal val UNIVERSAL_SUPERTYPE_PREFIXES: List<String> = listOf("kotlin.Function", "kotlin.jvm.functions.Function")

internal fun Design.hit(file: String): DesignHit =
    DesignHit(key, contract?.name ?: "*$namingSuffix", members.size, file)
