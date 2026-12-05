package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.PairMessages
import com.github.izerui.imux.SourceCode
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.peer.PeerOutcome
import com.github.izerui.imux.peer.PeerOutcomeKind
import com.github.izerui.imux.peer.PeerSegmentKind
import com.github.izerui.imux.peer.PeerSegmentModel
import com.github.izerui.imux.peer.pairToolState
import com.github.izerui.imux.settings.PluginLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 右上角图标组的统一样式：图标本身按状态上色（绿开着、蓝进行中、黄有问题），
 * 进行中用各自图标的动画而不是通用转圈。
 */
class ToolIconStyleTest {
    private val zh: PairMessages = { key, args -> ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, key, *args.toTypedArray()) }

    private fun pair(
        kind: PeerSegmentKind,
        failed: PeerOutcome? = null,
    ) = pairToolState(PeerSegmentModel(kind, "Codex"), failed, null, "审查中", if (failed != null) "失败了" else null, AgentIcons.pairBusy, zh)

    @Test
    fun `结对按钮的每种状态各用对应的图标：空闲灰、结对绿、预约蓝、审查中动画、失败黄`() {
        assertSame("空闲：原图标", AgentIcons.pair, pair(PeerSegmentKind.IDLE).icon)
        assertSame("结对中：绿色", AgentIcons.tinted(AgentIcons.pair, NoticeTone.SUCCESS), pair(PeerSegmentKind.READY).icon)
        assertSame("已预约：蓝色", AgentIcons.tinted(AgentIcons.pair, NoticeTone.INFO), pair(PeerSegmentKind.SCHEDULED).icon)
        assertSame("审查中：结对图标自己的动画", AgentIcons.pairBusy, pair(PeerSegmentKind.RUNNING).icon)
        val failure = PeerOutcome(PeerOutcomeKind.FAILED, AgentType.CODEX, 1, 0L, "boom")
        assertSame("失败：黄色", AgentIcons.tinted(AgentIcons.pair, NoticeTone.WARNING), pair(PeerSegmentKind.READY, failure).icon)
    }

    @Test
    fun `同一图标同一颜色只建一次，不同颜色是不同的图标`() {
        assertSame(AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS), AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS))
        assertNotSame(AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS), AgentIcons.tinted(AgentIcons.phone, NoticeTone.WARNING))
        assertNotSame(AgentIcons.phone, AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS))
    }

    @Test
    fun `轨迹、手机、先聊再做三个按钮都按状态上色，进行中都用各自的动画`() {
        val trail = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionTrailOverlay.kt").normalized
        assertTrue("轨迹生成中：轨迹动画", trail.contains("ToolState(AgentIcons.trailBusy, title, text, label = text, tone = NoticeTone.INFO"))
        assertTrue("轨迹失败：黄色图标", trail.contains("ToolState(AgentIcons.tinted(AgentIcons.trail, NoticeTone.WARNING), title, text, label = text, tone = NoticeTone.WARNING"))
        assertFalse("轨迹不再用通用转圈", trail.contains("AnimatedIcon.Default"))

        val phone = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt").normalized
        assertTrue("手机连接中：手机动画", phone.contains("AgentIcons.phoneBusy, title,"))
        assertTrue("手机有问题：黄色图标", phone.contains("AgentIcons.tinted(AgentIcons.phone, NoticeTone.WARNING), title,"))
        assertTrue("手机在线：绿色图标", phone.contains("AgentIcons.tinted(AgentIcons.phone, NoticeTone.SUCCESS), title,"))
        assertTrue("顶部「连接中」提示条也用手机动画", phone.contains("icon = AgentIcons.phoneBusy,"))
        assertFalse("手机不再用通用转圈", phone.contains("AnimatedIcon.Default"))

        val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt").normalized
        assertTrue("讨论中：绿色问号", editor.contains("icon = if (open) AgentIcons.tinted(AgentIcons.talk, NoticeTone.SUCCESS) else AgentIcons.talk"))
    }

    @Test
    fun `红色只留给麦克风和喇叭：红色图标与红框都只有它俩用`() {
        val tools =
            java.io.File("src/main/kotlin/com/github/izerui/imux").walkTopDown().filter { it.extension == "kt" }
                .filter { SourceCode(it.path).normalized.contains("NoticeTone.LIVE") }
                .map { it.name }.toSet()
        assertEquals(
            "红框只在麦克风、喇叭按钮与配色映射里出现",
            setOf("VoiceSessionTool.kt", "SpeechDecorator.kt", "TerminalNoticeOverlay.kt", "AgentIcons.kt"),
            tools,
        )
        // 图标文件里每一行用到红色的，都必须是麦克风、喇叭（含两帧声波）、红色本身的定义或红框的配色
        val redLines =
            java.io.File("src/main/kotlin/com/github/izerui/imux/icons/AgentIcons.kt").readLines()
                .map(String::trim).filter { it.contains("ACTIVE_RED") }
        val allowed =
            listOf("val micActive", "val speakerActive", "speaker_wave0.svg", "speaker_wave1.svg", "private val ACTIVE_RED", "NoticeTone.LIVE -> ACTIVE_RED")
        for (line in redLines) {
            assertTrue("不该用红色：$line", allowed.any { line.contains(it) })
        }
        for (owner in allowed) {
            assertTrue("$owner 应当用红色（防止断言落空）", redLines.any { it.contains(owner) })
        }
    }
}
