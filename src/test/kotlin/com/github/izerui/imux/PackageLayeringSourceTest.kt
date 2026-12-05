package com.github.izerui.imux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 包的分层规则：下层不得引用上层。分层与理由见 `docs/superpowers/plans/2026-12-05-package-layering.md`。
 *
 * 这条测试失败时，用户不会立刻看到什么，但它守的是「改一处牵连一大片」：底层工具一旦反过来依赖界面，
 * 下一次改界面就可能把会话读取、LSP 体检这些看似无关的功能一起改坏。
 *
 * 跨包引用在 Kotlin 里只有两种写法：import，或写全限定名。两种都扫，同包引用不需要 import，也不跨层。
 */
class PackageLayeringSourceTest {
    private val root = File("src/main/kotlin/com/github/izerui/imux")
    private val prefix = "com.github.izerui.imux"

    /** 包（点分、相对 [prefix]）→ 层号。按最长前缀匹配，子包继承父包的层。根包只匹配它自己。 */
    private val layers = mapOf(
        "" to 0, "model" to 0, "settings" to 0, "shell" to 0, "mcp" to 0, "project" to 0, "icons" to 0, "watch" to 0,
        "session" to 1, "turn" to 1, "progress" to 1,
        "launch" to 2,
        "monitor" to 3,
        "terminal" to 4,
        "agent" to 5, "code" to 5, "lsp" to 5, "speech" to 5, "voice" to 5, "peer" to 5, "overview" to 5,
        "clarification" to 5, "toolwindow" to 5, "frame" to 5, "update" to 5, "bridge" to 5,
        "sessiontools" to 6, "settings.ui" to 6,
    )

    /**
     * 有意保留的跨层引用，每条写明理由。格式：`源文件（相对源码根） -> 被引用的包`。
     */
    private val permanent = mapOf(
        // SessionMonitor 是每个工程的总调度：创建结对协调器、指挥终端开关标签，与终端互相引用是它的本性。
        "monitor/SessionMonitor.kt -> terminal" to "总调度指挥终端",
        "monitor/SessionMonitor.kt -> peer" to "总调度创建结对协调器",
        "monitor/DriftCoordinator.kt -> terminal" to "会话换编号时由总调度改绑终端标签",
        // 结对按钮、进度总览浮层、先聊再做直接挂在终端编辑器上。改成挂件要给扩展点补能力、会碰刷新时机，
        // 不在本次纯搬家范围内；总览浮层只有一个使用者，为它造叠加层接口得不偿失。
        "terminal/AgentTerminalFileEditor.kt -> peer" to "结对按钮与提示挂在编辑器上",
        "terminal/AgentTerminalFileEditor.kt -> overview" to "总览浮层挂在编辑器上",
        "terminal/AgentTerminalFileEditor.kt -> clarification" to "先聊再做挂在编辑器上",
        "terminal/PairTool.kt -> peer" to "结对按钮",
        "terminal/PeerSegment.kt -> peer" to "结对状态段",
        "terminal/SessionMessageNavigator.kt -> peer" to "消息导航标出审查意见",
        "terminal/SessionTrailOverlay.kt -> overview" to "总览浮层",
        "terminal/SessionTrailOverlay.kt -> overview.report" to "总览浮层里的会话报告",
        "terminal/ToggleSessionTrailAction.kt -> overview" to "总览浮层开关",
    )

    /** 技改过程中尚未处理的现状。每完成一步删去对应条目，最终应为空。 */
    private val pending = setOf(
        // 第 1 步：shell 工具单独成包
        "session/SessionTitleRegenerator.kt -> terminal",
        "terminal/ShellDialect.kt -> lsp",
        // 第 4 步：会话工具服务搬出结对包
        "terminal/AgentTerminalFileEditor.kt -> peer.mcp",
        // 第 5 步：零散反向引用
        "icons/AgentIcons.kt -> terminal",
        "session/PiSessionReportHandler.kt -> monitor",
        "terminal/CloseNonSessionEditorsAction.kt -> toolwindow",
        "settings/ImuxIdeaMcpConfigurable.kt -> terminal",
        "settings/ImuxLspConfigurable.kt -> lsp",
        "settings/ImuxLspConfigurable.kt -> session",
        "settings/ImuxLspConfigurable.kt -> terminal",
        "settings/ImuxSettingsConfigurable.kt -> peer",
        "settings/ImuxSpeechConfigurable.kt -> speech",
        "settings/ImuxVoiceConfigurable.kt -> voice",
        "settings/ImuxVoiceConfigurable.kt -> voice.engine",
    )

    private val sources: List<File> by lazy {
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private val packages: Set<String> by lazy {
        root.walkTopDown().filter { it.isDirectory }.map { it.relativeTo(root).invariantSeparatorsPath.replace('/', '.') }
            .toSet()
    }

    private fun layerOf(pkg: String): Int? =
        if (pkg.isEmpty()) layers[""] else layers.entries
            .filter { it.key.isNotEmpty() && (pkg == it.key || pkg.startsWith(it.key + ".")) }
            .maxByOrNull { it.key.length }?.value

    /** 全限定引用 → 被引用的包：取能对上真实目录的最长前缀，于是类、嵌套类、顶层函数、`*` 都能归到包。 */
    private fun packageOf(reference: String): String {
        val segments = reference.removePrefix(prefix).trimStart('.').split('.').filter { it.isNotEmpty() && it != "*" }
        for (n in segments.size downTo 0) {
            val candidate = segments.take(n).joinToString(".")
            if (candidate in packages) return candidate
        }
        return ""
    }

    private val referencePattern = Regex("""\bcom\.github\.izerui\.imux(?:\.\w+)*(?:\.\*)?""")

    /** 去掉字符串字面量：扩展点名之类的字符串（`"com.github.izerui.imux.sessionDecorator"`）不是代码引用。 */
    private fun withoutStrings(code: String): String =
        code.replace(Regex("\"\"\".*?\"\"\"", RegexOption.DOT_MATCHES_ALL), "\"\"")
            .replace(Regex(""""(?:\\.|[^"\\])*""""), "\"\"")

    private data class Reference(val file: String, val fromPackage: String, val toPackage: String) {
        override fun toString() = "$file -> $toPackage"
    }

    private val references: List<Reference> by lazy {
        sources.flatMap { file ->
            val rel = file.relativeTo(root).invariantSeparatorsPath
            val from = rel.substringBeforeLast('/', "").replace('/', '.')
            val code = withoutStrings(SourceCode(file.path).normalized)
            referencePattern.findAll(code).map { packageOf(it.value) }.filter { it != from }.distinct()
                .map { Reference(rel, from, it) }.toList()
        }
    }

    private fun violations(): Set<String> =
        references.filter { layerOf(it.fromPackage)!! < layerOf(it.toPackage)!! }.map { it.toString() }.toSet()

    @Test
    fun `扫描确实读到了源码与跨包引用，下面的断言不会恒真`() {
        assertTrue("源文件太少，路径可能错了：${sources.size}", sources.size > 250)
        assertTrue("跨包引用太少，解析可能坏了：${references.size}", references.size > 500)
        assertTrue(
            "检测器认得出顶层函数的引用（会话卡片的终端引用 resolveShell 之类）",
            references.any { it.toPackage == "terminal" && it.fromPackage != "terminal" },
        )
    }

    @Test
    fun `每个包都归了层，新加的包必须先在这里登记`() {
        val unassigned = packages.filter { layerOf(it) == null }.sorted()
        assertEquals(emptyList<String>(), unassigned)
    }

    @Test
    fun `下层不引用上层，除非登记在册`() {
        val unexpected = (violations() - permanent.keys - pending).sorted()
        assertEquals("新出现的跨层引用（下层引用了上层）", emptyList<String>(), unexpected)
    }

    @Test
    fun `登记的例外都还真实存在，处理掉的要从名单里删掉`() {
        val actual = violations()
        val stalePermanent = (permanent.keys - actual).sorted()
        val stalePending = (pending - actual).sorted()
        assertEquals("有意保留名单里已不存在的条目", emptyList<String>(), stalePermanent)
        assertEquals("待处理名单里已处理掉的条目", emptyList<String>(), stalePending)
    }

    @Test
    fun `有意保留与待处理两份名单不重叠`() {
        assertEquals(emptySet<String>(), permanent.keys intersect pending)
    }
}
