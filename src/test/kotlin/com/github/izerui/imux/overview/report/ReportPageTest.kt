package com.github.izerui.imux.overview.report

import com.github.izerui.imux.overview.NodeSymbol
import com.github.izerui.imux.overview.OverviewNode
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class ReportPageTest {
    private val template = String(javaClass.getResourceAsStream(REPORT_TEMPLATE)!!.readAllBytes(), Charsets.UTF_8)
    private val session = ReportSession("手机停止", "Claude Code", "imux", Instant.parse("2026-11-16T03:20:00Z"))
    private val report = SessionReport(
        goal = "目标",
        summary = "</script><img src=x onerror=alert(1)>&",
        timeline = listOf(OverviewNode(NodeSymbol.MAIN, "一")),
        facts = ReportFacts(135, listOf("src/A.kt")),
    )

    private fun count(text: String, part: String) = text.split(part).size - 1

    @Test
    fun `正文里的 script 结束标签和 HTML 在页面数据里被转义`() {
        val page = renderReportPage(template, pageDataJson(report, "zh-CN", session))
        assertEquals("只有模板自己的 script 结束标签", count(template, "</script>"), count(page, "</script>"))
        assertFalse(page.contains("<img src=x"))
        assertTrue(page.contains("\\u003c/script\\u003e"))
        assertTrue(page.contains("\\u0026"))
    }

    @Test
    fun `页面数据带上智能体的品牌色和图标，每个智能体各用自己的`() {
        for (agent in com.github.izerui.imux.model.AgentType.entries) {
            val data = JsonParser.parseString(pageDataJson(report, "zh-CN", session.copy(agentType = agent))).asJsonObject
            val brand = data.getAsJsonObject("brand")
            val accent = com.github.izerui.imux.icons.AgentBrand.accentShade(agent)
            val (from, to) = com.github.izerui.imux.icons.AgentBrand.gradientShades(agent)
            assertEquals("$agent 亮色强调色", accent.lightHex(), brand.get("accent").asString)
            assertEquals("$agent 暗色强调色", accent.darkHex(), brand.get("accentDark").asString)
            assertEquals("$agent 色条起点", from.lightHex(), brand.get("bandFrom").asString)
            assertEquals("$agent 色条终点（暗）", to.darkHex(), brand.get("bandToDark").asString)
            // freehand 只有矢量图标（取自它随包的 favicon.svg），内联成 SVG；另外三家是 PNG
            val type = if (agent == com.github.izerui.imux.model.AgentType.FREEHAND) "data:image/svg+xml;base64," else "data:image/png;base64,"
            assertTrue("$agent 图标内联成 data URI", brand.get("icon").asString.startsWith(type))
            assertTrue("$agent 暗色图标", brand.get("iconDark").asString.startsWith(type))
        }
        val unknown = JsonParser.parseString(pageDataJson(report, "zh-CN", session)).asJsonObject
        assertFalse("不知道是哪个智能体时不写 brand，页面用默认配色", unknown.has("brand"))
    }

    @Test
    fun `模板按 brand 换强调色，嵌在卡片里时不画头部色条`() {
        assertTrue("强调色取 brand", template.contains("--accent: var(--brand-accent, #c96442)"))
        assertTrue("暗色强调色取 brand", template.contains("--accent: var(--brand-accent-dark, #d97757)"))
        assertTrue("带 embedded 参数时标记页面", template.contains("""setAttribute("data-embedded", "")"""))
        assertTrue("标记后隐藏色条和图标块", template.contains("html[data-embedded] .hero .band, html[data-embedded] .hero .tile { display: none; }"))
    }

    @Test
    fun `占位缺失或重复时报错`() {
        val placeholder = """<script id="imux-data" type="application/json">{}</script>"""
        for (broken in listOf(template.replace(placeholder, ""), template.replace(placeholder, placeholder + placeholder))) {
            try {
                renderReportPage(broken, "{}")
                org.junit.Assert.fail("应报错")
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Test
    fun `页面数据带上插件字段且时长为空时不写 stats`() {
        val data = JsonParser.parseString(pageDataJson(report, "zh-CN", session)).asJsonObject
        assertEquals(1, data.get("version").asInt)
        assertEquals("zh-CN", data.get("lang").asString)
        assertEquals("手机停止", data.getAsJsonObject("session").get("title").asString)
        assertEquals("src/A.kt", data.getAsJsonArray("files")[0].asString)
        assertEquals(135, data.getAsJsonObject("stats").get("durationMinutes").asInt)
        assertEquals("目标", data.get("goal").asString)

        val noDuration = JsonParser.parseString(pageDataJson(report.copy(facts = ReportFacts(null, emptyList())), "en", session)).asJsonObject
        assertFalse(noDuration.has("stats"))
    }

    @Test
    fun `写入报告文件后再写相同内容不改动文件`() {
        val root = Files.createTempDirectory("project")
        val first = writeReportFile(root, "s1", "<html>1</html>")
        assertTrue(first.changed)
        val before = Files.getLastModifiedTime(first.path)
        Thread.sleep(20)

        val second = writeReportFile(root, "s1", "<html>1</html>")

        assertFalse(second.changed)
        assertEquals(before, Files.getLastModifiedTime(second.path))
        assertTrue(writeReportFile(root, "s1", "<html>2</html>").changed)
        assertEquals("*\n", Files.readString(root.resolve(".imux/.gitignore")))
    }

    @Test
    fun `报告文件名按安全会话键生成`() {
        assertEquals(Path.of("/p/.imux/reports/a_b_c.html"), reportFile(Path.of("/p"), "a/b:c"))
    }

    @Test
    fun `gitignore 被删后即使报告内容没变也会补回`() {
        val root = Files.createTempDirectory("project")
        writeReportFile(root, "s1", "<html>1</html>")
        Files.delete(root.resolve(".imux/.gitignore"))

        writeReportFile(root, "s1", "<html>1</html>")

        assertEquals("*\n", Files.readString(root.resolve(".imux/.gitignore")))
    }

    @Test
    fun `gitignore 写不进去时报告照常写入`() {
        val root = Files.createTempDirectory("project")
        Files.createDirectories(root.resolve(".imux/reports"))
        val imux = root.resolve(".imux")
        Files.setPosixFilePermissions(imux, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val write = writeReportFile(root, "s1", "<html>1</html>")
            assertTrue(Files.isRegularFile(write.path))
            assertFalse("确认 .gitignore 确实没写进去", Files.exists(imux.resolve(".gitignore")))
        } finally {
            Files.setPosixFilePermissions(imux, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun `未统计时页面数据不写改动文件，统计到零个文件时照写空列表`() {
        val unknown = JsonParser.parseString(pageDataJson(report.copy(facts = ReportFacts(null, null)), "zh-CN", session)).asJsonObject
        assertFalse("不知道就不给数字", unknown.has("files"))
        val none = JsonParser.parseString(pageDataJson(report.copy(facts = ReportFacts(10, emptyList())), "zh-CN", session)).asJsonObject
        assertEquals("确实没改文件就是 0", 0, none.getAsJsonArray("files").size())
    }
}
