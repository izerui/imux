package com.github.izerui.imux.bridge.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.model.AgentType
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Point
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import javax.accessibility.AccessibleRole
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class PhoneMenuPanelTest {
    private fun robot(id: String, state: RobotMenuState, enabled: Boolean = true, current: Boolean = false, session: String? = null) =
        PhoneMenuEntry.Robot(RobotId(id), "名-$id", state, "状态-$id", enabled, current, session, AgentType.CODEX.takeIf { session != null }, "飞书")

    private val current = robot("cur", RobotMenuState.CONNECTED, enabled = false, current = true)
    private val idle = robot("idle", RobotMenuState.IDLE)
    private val other = robot("other", RobotMenuState.CONNECTED, session = "另一个会话")
    private val unpaired = robot("unpaired", RobotMenuState.UNPAIRED, enabled = false)
    private val entries = listOf(current, idle, unpaired, other, PhoneMenuEntry.AddRobot)
    private val online = PhoneBindingModel(RobotId("cur"), "飞书", "我的飞书", null)

    private class Calls : PhoneMenuHandler {
        val log = mutableListOf<String>()
        override fun bind(robotId: RobotId) { log += "bind:${robotId.value}" }
        override fun reconnect() { log += "reconnect" }
        override fun disconnect() { log += "disconnect" }
        override fun help() { log += "help" }
        override fun manage() { log += "manage" }
        override fun add() { log += "add" }
    }

    private fun content(model: PhoneBindingModel?, list: List<PhoneMenuEntry> = entries) = phoneMenuContent(model, list, "在线", "连接中…")

    private fun panel(c: PhoneMenuContent, calls: PhoneMenuHandler = Calls()) = PhoneMenuPanel(c, AgentType.CLAUDE, calls)

    private fun <T : Component> Container.all(type: Class<T>): List<T> =
        components.flatMap { c -> listOfNotNull(c.takeIf(type::isInstance)?.let(type::cast)) + ((c as? Container)?.all(type) ?: emptyList()) }

    private fun layoutTree(c: Component) {
        c.doLayout()
        (c as? Container)?.components?.forEach(::layoutTree)
    }

    /** 按首选大小摆好整个面板，列表的格子位置才有意义。 */
    private fun laidOut(p: PhoneMenuPanel) = p.apply {
        size = preferredSize
        repeat(3) { layoutTree(this) }
    }

    private fun mouse(c: Component, id: Int, at: Point) =
        c.dispatchEvent(MouseEvent(c, id, 0, 0, at.x, at.y, 1, false, MouseEvent.BUTTON1))

    private fun center(p: PhoneMenuPanel, index: Int): Point =
        p.robotList.getCellBounds(index, index).let { Point(it.centerX.toInt(), it.centerY.toInt()) }

    private fun ids(p: PhoneMenuPanel) = (0 until p.robotList.model.size).map { p.robotList.model.getElementAt(it).robotId.value }

    /** 组件在根组件里的可见区域：相对位置加上被各层父容器裁剪后的范围。 */
    private fun visibleIn(root: Component, c: Component): Rectangle {
        var r = Rectangle(0, 0, c.width, c.height)
        var cur: Component = c
        while (cur !== root) {
            val parent = cur.parent
            r.translate(cur.x, cur.y)
            r = r.intersection(Rectangle(0, 0, parent.width, parent.height))
            cur = parent
        }
        return r
    }

    @Test
    fun `连接卡按在线、连接中、异常、未连接四种情况各自给出状态与可用操作`() {
        val on = content(online)
        assertEquals(PhoneCard("我的飞书", "飞书", "在线", PhoneTone.ONLINE), on.card)
        assertTrue(on.canReconnect)
        assertFalse(on.canAdd)

        val connecting = content(online.copy(connecting = true))
        assertEquals(PhoneCard("我的飞书", "飞书", "连接中…", PhoneTone.CONNECTING), connecting.card)
        assertTrue("连接中也能重新连接", connecting.canReconnect)
        assertFalse("连接中不给添加", connecting.canAdd)

        val problem = content(online.copy(problem = "连接失败：网络不可达", problemKind = "Failed"))
        assertEquals(PhoneCard("我的飞书", "飞书", "连接失败：网络不可达", PhoneTone.PROBLEM), problem.card)
        assertTrue(problem.canReconnect)
        assertFalse("异常时不给添加", problem.canAdd)

        val unbound = content(null)
        assertNull(unbound.card)
        assertFalse("未连接没有可重连的", unbound.canReconnect)
        assertTrue("未连接才给添加机器人", unbound.canAdd)
    }

    @Test
    fun `收发受阻时不给重新连接，重连解决不了`() {
        val failing = content(online.copy(problem = "收发受阻", problemKind = "SendFailing"))
        assertFalse(failing.canReconnect)
        SwingUtilities.invokeAndWait { assertNull(panel(failing).reconnectButton) }
    }

    @Test
    fun `已连接时卡片上那个机器人不再出现在列表里，未连接时列表包含全部机器人`() {
        assertEquals(listOf("idle", "unpaired", "other"), content(online).robots.map { it.robotId.value })
        val unboundList = entries.map { if (it == current) idle.copy(robotId = RobotId("cur")) else it }
        assertEquals(listOf("cur", "idle", "unpaired", "other"), content(null, unboundList).robots.map { it.robotId.value })
        SwingUtilities.invokeAndWait { assertEquals("列表里显示的就是这些", listOf("idle", "unpaired", "other"), ids(panel(content(online)))) }
    }

    @Test
    fun `卡片上的机器人即使在列表数据里被标成未配对，也不会在列表里重复出现`() {
        val odd = robot("cur", RobotMenuState.UNPAIRED, enabled = false)
        assertEquals(listOf("idle"), content(online, listOf(odd, idle)).robots.map { it.robotId.value })
    }

    @Test
    fun `没有机器人时列表写还没有机器人`() {
        assertTrue(content(null, listOf(PhoneMenuEntry.NoRobots, PhoneMenuEntry.AddRobot)).noRobots)
        assertFalse(content(online).noRobots)
    }

    @Test
    fun `已连接且没有别的机器人时不显示空的换绑区，未连接时即使没有机器人也显示提示和添加`() {
        SwingUtilities.invokeAndWait {
            fun section(p: PhoneMenuPanel) = (p.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER) as Container
            assertFalse("只有当前机器人时不显示", section(panel(content(online, listOf(current, PhoneMenuEntry.AddRobot)))).isVisible)
            assertTrue("有别的机器人时显示", section(panel(content(online))).isVisible)
            val empty = panel(content(null, listOf(PhoneMenuEntry.NoRobots, PhoneMenuEntry.AddRobot)))
            assertTrue(section(empty).isVisible)
            assertTrue("应写还没有机器人", ImuxBundle.message("bridge.action.none") in section(empty).all(JLabel::class.java).map { it.text })
            assertTrue("应有添加机器人", empty.links.any { it.text == ImuxBundle.message("bridge.action.add") })
        }
    }

    @Test
    fun `单击可选的机器人行会连接它，单击未配对的行没有反应`() {
        SwingUtilities.invokeAndWait {
            val calls = Calls()
            val p = laidOut(panel(content(online), calls))
            for (i in ids(p).indices) {
                calls.log.clear()
                mouse(p.robotList, MouseEvent.MOUSE_CLICKED, center(p, i))
                val id = ids(p)[i]
                if (id == "unpaired") assertTrue("点未配对的不应触发任何操作", calls.log.isEmpty())
                else assertEquals("点「$id」应连接它", listOf("bind:$id"), calls.log)
            }
        }
    }

    @Test
    fun `鼠标悬停在可选的行上就选中它，悬停在未配对的行上不改变选中`() {
        SwingUtilities.invokeAndWait {
            val p = laidOut(panel(content(online)))
            mouse(p.robotList, MouseEvent.MOUSE_MOVED, center(p, 0))
            assertEquals("idle", p.selectedRobot?.value)
            mouse(p.robotList, MouseEvent.MOUSE_MOVED, center(p, 1))
            assertEquals("悬停未配对不改变选中", "idle", p.selectedRobot?.value)
            mouse(p.robotList, MouseEvent.MOUSE_MOVED, center(p, 2))
            assertEquals("other", p.selectedRobot?.value)
        }
    }

    @Test
    fun `鼠标按下或单击未配对的行时，选中项不动，也不会跳到相邻的行`() {
        SwingUtilities.invokeAndWait {
            val p = laidOut(panel(content(online)))
            p.robotList.selectedIndex = 0
            for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED)) {
                mouse(p.robotList, id, center(p, 1))
                assertEquals("按在未配对的行上，选中仍是 idle", "idle", p.selectedRobot?.value)
            }
        }
    }

    @Test
    fun `代码里关掉了平台列表的展开悬浮层（测试环境里平台默认不开，只能查源码）`() {
        // 平台在单元测试里本来就不开展开悬浮层，查 isEnabled 恒为 false、抓不住回退，所以钉住源码里的调用。
        val source = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneMenuPanel.kt")
        assertTrue(source.compact(source.bodyAfter("private fun robotList(): JBList<PhoneMenuEntry.Robot>", '{')).contains("list.setExpandableItemsEnabled(false)"))
    }

    @Test
    fun `打字筛选只按可选机器人的名字和平台匹配，未配对的不参与匹配`() {
        assertEquals("名-idle 飞书", robotSearchText(idle))
        assertNull("未配对的不参与匹配，免得命中后选中项落到不相干的邻行", robotSearchText(unpaired))
        val source = com.github.izerui.imux.SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/PhoneMenuPanel.kt")
        assertTrue("打字筛选用的就是这个函数", source.compact(source.bodyAfter("private fun robotList(): JBList<PhoneMenuEntry.Robot>", '{')).contains("ListSpeedSearch.installOn(list,::robotSearchText)"))
    }

    @Test
    fun `按住鼠标从可选行拖到未配对的行上，选中项停在原来那行，不跳到第三行`() {
        SwingUtilities.invokeAndWait {
            val p = laidOut(panel(content(online)))
            mouse(p.robotList, MouseEvent.MOUSE_PRESSED, center(p, 0))
            assertEquals("idle", p.selectedRobot?.value)
            p.robotList.dispatchEvent(MouseEvent(p.robotList, MouseEvent.MOUSE_DRAGGED, 0, java.awt.event.InputEvent.BUTTON1_DOWN_MASK, center(p, 1).x, center(p, 1).y, 1, false, MouseEvent.BUTTON1))
            assertEquals("拖到未配对行上，选中仍是 idle", "idle", p.selectedRobot?.value)
        }
    }

    @Test
    fun `首尾是未配对的行时，跳到最后和跳到最前仍会落到最近的可选行`() {
        SwingUtilities.invokeAndWait {
            val endDead = panel(content(null, listOf(idle, other, unpaired)))
            fun act(p: PhoneMenuPanel, name: String) = p.robotList.actionMap.get(name).actionPerformed(ActionEvent(p.robotList, 0, null))
            endDead.robotList.selectedIndex = 0
            act(endDead, "selectLastRow")
            assertEquals("跳到最后：最后一行未配对，落到它前面的 other", "other", endDead.selectedRobot?.value)
            val startDead = panel(content(null, listOf(unpaired, idle, other)))
            startDead.robotList.selectedIndex = 2
            act(startDead, "selectFirstRow")
            assertEquals("跳到最前：第一行未配对，落到它后面的 idle", "idle", startDead.selectedRobot?.value)
        }
    }

    @Test
    fun `未配对的行选不中：选到它时顺着方向落到最近的可选行，全是未配对时什么都选不中`() {
        SwingUtilities.invokeAndWait {
            val p = panel(content(online))
            p.robotList.selectedIndex = 0
            p.robotList.selectedIndex = 1
            assertEquals("往下选到未配对，落到下面的 other", "other", p.selectedRobot?.value)
            p.robotList.selectedIndex = 1
            assertEquals("往上选到未配对，落到上面的 idle", "idle", p.selectedRobot?.value)

            val dead = panel(content(null, listOf(unpaired, PhoneMenuEntry.AddRobot)))
            dead.robotList.selectedIndex = 0
            assertNull("全是未配对时选不中", dead.selectedRobot)
        }
    }

    @Test
    fun `上下键用平台列表自带的移动，跳过未配对并停在两端`() {
        SwingUtilities.invokeAndWait {
            val p = panel(content(online))
            val list = p.robotList
            fun press(code: Int) {
                val key = list.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(code, 0))
                assertNotNull("这个键应由列表自己处理", key)
                list.actionMap.get(key).actionPerformed(ActionEvent(list, 0, null))
            }
            press(KeyEvent.VK_DOWN)
            assertEquals("idle", p.selectedRobot?.value)
            press(KeyEvent.VK_DOWN)
            assertEquals("跳过未配对", "other", p.selectedRobot?.value)
            press(KeyEvent.VK_DOWN)
            assertEquals("停在最后一个", "other", p.selectedRobot?.value)
            press(KeyEvent.VK_UP)
            assertEquals("往上同样跳过未配对", "idle", p.selectedRobot?.value)
            press(KeyEvent.VK_UP)
            assertEquals("停在第一个", "idle", p.selectedRobot?.value)
        }
    }

    @Test
    fun `回车绑在列表自己身上并连接选中的机器人，弹窗本身不拦截任何按键`() {
        SwingUtilities.invokeAndWait {
            val calls = Calls()
            val p = panel(content(online), calls)
            val key = p.robotList.getInputMap(JComponent.WHEN_FOCUSED).get(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))
            assertNotNull("回车应绑在列表上", key)
            val enter = p.robotList.actionMap.get(key)
            enter.actionPerformed(ActionEvent(p.robotList, 0, null))
            assertTrue("没选中时回车什么都不做", calls.log.isEmpty())
            p.robotList.selectedIndex = 2
            enter.actionPerformed(ActionEvent(p.robotList, 0, null))
            assertEquals(listOf("bind:other"), calls.log)
            assertTrue("弹窗层面不注册快捷键，焦点在按钮上时回车照常按按钮", ActionUtil.getActions(p).isEmpty())
        }
    }

    @Test
    fun `重新连接与断开按钮各自触发对应操作，异常时重新连接用醒目样式`() {
        SwingUtilities.invokeAndWait {
            val calls = Calls()
            val p = panel(content(online), calls)
            p.reconnectButton!!.doClick()
            p.disconnectButton!!.doClick()
            assertEquals(listOf("reconnect", "disconnect"), calls.log)
            assertNotEquals(true, p.reconnectButton.getClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY))
            val problem = panel(content(online.copy(problem = "失败", problemKind = "Failed")))
            assertEquals(true, problem.reconnectButton!!.getClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY))
        }
    }

    @Test
    fun `底部入口：已连接有说明与管理两项，未连接再多添加机器人，各自触发对应操作`() {
        SwingUtilities.invokeAndWait {
            val calls = Calls()
            val bound = panel(content(online), calls)
            assertEquals(2, bound.links.size)
            bound.links.forEach(ActionLink::doClick)
            assertEquals(listOf("help", "manage"), calls.log)

            calls.log.clear()
            val unbound = panel(content(null), calls)
            assertEquals(3, unbound.links.size)
            unbound.links.forEach(ActionLink::doClick)
            assertEquals(listOf("help", "manage", "add"), calls.log)
            assertNull("未连接没有重新连接与断开", unbound.reconnectButton ?: unbound.disconnectButton)
        }
    }

    @Test
    fun `打开时焦点：有可选机器人给列表，已连接但没有可选的给断开按钮，未连接且没有可选的给第一个链接`() {
        SwingUtilities.invokeAndWait {
            val withRobots = panel(content(online))
            assertSame(withRobots.robotList, withRobots.preferredFocus)
            val alone = panel(content(online, listOf(current, unpaired)))
            assertSame(alone.disconnectButton, alone.preferredFocus)
            val empty = panel(content(null, listOf(PhoneMenuEntry.NoRobots, PhoneMenuEntry.AddRobot)))
            assertSame(empty.links.first(), empty.preferredFocus)
        }
    }

    @Test
    fun `说明文字固定按定宽换行，长文字换成多行`() {
        SwingUtilities.invokeAndWait {
            val hint = PhoneMenuPanel.WrappedHint("很长的说明文字".repeat(20))
            val oneLine = PhoneMenuPanel.WrappedHint("短")
            assertEquals(JBUI.scale(290), hint.preferredSize.width)
            assertEquals(JBUI.scale(290), oneLine.preferredSize.width)
            assertTrue("长文字应换成多行", hint.preferredSize.height > oneLine.preferredSize.height * 2)
        }
    }

    @Test
    fun `卡片和列表里名字太长时平台标签都完整可见，名字省略并能悬停看全文，卡片上的失败原因换行显示全文`() {
        SwingUtilities.invokeAndWait {
            val long = "超长的名字或说明".repeat(12)
            val p = laidOut(panel(content(online.copy(robotName = long, problem = long, problemKind = "Failed"), listOf(current, idle.copy(label = long, status = long)))))

            // 卡片（只在卡片里找：列表把画出来的行放在它自己的渲染容器里，会混进来）
            val card = (p.layout as BorderLayout).getLayoutComponent(BorderLayout.NORTH) as Container
            val cardLabels = card.all(JLabel::class.java)
            val cardName = cardLabels.single { it.text == long }
            assertTrue("卡片名字被压缩", cardName.width < cardName.getFontMetrics(cardName.font).stringWidth(long))
            assertEquals("卡片名字悬停看全文", long, cardName.toolTipText)
            val cardTag = cardLabels.single { it.text == "飞书" }
            assertEquals("卡片平台标签完整可见", cardTag.preferredSize.width, visibleIn(p, cardTag).width)
            val reason = card.all(PhoneMenuPanel.WrappedHint::class.java).single { it.text == long }
            assertTrue("失败原因换成多行", reason.preferredSize.height > reason.getFontMetrics(reason.font).height * 2)

            // 列表：按列表的实际宽度摆一次渲染出来的这一行
            val list = p.robotList
            assertTrue("列表宽度跟着弹窗走，不被长名字撑宽", list.width <= p.width)
            val row = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(0), 0, false, false) as Container
            row.setSize(list.width, row.preferredSize.height)
            repeat(3) { layoutTree(row) }
            val rowLabels = row.all(JLabel::class.java)
            val rowTag = rowLabels.single { it.text == "飞书" }
            assertEquals("列表平台标签完整可见", rowTag.preferredSize.width, visibleIn(row, rowTag).width)
            rowLabels.filter { it.text == long }.also { assertEquals("名字和状态", 2, it.size) }.forEach {
                assertTrue("列表里被压缩", it.width < it.getFontMetrics(it.font).stringWidth(long))
                assertTrue("仍在行内可见", it.width > 0 && visibleIn(row, it).width == it.width)
            }
            assertTrue("列表行悬停看全文", (row as JComponent).toolTipText.contains(long))
        }
    }

    @Test
    fun `机器人多时列表区不超过上限并出滚动条，少时按内容高度`() {
        SwingUtilities.invokeAndWait {
            val many = panel(content(null, (1..20).map { robot("r$it", RobotMenuState.IDLE) }))
            val h = many.listScroll.preferredSize.height
            assertTrue("不超过上限", h <= JBUI.scale(340))
            assertTrue("内容比可视区域高，会出滚动条", many.robotList.preferredSize.height > h)
            val few = panel(content(null, listOf(idle)))
            assertEquals("少的时候按内容高度", few.robotList.preferredSize.height, few.listScroll.preferredSize.height)
        }
    }

    @Test
    fun `机器人多到滚动时，选中的行会被滚进视野`() {
        SwingUtilities.invokeAndWait {
            val many = (1..20).map { robot("r$it", RobotMenuState.IDLE) }
            val p = laidOut(panel(content(null, many)))
            p.robotList.selectedIndex = 19
            assertTrue("最后一行应在可见范围内", p.listScroll.viewport.viewRect.contains(p.robotList.getCellBounds(19, 19)))
        }
    }

    @Test
    fun `读屏软件通过列表读到的每一行都有名字、平台、状态和会话，未配对的那行报为不可用`() {
        SwingUtilities.invokeAndWait {
            val p = laidOut(panel(content(online)))
            val list = p.robotList
            assertEquals(AccessibleRole.LIST, list.accessibleContext.accessibleRole)
            assertEquals(3, list.accessibleContext.accessibleChildrenCount)
            for (i in 0 until list.model.size) {
                val entry = list.model.getElementAt(i)
                val child = list.accessibleContext.getAccessibleChild(i).accessibleContext
                listOfNotNull(entry.label, entry.channel, entry.status, entry.session).forEach {
                    assertTrue("第 $i 行读屏名字应含「$it」", child.accessibleName.contains(it))
                }
                val enabled = child.accessibleStateSet.contains(javax.accessibility.AccessibleState.ENABLED)
                assertEquals("第 $i 行（${entry.robotId.value}）可用状态应与能否选中一致", entry.enabled, enabled)
            }
        }
    }

    @Test
    fun `弹窗开着时内容没变不换面板，变了才换，被别处断开后卡片变成未连接`() {
        SwingUtilities.invokeAndWait {
            var cur = content(online)
            val host = PhoneMenuHost({ cur }) { c -> panel(c) }
            val first = host.panel
            assertFalse("内容没变", host.refresh())
            assertSame("没变不换面板", first, host.panel)

            cur = content(online.copy(connecting = true))
            assertTrue("内容变了", host.refresh())
            assertNotEquals("换上新面板", first, host.panel)
            assertEquals(PhoneTone.CONNECTING, host.content.card!!.tone)
            assertEquals("外壳里只有新面板", listOf<Component>(host.panel), host.components.toList())

            cur = content(null)
            host.refresh()
            assertNull(host.content.card)
        }
    }

    @Test
    fun `换面板时选中的机器人和焦点所在的列表、按钮、链接各自接到新面板里对应的那个`() {
        SwingUtilities.invokeAndWait {
            val host = PhoneMenuHost({ content(online) }) { c -> panel(c) }
            val next = content(online.copy(connecting = true))
            host.panel.robotList.selectedIndex = 2

            val toList = host.refreshWith(next, host.panel.robotList)
            assertSame("焦点在列表上", host.panel.robotList, toList)
            assertEquals("选中项接过去", "other", host.panel.selectedRobot?.value)

            val toDisconnect = host.refreshWith(next, host.panel.disconnectButton)
            assertSame("焦点在断开上，换面板后仍在断开上", host.panel.disconnectButton, toDisconnect)
            val toReconnect = host.refreshWith(next, host.panel.reconnectButton)
            assertSame("焦点在重新连接上", host.panel.reconnectButton, toReconnect)
            val toLink = host.refreshWith(next, host.panel.links[1])
            assertSame("焦点在第二个链接上", host.panel.links[1], toLink)

            val gone = host.refreshWith(content(online.copy(problem = "收发受阻", problemKind = "SendFailing")), host.panel.reconnectButton)
            assertSame("重新连接按钮没了，交给默认焦点", host.panel.preferredFocus, gone)
            assertNull("没有焦点时不抢焦点", host.refreshWith(next, null))
        }
    }
}
