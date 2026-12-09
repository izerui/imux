package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneToolSourceTest {
    private val phoneTool = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt")

    @Test
    fun `收发受阻时手机按钮弹窗不提供重新连接`() {
        // 是否给「重新连接」由 phoneMenuContent 按 problemKind 决定（行为见 PhoneMenuPanelTest），这里钉住弹窗确实拿当前绑定去算。
        val panel = phoneTool.compact(phoneTool.bodyAfter("private fun showPanel(", '{'))
        assertTrue(panel.contains("phoneMenuContent((segment()as?PhoneSegmentState.Bound)?.model,phoneMenuFor(file.tabId),"))
        val failing = phoneMenuContent(
            PhoneBindingModel(com.github.izerui.imux.bridge.core.RobotId("r"), "飞书", "名", "收发受阻", problemKind = "SendFailing"),
            emptyList(), "在线", "连接中",
        )
        assertFalse(failing.canReconnect)
    }

    @Test
    fun `收发受阻时提示条不提供重新连接，只保留换绑`() {
        val refreshBody = phoneTool.compact(phoneTool.bodyAfter("private fun refresh()", '{'))
        // 换绑始终可用
        assertTrue("Problem 提示条必须包含换绑动作", refreshBody.contains("bridge.banner.rebind"))
        // 收发受阻时不应提供重新连接：需要根据 problemKind 条件判断
        // 重连动作必须存在（按条件出现），避免被移走时测试空过
        assertTrue("refresh 函数必须包含重连动作", refreshBody.contains("bridge.settings.reconnect"))
        assertFalse(
            "SendFailing 时不应无条件提供重新连接——必须按 problemKind 区分",
            // refresh 函数里出现了 reconnect 但没有按 SendFailing 条件判断
            refreshBody.contains("bridge.settings.reconnect") && !refreshBody.contains("SendFailing"),
        )
    }

    @Test
    fun `未连接与已连接时悬停说明都附上能把媒体发到手机的提示`() {
        val stateBody = phoneTool.compact(phoneTool.bodyAfter("override fun state(): ToolState", '{'))
        assertTrue("未连接时附上提示", stateBody.contains(phoneTool.compact("""ImuxBundle.message("bridge.tool.unbound") + " · " + mediaHint""")))
        assertTrue("已连接时附上提示", stateBody.contains(phoneTool.compact("""notice.model.robotName) + " · " + mediaHint""")))
    }
}
