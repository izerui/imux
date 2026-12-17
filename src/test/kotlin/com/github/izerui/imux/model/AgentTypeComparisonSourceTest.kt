package com.github.izerui.imux.model

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 主代码里不写 `== / != AgentType.X`：这种比较的另一面就是「其余的一律按另一家」，
 * 新增智能体时编译器不会提醒，新来的就悄悄落进某一家的分支。
 *
 * 按家的差异只能写成三种样子：[AgentType] 上的能力开关、本家的格式（各 `XxxFormat.forAgent`）、
 * 三家列全的 `when`（不写 `else`，加智能体时编译器逼着补）。
 * 注释已由 [SourceCode.normalized] 剥掉；`import` 常量后直接写 `CLAUDE` 之类的写法能绕过它，靠审查把关。
 */
class AgentTypeComparisonSourceTest {
    private val comparisons = listOf(
        Regex("""(==|!=)\s*(com\.github\.izerui\.imux\.model\.)?AgentType\.(CLAUDE|CODEX|PI|FREEHAND)\b"""),
        Regex("""\bAgentType\.(CLAUDE|CODEX|PI|FREEHAND)\s*(==|!=)"""),
    )

    @Test
    fun `主代码里不再按智能体做相等比较`() {
        val root = Path.of("src/main/kotlin")
        val offenders = Files.walk(root).use { paths ->
            paths.filter { it.toString().endsWith(".kt") }.toList()
        }.filter { file ->
            val code = SourceCode(file.toString()).normalized
            comparisons.any { it.containsMatchIn(code) }
        }.map { root.relativize(it).toString() }.sorted()
        assertEquals("这些文件里又出现了按智能体的相等比较，改成能力开关、本家格式或三家列全的 when", emptyList<String>(), offenders)
    }
}
