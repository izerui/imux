package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BridgeDecorationsSourceTest {
    private val decorator =
        SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/BridgeSessionDecorator.kt").normalized
    private val hub = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/BridgeHub.kt").normalized
    private val tool = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt").normalized
    private val pluginXml = File("src/main/resources/META-INF/plugin.xml").readText()

    @Test
    fun `会话装饰按绑定关系显示`() {
        assertTrue(decorator.contains("= BridgeHub.getInstance().bindings.bindingForTab(tabId) != null"))
    }

    @Test
    fun `手机按钮直接提供机器人连接菜单`() {
        val create = decorator.substringAfter("override fun createTool(")
        assertTrue("装饰器无条件创建手机按钮", create.contains("= PhoneTool(project, file, parent, notices)"))
        assertTrue("创建手机按钮时不看开关", !create.contains("BridgeSettings"))
        val menu = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt")
        val perform = menu.bodyAfter("override fun perform(anchor: JComponent)", '{')
        assertTrue("已连接、未连接都打开同一个弹窗", perform.contains("showPanel(anchor)"))
        val panel = menu.bodyAfter("private fun showPanel(", '{')
        assertTrue("内容按当前绑定取", menu.compact(panel).contains("phoneMenuContent((segment()as?PhoneSegmentState.Bound)?.model,phoneMenuFor(file.tabId),"))
        assertTrue(panel.contains("AddRobotDialog(project).show()"))
        assertTrue(panel.contains("PhoneMenuPanel(content, file.agentType, handler)"))
        assertTrue("打开时焦点交给面板指定的组件", panel.contains("createComponentPopupBuilder(host, host.panel.preferredFocus)"))
        assertFalse(panel.contains("bridge.action.disabled"))
        assertTrue("按钮任何状态都不隐藏", !menu.normalized.contains("isVisible"))
    }

    @Test
    fun `断线发常驻提示并带重连与换绑，连上时提示一次`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt")
        val refresh = source.bodyAfter(
            "private fun refresh()",
            '{'
        )
        assertTrue(refresh.contains("tone = NoticeTone.WARNING"))
        assertTrue(refresh.contains("RobotManager.getInstance().reconnect(current.model.robotId)"))
        assertTrue("提示上的换绑打开同一个弹窗", source.compact(refresh).contains("NoticeAction(ImuxBundle.message(\"bridge.banner.rebind\")){anchor->showPanel(anchor)}"))
        assertTrue("连接中的提示不能收起", refresh.contains("closable = false"))
        assertFalse("连上时不再闪提示，手机按钮变绿就说明了", refresh.contains("notices.flash("))
    }

    @Test
    fun `机器人、状态或绑定变化时在 EDT 广播装饰变化`() {
        assertTrue(hub.contains("invokeLater({ SessionDecorations.changed() }, ModalityState.any())"))
    }

    @Test
    fun `手机按钮订阅装饰变化并复用绑定操作`() {
        assertTrue(tool.contains("SessionDecorationsListener.TOPIC"))
        assertTrue(tool.contains("PhoneOperations.bind("))
        assertTrue(tool.contains("PhoneOperations.disconnect("))
    }

    @Test
    fun `弹窗里点了操作先关弹窗，再排进 IDE 事件队列执行`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt")
        val panel = source.compact(source.bodyAfter("private fun showPanel(", '{'))
        assertTrue(panel.contains("popup.cancel()ApplicationManager.getApplication().invokeLater({if(!project.isDisposed)action()},ModalityState.nonModal())"))
    }

    @Test
    fun `弹窗开着时订阅装饰变化重取内容，重连与断开现查此刻连着的机器人`() {
        val source = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneTool.kt")
        val panel = source.compact(source.bodyAfter("private fun showPanel(", '{'))
        assertTrue("开着期间订阅装饰变化", panel.contains("messageBus.connect(lifetime).subscribe(SessionDecorationsListener.TOPIC,SessionDecorationsListener{if(!popup.isDisposed&&host.refresh())refit(popup)})"))
        assertTrue("现查此刻绑定", panel.contains("funboundRobot():RobotId?=BridgeHub.getInstance().bindings.bindingForTab(file.tabId)?.robotId"))
        assertTrue("重连用此刻绑定", panel.contains("overridefunreconnect()=then{boundRobot()?.let{RobotManager.getInstance().reconnect(it)}}"))
        assertTrue("断开用此刻绑定", panel.contains("overridefundisconnect()=then{boundRobot()?.let{PhoneOperations.disconnect(project,it)}}"))
        assertFalse("不再用打开时记下的机器人", panel.contains("model?.let{"))
        val refit = source.compact(source.bodyAfter("private fun refit(popup: JBPopup)", '{'))
        assertTrue("刷新后保持右上角不动", refit.contains("Rectangle(before.x+oldWidth-size.width,before.y,size.width,size.height)"))
        assertTrue("超出屏幕时挪回屏幕内", refit.contains("ScreenUtil.moveRectangleToFitTheScreen(bounds)popup.setLocation(bounds.location)"))
    }

    @Test
    fun `三个入口都不再用原生菜单`() {
        assertFalse(tool.contains("createActionGroupPopup"))
        assertFalse(tool.contains("DefaultActionGroup"))
    }

    @Test
    fun `注册了装饰实现`() {
        assertTrue(pluginXml.contains("<extensions defaultExtensionNs=\"com.github.izerui.imux\">"))
        assertTrue(pluginXml.contains("com.github.izerui.imux.bridge.ui.BridgeSessionDecorator"))
    }
}
