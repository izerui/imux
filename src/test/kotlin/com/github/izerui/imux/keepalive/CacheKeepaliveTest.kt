package com.github.izerui.imux.keepalive

import com.github.izerui.imux.session.PromptCacheEstimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

class CacheKeepaliveTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val start: Instant = Instant.parse("2026-12-16T10:00:00Z")

    @Test
    fun `时长选项每一档一套：5 分钟档 15 分钟到 2 小时，1 小时档 3、5、7、10 小时`() {
        assertEquals(
            listOf(Duration.ofMinutes(15), Duration.ofMinutes(30), Duration.ofHours(1), Duration.ofHours(2)),
            keepaliveOptions(KeepaliveTier.FIVE_MINUTES),
        )
        assertEquals(
            listOf(Duration.ofHours(3), Duration.ofHours(5), Duration.ofHours(7), Duration.ofHours(10)),
            keepaliveOptions(KeepaliveTier.ONE_HOUR),
        )
    }

    @Test
    fun `档位按缓存保留时长认，还没有请求时读不出档位`() {
        assertNull(keepaliveTierOf(null))
        assertEquals(KeepaliveTier.ONE_HOUR, keepaliveTierOf(PromptCacheEstimate(start, Duration.ofHours(1))))
        assertEquals(KeepaliveTier.FIVE_MINUTES, keepaliveTierOf(PromptCacheEstimate(start, Duration.ofMinutes(5))))
    }

    @Test
    fun `装了并启用别的保温插件时让开，装了但停用时不让`() {
        fun home(enabled: Boolean): Path {
            val home = tmp.newFolder().toPath()
            Files.createDirectories(home.resolve("plugins"))
            Files.writeString(
                home.resolve("plugins/installed_plugins.json"),
                """{"version":2,"plugins":{"cache-warmer@claude-code-cache-warmer":[{"scope":"user"}],"other@m":[{"scope":"user"}]}}""",
            )
            Files.writeString(home.resolve("settings.json"), """{"enabledPlugins":{"cache-warmer@claude-code-cache-warmer":$enabled,"other@m":true}}""")
            return home
        }
        assertEquals("cache-warmer", otherWarmer(home(enabled = true), null))
        assertNull(otherWarmer(home(enabled = false), null))
    }

    @Test
    fun `项目里启用的别的保温插件也让开`() {
        val home = tmp.newFolder("h6").toPath()
        val project = tmp.newFolder("p6").toPath()
        Files.createDirectories(home.resolve("plugins"))
        Files.writeString(home.resolve("plugins/installed_plugins.json"), """{"version":2,"plugins":{"cache-warmer@m":[{"scope":"project"}]}}""")
        Files.createDirectories(project.resolve(".claude"))
        Files.writeString(project.resolve(".claude/settings.json"), """{"enabledPlugins":{"cache-warmer@m":true}}""")
        assertNull("只看用户目录时没有", otherWarmer(home, null))
        assertEquals("cache-warmer", otherWarmer(home, project.toString()))
    }

    @Test
    fun `自动保温默认开、默认 30 分钟`() {
        val defaults = com.github.izerui.imux.settings.ImuxSettings.State()
        assertTrue(defaults.cacheKeepaliveAutoEnabled)
        assertEquals(Duration.ofMinutes(30), keepaliveAutoDuration(defaults.cacheKeepaliveAutoEnabled, defaults.cacheKeepaliveAutoMinutes))
    }

    @Test
    fun `1 小时档自动保温默认 3 小时，可选 3、5、7、10 小时，和 5 分钟档共用开关`() {
        val defaults = com.github.izerui.imux.settings.ImuxSettings.State()
        assertEquals(Duration.ofHours(3), keepaliveAutoHourDuration(defaults.cacheKeepaliveAutoEnabled, defaults.cacheKeepaliveAutoHours))
        assertEquals("设置里的可选项和 1 小时档下拉一致", keepaliveOptions(KeepaliveTier.ONE_HOUR), KEEPALIVE_AUTO_HOURS.map { Duration.ofHours(it.toLong()) })
        assertEquals(Duration.ofHours(10), keepaliveAutoHourDuration(enabled = true, hours = 10))
        assertEquals("不在可选范围内按 3 小时", Duration.ofHours(3), keepaliveAutoHourDuration(enabled = true, hours = 2))
        assertNull("开关关着没有时长", keepaliveAutoHourDuration(enabled = false, hours = 5))
    }

    @Test
    fun `自动保温关着时没有时长，时长不在可选范围内按 30 分钟`() {
        assertNull(keepaliveAutoDuration(enabled = false, minutes = 30))
        assertEquals(Duration.ofMinutes(15), keepaliveAutoDuration(enabled = true, minutes = 15))
        assertEquals(Duration.ofMinutes(30), keepaliveAutoDuration(enabled = true, minutes = 7))
    }

    @Test
    fun `设置页有自动保温开关和时长`() {
        val page = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxSettingsConfigurable.kt")
        val code = page.compact(page.normalized)
        assertTrue("开关绑定设置", code.contains(page.compact("bindSelected(settings.state::cacheKeepaliveAutoEnabled)")))
        assertTrue("5 分钟档时长下拉只列可选的几档", code.contains(page.compact("comboBox(KEEPALIVE_AUTO_MINUTES")))
        assertTrue("1 小时档时长下拉只列可选的几档", code.contains(page.compact("comboBox(KEEPALIVE_AUTO_HOURS")))
        assertTrue("1 小时档时长绑定设置", code.contains(page.compact("settings.state.cacheKeepaliveAutoHours = it ?: KEEPALIVE_DEFAULT_AUTO_HOURS")))
    }

    @Test
    fun `起步上下文默认 10 万，不在可选范围内按 10 万，0 为不限`() {
        assertEquals(100_000L, keepaliveMinTokens(com.github.izerui.imux.settings.ImuxSettings.State().cacheKeepaliveMinTokens))
        assertEquals(100_000L, keepaliveMinTokens(12_345))
        assertEquals(0L, keepaliveMinTokens(0))
        assertEquals(50_000L, keepaliveMinTokens(50_000))
    }

    @Test
    fun `设置页有起步上下文下拉，绑定设置`() {
        val page = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxSettingsConfigurable.kt")
        val code = page.compact(page.normalized)
        assertTrue("下拉只列可选的几档", code.contains(page.compact("comboBox(KEEPALIVE_MIN_TOKENS")))
        assertTrue("读写设置", code.contains(page.compact("settings.state.cacheKeepaliveMinTokens = it ?: KEEPALIVE_DEFAULT_MIN_TOKENS")))
    }

    @Test
    fun `按工程目录和会话 id 直接找到 Claude 会话记录，不等会话列表`() {
        val home = tmp.newFolder("h7").toPath()
        val dir = home.resolve("projects/-work-my-app")
        Files.createDirectories(dir)
        val file = Files.writeString(dir.resolve("0b1c2d3e-aaaa-bbbb-cccc-111122223333.jsonl"), "")
        assertEquals(file, claudeTranscriptOf(home, "/work/my.app", "0b1c2d3e-aaaa-bbbb-cccc-111122223333"))
        assertNull("还没写出文件时没有", claudeTranscriptOf(home, "/work/my.app", "ffffffff-aaaa-bbbb-cccc-111122223333"))
        assertNull("会话 id 不能带路径", claudeTranscriptOf(home, "/work/my.app", "../-work-my-app/0b1c2d3e-aaaa-bbbb-cccc-111122223333"))
        assertNull("没有工程目录时没有", claudeTranscriptOf(home, null, "0b1c2d3e-aaaa-bbbb-cccc-111122223333"))
    }

}
