package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import com.intellij.util.ui.EmptyIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.swing.JLabel
import kotlin.coroutines.cancellation.CancellationException

/**
 * 挂件（手机、语音、朗读）的按钮出错不能连累终端：此前只保护了「创建按钮」这一步，按钮构造时问一次状态、
 * 刷新时再问、点击时执行，这三处任何一个抛异常，整个终端标签就打不开，或者后面的按钮全部停更。
 */
class GuardedSessionToolTest {
    private val ok = ToolState(EmptyIcon.ICON_16, "手机", "已连接")

    private open class FakeTool(var state: () -> ToolState, var perform: () -> Unit = {}) : SessionTool {
        override fun state() = state.invoke()
        override fun perform(anchor: javax.swing.JComponent) = perform.invoke()
    }

    private class FakeVisibleTool(state: () -> ToolState, var visible: () -> Boolean) : FakeTool(state), ToolVisibility {
        override fun visible() = visible.invoke()
    }

    @Test
    fun `正常的按钮原样转交状态、可见性与点击`() {
        var clicked = 0
        val inner = FakeVisibleTool({ ok }, { false }).apply { perform = { clicked++ } }
        val guarded = GuardedSessionTool(inner, "fake")
        assertSame(ok, guarded.state())
        assertFalse("实现说不显示就不显示", guarded.visible())
        inner.visible = { true }
        assertTrue(guarded.visible())
        guarded.perform(JLabel())
        assertEquals(1, clicked)
    }

    @Test
    fun `没有声明可见性的按钮照旧一直显示`() {
        assertTrue(GuardedSessionTool(FakeTool({ ok }), "fake").visible())
    }

    @Test
    fun `第一次问状态就出错时给一个占位状态并把按钮藏起来，不抛给终端`() {
        val guarded = GuardedSessionTool(FakeTool({ error("坏了") }), "fake")
        val state = guarded.state()
        assertFalse("占位状态不可点", state.enabled)
        assertFalse("没有正常状态的按钮不占位", guarded.visible())
    }

    @Test
    fun `正常过之后出错时保留上一次的状态，按钮仍然显示`() {
        val inner = FakeTool({ ok })
        val guarded = GuardedSessionTool(inner, "fake")
        guarded.state()
        inner.state = { error("刷新时坏了") }
        assertSame(ok, guarded.state())
        assertTrue(guarded.visible())
    }

    @Test
    fun `可见性出错时按钮不占位`() {
        val guarded = GuardedSessionTool(FakeVisibleTool({ ok }, { error("坏了") }), "fake")
        guarded.state()
        assertFalse(guarded.visible())
    }

    @Test
    fun `点击出错不抛给终端`() {
        val guarded = GuardedSessionTool(FakeTool({ ok }, { error("坏了") }), "fake")
        guarded.perform(JLabel())
    }

    @Test(expected = CancellationException::class)
    fun `取消照常往外抛，不当成出错吞掉`() {
        GuardedSessionTool(FakeTool({ throw CancellationException("cancel") }), "fake").state()
    }

    @Test
    fun `挂件提供的每个按钮都经过保护再交给图标组`() {
        val code = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionDecorations.kt").normalized
        assertTrue(code.contains("it.createTool(project, file, parent, notices(it.noticeSource))?.let { tool -> GuardedSessionTool(tool, it.javaClass.name) }"))
    }
}
