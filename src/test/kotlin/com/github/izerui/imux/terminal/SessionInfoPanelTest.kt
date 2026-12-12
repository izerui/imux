package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.intellij.ui.components.JBTextArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Component
import java.awt.Container
import javax.swing.SwingUtilities

class SessionInfoPanelTest {
    private val accent = Color(0xD97757)

    private fun rows(prefix: String, n: Int) = (1..n).map { InfoRow("$prefix-$it", "说明 $it", location = "/skills/$prefix-$it") }

    private fun header(
        branch: String? = "main", model: String? = "claude-opus-5-5", fraction: Double? = 0.43, compactable: Boolean = false,
    ) = InfoHeader(
        cwd = "/project/imux", branch = branch, model = model, tokens = "1,284", context = "≈ 43%",
        contextFraction = fraction, lastRequest = "86,412", window = "200,000", compactable = compactable,
        statuses = listOf(
            InfoStatus(AgentIcons.pair, "结对编程", "未开启", false),
            InfoStatus(AgentIcons.review, "审查一次", "Codex", true),
        ),
    )

    private fun <T : Component> Container.all(type: Class<T>): List<T> =
        components.flatMap { c -> listOfNotNull(c.takeIf(type::isInstance)?.let(type::cast)) + ((c as? Container)?.all(type) ?: emptyList()) }

    /** 从自己往上每一层都可见，才算用户看得见（isShowing 要求挂在窗口上，测试里没有窗口）。 */
    private fun Component.visibleInTree(): Boolean = generateSequence(this) { it.parent }.all { it.isVisible }

    @Test
    fun `条数不超过六条的分组默认展开，超过六条的默认折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("MCP", rows("mcp", 4)), InfoPage("技能", rows("skill", 9))))
            assertTrue("4 条的 MCP 应展开", sections.isExpanded("MCP"))
            assertEquals(4, sections.sectionComponent("MCP")!!.all(JBTextArea::class.java).count { it.text.startsWith("说明") })
            assertFalse("9 条的技能应折叠", sections.isExpanded("技能"))
            assertTrue(
                "折叠的技能组不应显示任何条目",
                sections.sectionComponent("技能")!!.all(JBTextArea::class.java).none { it.text.startsWith("说明") && it.visibleInTree() },
            )
        }
    }

    @Test
    fun `技能清单晚到时按到达后的条数决定折叠，而不是沿用空清单时的展开`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("技能", emptyList(), reported = false, emptyKey = "session.info.skillsUnknown")))
            assertTrue(sections.isExpanded("技能"))
            sections.display(listOf(InfoPage("技能", rows("skill", 9))))
            assertFalse(sections.isExpanded("技能"))
        }
    }

    @Test
    fun `用户亲手折叠或展开过的分组在刷新后保持原样`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("MCP", rows("mcp", 2)), InfoPage("技能", rows("skill", 9))))
            sections.toggle("MCP")
            sections.toggle("技能")
            sections.display(listOf(InfoPage("MCP", rows("mcp", 3)), InfoPage("技能", rows("skill", 10))))
            assertFalse("折叠过的 MCP 刷新后仍折叠", sections.isExpanded("MCP"))
            assertTrue("展开过的技能刷新后仍展开", sections.isExpanded("技能"))
        }
    }

    @Test
    fun `搜索同时筛选每个分组并把它们都展开，清空后恢复原来的折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(
                listOf(
                    InfoPage("MCP", listOf(InfoRow("idea"), InfoRow("imux_session"), InfoRow("context7"))),
                    InfoPage("技能", rows("other", 8) + InfoRow("imux-promo-video", "宣传视频")),
                ),
            )
            sections.filter("imux")
            assertEquals(listOf("imux_session"), sections.visibleTitles("MCP"))
            assertEquals(listOf("imux-promo-video"), sections.visibleTitles("技能"))
            assertTrue("搜索时折叠的技能组要展开", sections.isExpanded("技能"))
            sections.filter("")
            assertFalse("清空搜索后技能组回到默认折叠", sections.isExpanded("技能"))
            assertEquals(3, sections.visibleTitles("MCP").size)
        }
    }

    @Test
    fun `搜索中点击折叠立即生效，回车重新展开，清空后恢复搜索前状态`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Codex · imux", AgentType.CODEX, {}, {})
            panel.display(header(), listOf(InfoPage("MCP", rows("idea", 2)), InfoPage("技能", rows("idea", 9))))
            panel.search.textEditor.text = "idea"
            for ((name, originallyExpanded) in listOf("MCP" to true, "技能" to false)) {
                val sectionHeader = panel.sections.headerOf(name)!!
                sectionHeader.dispatchEvent(java.awt.event.MouseEvent(
                    sectionHeader, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false,
                ))
                assertFalse("$name 搜索中点击后应立即折叠", panel.sections.isExpanded(name))
                val enter = sectionHeader.inputMap.get(javax.swing.KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0))
                sectionHeader.actionMap.get(enter).actionPerformed(java.awt.event.ActionEvent(sectionHeader, 0, null))
                assertTrue("$name 回车后应重新展开", panel.sections.isExpanded(name))
                panel.search.textEditor.text = ""
                assertEquals("$name 清空后恢复原来的状态", originallyExpanded, panel.sections.isExpanded(name))
                panel.search.textEditor.text = "idea"
            }
        }
    }

    @Test
    fun `修改搜索词重新展示匹配项，刷新保留当前搜索的折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("MCP", rows("idea", 2))))
            sections.filter("idea")
            sections.toggle("MCP")
            sections.display(listOf(InfoPage("MCP", rows("idea", 3))))
            assertFalse("刷新不应展开刚折叠的搜索结果", sections.isExpanded("MCP"))
            sections.filter("idea-2")
            assertTrue("换搜索词应重新展示匹配结果", sections.isExpanded("MCP"))
            assertEquals(listOf("idea-2"), sections.visibleTitles("MCP"))
            sections.filter("")
            assertTrue("退出搜索应恢复原本展开的分组", sections.isExpanded("MCP"))
        }
    }

    @Test
    fun 长目录下三个智能体的分支与模型在默认宽度和调整宽度后仍可见() {
        SwingUtilities.invokeAndWait {
            fun layoutTree(c: Container) {
                c.doLayout()
                c.components.filterIsInstance<Container>().forEach(::layoutTree)
            }
            for (agent in AgentType.entries) {
                val panel = SessionInfoPanel("标题", "${agent.displayName} · imux", agent, {}, {})
                panel.display(header(branch = "feature/session-info-refresh", model = "gpt-5.5").copy(
                    cwd = "/Users/developer/work/company/imux",
                ), emptyList())
                for (width in listOf(500, 700, 420)) {
                    panel.setSize(width, 620)
                    repeat(4) { layoutTree(panel) }
                    for (text in listOf("feature/session-info-refresh", "gpt-5.5")) {
                        val field = panel.all(SelectableInfoText::class.java).single { it.text == text }
                        assertTrue("$agent 宽 $width 的 $text 应有高度", field.height > 0)
                        assertEquals("$agent 宽 $width 的 $text 不应被垂直裁掉", field.height, field.visibleRect.height)
                        assertTrue("$agent 宽 $width 的 $text 应在窗口内", field.visibleRect.width > 0)
                    }
                }
            }
        }
    }

    @Test
    fun `刷新只重建内容变了的分组，没变的分组里选中的文字不丢`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            val skills = InfoPage("技能", rows("skill", 2))
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", status = "调用 1 次"))), skills))
            val description = sections.sectionComponent("技能")!!.all(JBTextArea::class.java).first { it.text == "说明 1" }
            description.select(0, 2)
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", status = "调用 2 次"))), skills))
            val after = sections.sectionComponent("技能")!!.all(JBTextArea::class.java).first { it.text == "说明 1" }
            assertSame("没变的技能组不应重建", description, after)
            assertEquals("说明", after.selectedText)
            val statuses = sections.sectionComponent("MCP")!!.all(javax.swing.JLabel::class.java).map { it.text }
            assertTrue("变了的 MCP 组应显示新次数", "调用 2 次" in statuses)
            assertFalse("旧次数不应残留", "调用 1 次" in statuses)
        }
    }

    @Test
    fun `点标题行的箭头、名字、数量、摘要各处都能展开和折叠`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("技能", rows("skill", 9))))
            val header = sections.headerOf("技能")!!
            val labels = header.all(javax.swing.JLabel::class.java)
            val title = labels.single { it.text == "技能" }
            val count = labels.single { it.text == "9" }
            val summary = labels.single { it.text.startsWith("skill-1") }
            val chevron = labels.single { it.text.isNullOrEmpty() && it.icon != null }
            fun click(c: Component) = c.dispatchEvent(
                java.awt.event.MouseEvent(c, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false),
            )
            for ((part, c) in listOf("箭头" to chevron, "名字" to title, "数量" to count, "摘要" to summary)) {
                val before = sections.isExpanded("技能")
                click(c)
                assertEquals("点$part 应切换展开状态", !before, sections.isExpanded("技能"))
            }
        }
    }

    @Test
    fun `标题行拿到焦点后按空格和回车都能切换分组`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("MCP", rows("mcp", 2))))
            val header = sections.headerOf("MCP")!!
            assertTrue(header.isFocusable)
            fun press(code: Int) {
                val key = header.inputMap.get(javax.swing.KeyStroke.getKeyStroke(code, 0))
                assertNotNull("这个键应有绑定", key)
                header.actionMap.get(key).actionPerformed(java.awt.event.ActionEvent(header, 0, null))
            }
            press(java.awt.event.KeyEvent.VK_SPACE)
            assertFalse("空格应折叠", sections.isExpanded("MCP"))
            press(java.awt.event.KeyEvent.VK_ENTER)
            assertTrue("回车应展开", sections.isExpanded("MCP"))
        }
    }

    @Test
    fun `底栏刷新和头部关闭与状态图标同样大小，图标统一着灰`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Claude Code · imux", AgentType.CLAUDE, {}, {})
            panel.display(header(), emptyList())
            val status = panel.all(StatusIcon::class.java).first()
            // 油表里的压缩按钮不在头部，另有用例。
            val buttons = panel.all(com.intellij.openapi.actionSystem.impl.ActionButton::class.java)
                .filter { it !== panel.gauge.compactButton }
            assertEquals(listOf("刷新", "关闭").size, buttons.size)
            val layout = panel.layout as java.awt.BorderLayout
            val refresh = buttons.single { it.presentation.text == ImuxBundle.message("action.refresh.text") }
            val close = buttons.single { it.presentation.text == ImuxBundle.message("action.peer.close") }
            assertTrue(SwingUtilities.isDescendingFrom(refresh, layout.getLayoutComponent(java.awt.BorderLayout.SOUTH)))
            assertTrue(SwingUtilities.isDescendingFrom(close, layout.getLayoutComponent(java.awt.BorderLayout.NORTH)))
            buttons.forEach { button ->
                assertEquals("和状态图标一样大", status.preferredSize, button.preferredSize)
                assertTrue(
                    "图标着过色，不用平台原色：${button.presentation.icon}",
                    button.presentation.icon.toString().startsWith("FilteredIcon"),
                )
            }
        }
    }

    @Test
    fun `弹窗打开时焦点不进搜索框，在内容区直接打字会转进搜索框筛选分组`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Claude Code · imux", AgentType.CLAUDE, {}, {})
            panel.display(header(), listOf(InfoPage("MCP", listOf(InfoRow("idea"), InfoRow("imux_session")))))
            assertNotSame(panel.search.textEditor, panel.preferredFocus)
            assertTrue("默认焦点组件要能拿到焦点，否则弹窗会把焦点落到别处", panel.preferredFocus.isFocusable)
            val focus = panel.preferredFocus
            fun type(c: Char) = focus.keyListeners.forEach {
                it.keyTyped(java.awt.event.KeyEvent(focus, java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, c))
            }
            "imux".forEach(::type)
            assertEquals("imux", panel.search.text)
            assertEquals(listOf("imux_session"), panel.sections.visibleTitles("MCP"))
            panel.search.text = ""
            type(' ')
            assertEquals("空格不转进搜索框", "", panel.search.text)
            panel.search.textEditor.text = "imux"
            assertEquals(listOf("imux_session"), panel.sections.visibleTitles("MCP"))
            panel.search.textEditor.text = ""
            assertEquals(listOf("idea", "imux_session"), panel.sections.visibleTitles("MCP"))
        }
    }

    @Test
    fun `展开长分组后列表停在原处，不被条目里的文字框拽到底部`() {
        val sections = SessionInfoSections(accent)
        val scroll = javax.swing.JScrollPane(sections)
        fun layoutTree(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach(::layoutTree) }
        SwingUtilities.invokeAndWait {
            sections.display(listOf(InfoPage("MCP", rows("mcp", 2)), InfoPage("技能", rows("skill", 40))))
            scroll.setSize(400, 300)
            repeat(3) { layoutTree(scroll) }
            sections.toggle("技能")
            repeat(3) { layoutTree(scroll) }
        }
        // 文字框把视图滚到光标处是排到事件队列里做的，等它们跑完再看。
        repeat(3) { SwingUtilities.invokeAndWait { layoutTree(scroll) } }
        SwingUtilities.invokeAndWait {
            assertTrue("内容应比视口高，测试才有意义", sections.height > scroll.viewport.extentSize.height)
            assertEquals("展开后应停在顶部", 0, scroll.verticalScrollBar.value)
        }
    }

    @Test
    fun `调用条按主对话与子代理两段记录次数`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", calls = InfoCalls(31, 9)), InfoRow("imux_mobile", calls = InfoCalls(0))))))
            val bars = sections.sectionComponent("MCP")!!.all(CallsBar::class.java)
            assertEquals(listOf(InfoCalls(31, 9), InfoCalls(0)), bars.map { it.calls })
        }
    }

    @Test
    fun `开着和关着的状态图标都能创建，并各自带读屏名字与悬停详情`() {
        SwingUtilities.invokeAndWait {
            val on = StatusIcon(InfoStatus(AgentIcons.review, "审查一次", "Codex", true), accent)
            val off = StatusIcon(InfoStatus(AgentIcons.pair, "结对编程", "未开启", false), accent)
            assertEquals("审查一次: Codex", on.accessibleContext.accessibleName)
            assertTrue(on.toolTipText.contains("审查一次") && on.toolTipText.contains("Codex"))
            assertEquals("结对编程: 未开启", off.accessibleContext.accessibleName)
            assertTrue(off.toolTipText.contains("结对编程") && off.toolTipText.contains("未开启"))
        }
    }

    @Test
    fun `油表有占比时按占比填充，超过百分百按满格，没有占比时留空`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CLAUDE)
            gauge.display(header(fraction = 0.43))
            assertEquals(0.43, gauge.fraction!!, 1e-9)
            gauge.display(header(fraction = 1.7))
            assertEquals(1.0, gauge.fraction!!, 1e-9)
            gauge.display(header(fraction = null))
            assertNull(gauge.fraction)
        }
    }

    @Test
    fun `头部显示工作目录、分支和模型，缺分支或模型时只隐藏对应那一项`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Claude Code · imux", AgentType.CLAUDE, {}, {})
            fun field(text: String) = panel.all(SelectableInfoText::class.java).firstOrNull { it.text == text }
            panel.display(header(), emptyList())
            assertNotNull(field("/project/imux"))
            assertTrue(field("main")!!.visibleInTree())
            assertTrue(field("claude-opus-5-5")!!.visibleInTree())
            assertEquals(2, panel.all(StatusIcon::class.java).size)

            assertTrue(panel.branchItem.isVisible && panel.modelItem.isVisible)

            panel.display(header(branch = null, model = "gpt-5.5"), emptyList())
            assertFalse("没有分支时分支那项应隐藏", panel.branchItem.isVisible)
            assertTrue("模型仍应显示", panel.modelItem.isVisible && field("gpt-5.5")!!.visibleInTree())

            panel.display(header(branch = "dev", model = null), emptyList())
            assertTrue("分支回来后应重新显示", panel.branchItem.isVisible && field("dev")!!.visibleInTree())
            assertFalse("没有模型时模型那项应隐藏", panel.modelItem.isVisible)
        }
    }

    @Test
    fun `压缩按钮紧跟大字占比，悬停说明会发什么，终端运行时可点、未运行时置灰`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CODEX)
            val row = gauge.compactButton.parent.components.toList()
            assertEquals("按钮应排在大字占比之后、用量说明之前", 1, row.indexOf(gauge.compactButton))
            assertEquals(ImuxBundle.message("session.info.compact"), gauge.compactButton.presentation.text)
            assertEquals(ImuxBundle.message("session.info.compact.tip", "Codex"), gauge.compactButton.presentation.description)
            assertTrue(gauge.compactButton.presentation.description.contains("/compact"))
            assertFalse("取得数据之前应置灰", gauge.compactButton.presentation.isEnabled)
            gauge.display(header(compactable = true))
            assertTrue("终端运行时应可点", gauge.compactButton.presentation.isEnabled)
            gauge.display(header(compactable = false))
            assertFalse("终端未运行时应置灰", gauge.compactButton.presentation.isEnabled)
        }
    }

    @Test
    fun `点压缩按钮会调用发送，发出去时底栏不提示，没发出去时底栏说明原因，置灰时不发`() {
        SwingUtilities.invokeAndWait {
            var calls = 0
            var sent = true
            val panel = SessionInfoPanel("标题", "Claude Code · imux", AgentType.CLAUDE, {}, {}, { calls++; sent })
            panel.display(header(compactable = true), emptyList())
            panel.gauge.requestCompact()
            assertEquals(1, calls)
            assertEquals("发出去了就不提示", "", panel.readStatus.text)
            sent = false
            panel.gauge.requestCompact()
            assertEquals(2, calls)
            assertEquals(ImuxBundle.message("session.info.compact.failed"), panel.readStatus.text)
            panel.display(header(compactable = false), emptyList())
            panel.gauge.requestCompact()
            assertEquals("置灰时不应发送", 2, calls)
        }
    }
}
