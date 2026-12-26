package com.github.izerui.imux.settings

import com.github.izerui.imux.launch.sessionGuidanceOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「修问题先找根因」：防止智能体哪里报错堵哪里、补丁越堆越多。
 * 它和「最终回复说人话」共用会话终端的注入通道，所以这里同时守住两者怎么拼在一起。
 */
class RootCauseGuidanceTest {
    @Test
    fun `默认开启并跟随插件语言给出中英文文案`() {
        val settings = ImuxSettings()
        assertEquals(true, settings.state.rootCauseFixEnabled)

        settings.setLanguage(PluginLanguage.SIMPLIFIED_CHINESE)
        assertEquals(DEFAULT_ROOT_CAUSE_GUIDANCE_ZH, settings.rootCauseGuidance)
        settings.setLanguage(PluginLanguage.TRADITIONAL_CHINESE)
        assertEquals(DEFAULT_ROOT_CAUSE_GUIDANCE_ZH, settings.rootCauseGuidance)
        settings.setLanguage(PluginLanguage.ENGLISH)
        assertEquals(DEFAULT_ROOT_CAUSE_GUIDANCE_EN, settings.rootCauseGuidance)
    }

    /**
     * 三件事缺一不可：先讲清为什么出现；根子在设计上时点明缺陷并从设计上改（用户明确要的是「可以直接改」，
     * 不只是说出来）；改动太大或会动用户已定的行为时先问，选了补丁要写明隐患。
     */
    @Test
    fun `中英文文案都要求先找根因、设计缺陷点明并从设计上改、大改先问且补丁要写明隐患`() {
        listOf(
            "先弄清问题为什么会出现", "不要哪里报错堵哪里", "根因就在这一处的，直接修好",
            "特例", "标志位", "多处同步", "反复返工",
            "要把设计缺陷说出来，从设计上改掉", "缺陷在哪、怎么调整的",
            "牵涉太大", "用户已定的行为", "由用户定", "这是补丁、还留着什么隐患",
        ).forEach { assertTrue("中文缺少：$it", DEFAULT_ROOT_CAUSE_GUIDANCE_ZH.contains(it)) }
        listOf(
            "first work out why the problem happens", "don't just plug the spot that broke", "If the cause is local, fix it there",
            "special cases", "flags", "several places in sync", "keeps needing rework",
            "name the design flaw and fix it in the design", "where the flaw was and how you restructured it",
            "too large", "behavior the user has settled", "let them decide", "it is a patch and what risk remains",
        ).forEach { assertTrue("英文缺少：$it", DEFAULT_ROOT_CAUSE_GUIDANCE_EN.contains(it)) }
    }

    /** 只管住审查方不够：干活方条条照改，每次修法又带出更偏的情况，审查和修改会一直循环下去。 */
    @Test
    fun `中英文文案都让干活方自己判断极端情况改不改、改没改都告诉用户、收益小的一刀切、丢数据等风险除外、反复打转时收成简单规则`() {
        listOf(
            "审查意见不必条条照改，核实后改不改由你判断", "不是非改不可",
            "效果却提升不大的，用一条用户能理解的简单规则一刀切，或者不改",
            "不管改没改，都要在回复里告诉用户", "不能自己压下不说",
            "可能丢数据、绕过权限或没法挽回的不算在内",
            "同一处被连着提了几轮", "停下来收成一条简单规则",
        ).forEach { assertTrue("中文缺少：$it", DEFAULT_ROOT_CAUSE_GUIDANCE_ZH.contains(it)) }
        listOf(
            "Not every review comment has to be acted on; verify it, then decide for yourself", "is not something you must fix",
            "for little gain, cover it with one simple rule the user can understand, or leave it",
            "Either way, tell the user in your reply", "don't quietly drop it",
            "This does not cover a likely data loss, permission bypass, or anything that can't be undone",
            "keeps drawing comments round after round", "stop and collapse it into one simple rule",
        ).forEach { assertTrue("英文缺少：$it", DEFAULT_ROOT_CAUSE_GUIDANCE_EN.contains(it)) }
    }

    @Test
    fun `两项都开时根因引导在前、回复引导在后，用空行隔开`() {
        val settings = ImuxSettings().apply { setLanguage(PluginLanguage.SIMPLIFIED_CHINESE) }
        assertEquals(
            DEFAULT_ROOT_CAUSE_GUIDANCE_ZH + "\n\n" + DEFAULT_PLAIN_REPLY_GUIDANCE_ZH,
            sessionGuidanceOf(settings),
        )
    }

    @Test
    fun `只关根因引导时只剩回复引导`() {
        val settings = ImuxSettings().apply {
            setLanguage(PluginLanguage.ENGLISH)
            state.rootCauseFixEnabled = false
        }
        assertEquals(DEFAULT_PLAIN_REPLY_GUIDANCE_EN, sessionGuidanceOf(settings))
    }

    @Test
    fun `只关回复引导时只剩根因引导`() {
        val settings = ImuxSettings().apply {
            setLanguage(PluginLanguage.ENGLISH)
            state.plainReplyEnabled = false
        }
        assertEquals(DEFAULT_ROOT_CAUSE_GUIDANCE_EN, sessionGuidanceOf(settings))
    }

    @Test
    fun `两项都关时什么都不注入`() {
        val settings = ImuxSettings().apply {
            state.rootCauseFixEnabled = false
            state.plainReplyEnabled = false
        }
        assertNull(sessionGuidanceOf(settings))
    }
}
