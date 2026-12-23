package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiReportType
import com.github.izerui.imux.session.PiSessionReport
import com.github.izerui.imux.session.SessionUsage
import com.intellij.icons.AllIcons
import com.intellij.ui.components.JBTextArea
import com.intellij.util.IconUtil
import com.intellij.util.ui.NamedColorUtil
import org.junit.Assert.assertArrayEquals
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
import java.awt.image.BufferedImage
import javax.swing.Icon
import javax.swing.SwingUtilities

class SessionInfoPanelTest {
    private val accent = Color(0xD97757)

    private fun rows(prefix: String, n: Int) = (1..n).map { InfoRow("$prefix-$it", "说明 $it", location = "/skills/$prefix-$it") }

    private fun header(
        branch: String? = "main", model: String? = "claude-opus-5-5", fraction: Double? = 0.43, compactable: Boolean = false,
    ) = InfoHeader(
        cwd = "/project/imux", branch = branch, model = model, tokens = "1,284", context = "43%",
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

    /** 一个 MCP 分段：每个服务下挂若干工具（说明写成「说明 工具名」，方便判断展开没有）。 */
    private fun mcp(vararg services: Pair<String, List<String>>) = InfoPage("MCP", services.map { (name, tools) ->
        InfoRow(name, calls = InfoCalls(1), children = InfoPage("工具", tools.map { InfoRow(it, "说明 $it", calls = InfoCalls(0)) }, showCalls = true))
    }, showCalls = true)

    private fun SessionInfoSections.serviceHeader(name: String) = all(javax.swing.JComponent::class.java)
        .first { it.accessibleContext?.accessibleName == name && it.isFocusable }

    /** 某个服务展开着：它的工具说明用户看得见。 */
    private fun SessionInfoSections.shows(tool: String) =
        all(JBTextArea::class.java).any { it.text == "说明 $tool" && it.visibleInTree() }

    private fun press(header: javax.swing.JComponent, key: Int) {
        val action = header.inputMap.get(javax.swing.KeyStroke.getKeyStroke(key, 0))
        header.actionMap.get(action).actionPerformed(java.awt.event.ActionEvent(header, 0, null))
    }

    @Test
    fun `服务默认收起，点服务行的图标、名字、次数各处都能展开和收起`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(mcp("idea" to listOf("read_file"))))
            assertFalse("默认收起", sections.shows("read_file"))
            val header = sections.serviceHeader("idea")
            assertEquals("服务行悬停不变手型，与技能一致", java.awt.Cursor.DEFAULT_CURSOR, header.cursor.type)
            val parts = listOf(header) + header.all(javax.swing.JLabel::class.java)
            assertEquals("服务标题只保留折叠箭头", listOf(AllIcons.General.ChevronRight),
                parts.filterIsInstance<javax.swing.JLabel>().mapNotNull { it.icon })
            for (part in parts) {
                val before = sections.shows("read_file")
                part.mouseListeners.forEach { it.mouseClicked(java.awt.event.MouseEvent(part, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false)) }
                assertEquals("点「${(part as? javax.swing.JLabel)?.text ?: "行"}」应切换", !before, sections.shows("read_file"))
            }
        }
    }

    @Test
    fun `服务行拿到焦点后按空格和回车都能展开收起，刷新后保持用户的选择`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(mcp("idea" to listOf("read_file"))))
            press(sections.serviceHeader("idea"), java.awt.event.KeyEvent.VK_SPACE)
            assertTrue("空格展开", sections.shows("read_file"))
            sections.display(listOf(mcp("idea" to listOf("read_file", "build_project"))))
            assertTrue("刷新后仍展开", sections.shows("read_file") && sections.shows("build_project"))
            press(sections.serviceHeader("idea"), java.awt.event.KeyEvent.VK_ENTER)
            assertFalse("回车收起", sections.shows("read_file"))
        }
    }

    @Test
    fun `搜索命中工具时展开所属服务，搜索中可临时收起，换词或清空后按规则恢复`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(mcp("idea" to listOf("read_file", "build_project"), "imux_code" to listOf("find_references"))))
            sections.filter("build")
            assertEquals("只剩命中的服务", listOf("idea"), sections.visibleTitles("MCP"))
            assertTrue("命中的服务自动展开", sections.shows("build_project"))
            assertFalse("同服务没命中的工具不显示", sections.shows("read_file"))
            press(sections.serviceHeader("idea"), java.awt.event.KeyEvent.VK_ENTER)
            assertFalse("搜索中收起立即生效", sections.shows("build_project"))
            sections.display(listOf(mcp("idea" to listOf("read_file", "build_project", "build_all"), "imux_code" to listOf("find_references"))))
            assertFalse("刷新不应展开刚收起的搜索结果", sections.shows("build_project"))
            sections.filter("find")
            assertTrue("换搜索词重新展开命中的服务", sections.shows("find_references"))
            sections.filter("")
            assertEquals(listOf("idea", "imux_code"), sections.visibleTitles("MCP"))
            assertFalse("清空后回到默认收起", sections.shows("find_references"))
        }
    }

    @Test
    fun `展开工具很多的服务后列表停在原处，不被条目里的文字框拽到底部`() {
        val sections = SessionInfoSections(accent)
        val scroll = javax.swing.JScrollPane(sections)
        fun layoutTree(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach(::layoutTree) }
        SwingUtilities.invokeAndWait {
            sections.display(listOf(mcp("idea" to (1..40).map { "tool_$it" })))
            scroll.setSize(400, 300)
            repeat(3) { layoutTree(scroll) }
            press(sections.serviceHeader("idea"), java.awt.event.KeyEvent.VK_ENTER)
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
    fun `弹窗按分段只显示一组，分段在搜索框上面，分段上的数量随搜索变化`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Codex · imux", AgentType.CODEX, {}, {})
            val tools = InfoPage("工具", listOf(InfoRow("mcp__idea__read_file")), showCalls = true)
            panel.display(header(), listOf(
                InfoPage("MCP", listOf(InfoRow("idea", children = tools), InfoRow("imux_session", children = tools.copy(rows = emptyList())))),
                InfoPage("技能", rows("skill", 3)),
            ))
            assertTrue("默认是 MCP", panel.sections.sectionComponent("MCP") != null && panel.sections.sectionComponent("技能") == null)
            assertTrue("分段没有自己的标题行", panel.sections.all(javax.swing.JComponent::class.java).none { it.accessibleContext?.accessibleName == "MCP" && it.isFocusable })
            assertEquals(listOf(2, 3), listOf(panel.tabs.countOf(0), panel.tabs.countOf(1)))
            panel.tabs.select(1)
            assertTrue("切到技能只显示技能", panel.sections.sectionComponent("技能") != null && panel.sections.sectionComponent("MCP") == null)
            panel.search.textEditor.text = "skill-2"
            assertEquals("搜索后 MCP 没有命中", 0, panel.tabs.countOf(0))
            assertEquals("搜索后技能剩 1 条", 1, panel.tabs.countOf(1))
            panel.search.textEditor.text = ""
            panel.tabs.select(0)
            assertEquals(listOf("idea", "imux_session"), panel.sections.visibleTitles("MCP"))
            panel.setSize(500, 736)
            fun layoutTree(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach(::layoutTree) }
            repeat(4) { layoutTree(panel) }
            fun y(c: java.awt.Component) = SwingUtilities.convertPoint(c.parent, c.location, panel).y
            assertTrue("分段在搜索框上面", y(panel.tabs) < y(panel.search))
            // 点过分段后直接打字也进搜索框。
            panel.tabs.keyListeners.forEach {
                it.keyTyped(java.awt.event.KeyEvent(panel.tabs, java.awt.event.KeyEvent.KEY_TYPED, 0L, 0, java.awt.event.KeyEvent.VK_UNDEFINED, 's'))
            }
            assertEquals("s", panel.search.text)
            panel.search.text = ""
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
    fun `底栏刷新和头部关闭与状态图标同样大小，图标统一着灰`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Claude Code · imux", AgentType.CLAUDE, {}, {})
            panel.display(header(), emptyList())
            val status = panel.all(StatusIcon::class.java).first()
            val buttons = panel.all(com.intellij.openapi.actionSystem.impl.ActionButton::class.java)
            assertEquals(listOf("刷新", "关闭").size, buttons.size)
            val layout = panel.layout as java.awt.BorderLayout
            val refresh = buttons.single { it.presentation.text == ImuxBundle.message("action.refresh.text") }
            val close = buttons.single { it.presentation.text == ImuxBundle.message("action.peer.close") }
            assertTrue(SwingUtilities.isDescendingFrom(refresh, layout.getLayoutComponent(java.awt.BorderLayout.SOUTH)))
            assertTrue(SwingUtilities.isDescendingFrom(close, layout.getLayoutComponent(java.awt.BorderLayout.NORTH)))
            fun pixels(icon: Icon): IntArray {
                val image = BufferedImage(icon.iconWidth, icon.iconHeight, BufferedImage.TYPE_INT_ARGB)
                val g = image.createGraphics()
                try { icon.paintIcon(panel, g, 0, 0) } finally { g.dispose() }
                return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
            }
            for ((button, original) in listOf(refresh to AllIcons.Actions.Refresh, close to AllIcons.Actions.Close)) {
                assertEquals("和状态图标一样大", status.preferredSize, button.preferredSize)
                val actual = requireNotNull(button.presentation.icon)
                assertNotSame("不用平台原色图标", original, actual)
                val gray = IconUtil.colorize(original, NamedColorUtil.getInactiveTextColor())
                assertArrayEquals("实际绘制的图标应为灰色", pixels(gray), pixels(actual))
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
    fun `主对话与子代理分开记录，调用条和次数只显示两者合计`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            val tools = InfoPage("工具", emptyList(), showCalls = true)
            sections.display(listOf(InfoPage("MCP", listOf(InfoRow("idea", calls = InfoCalls(31, 9), children = tools),
                InfoRow("imux_mobile", calls = InfoCalls(0), children = tools)), showCalls = true)))
            val bars = sections.sectionComponent("MCP")!!.all(CallsBar::class.java)
            assertEquals("记录仍分开", listOf(InfoCalls(31, 9), InfoCalls(0)), bars.map { it.calls })
            assertEquals("横条按合计画", listOf(40, 0), bars.map { it.calls.total })
            val labels = sections.sectionComponent("MCP")!!.all(javax.swing.JLabel::class.java).map { it.text }
            assertTrue("次数写合计 40 次", ImuxBundle.message("session.info.times", 40) in labels)
            assertFalse("不再单独写主对话 31 次", ImuxBundle.message("session.info.times", 31) in labels)
            assertFalse("不再单独写子代理 9 次", ImuxBundle.message("session.info.times", 9) in labels)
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
    fun `会话详情页的压缩按钮和右上角功能按钮一样大`() {
        SwingUtilities.invokeAndWait {
            val pill = ToolPill(object : SessionTool {
                override fun state() = ToolState(com.intellij.icons.AllIcons.General.ShowInfos, "t", "d")
                override fun perform(anchor: javax.swing.JComponent) {}
            })
            val button = ContextGauge(AgentType.CODEX).compactButton
            assertEquals("首选大小与右上角只有图标的功能按钮相同", pill.preferredSize, button.preferredSize)
            assertEquals("最小大小也不缩", pill.preferredSize, button.minimumSize)
            assertEquals("最大大小也不撑", pill.preferredSize, button.maximumSize)
        }
    }

    @Test
    fun `压缩按钮只有图标、紧跟在用量后面，终端运行时可点、未运行时置灰，快满时铺品牌底色`() {
        SwingUtilities.invokeAndWait {
            val gauge = ContextGauge(AgentType.CODEX)
            val row = gauge.compactButton.parent.components.toList()
            assertEquals("按钮排在大字占比和用量之后", 2, row.indexOf(gauge.compactButton))
            assertEquals("图标按钮是方块，不被撑成长条", gauge.compactButton.preferredSize.height, gauge.compactButton.preferredSize.width)
            assertTrue("按钮上不写字", gauge.compactButton.text.isNullOrEmpty())
            assertEquals("读屏仍念出名字", ImuxBundle.message("session.info.compact"), gauge.compactButton.accessibleContext.accessibleName)
            assertEquals(ImuxBundle.message("session.info.compact.tip", "Codex"), gauge.compactButton.toolTipText)
            assertTrue(gauge.compactButton.toolTipText.contains("/compact"))
            assertFalse("取得数据之前应置灰", gauge.compactButton.isEnabled)

            gauge.display(header(fraction = 0.43, compactable = true))
            assertTrue("终端运行时应可点", gauge.compactButton.isEnabled)
            assertFalse("没快满时不铺品牌底色", gauge.compactButton.emphasized)

            gauge.display(header(fraction = 0.86, compactable = true))
            assertTrue("快满时铺品牌底色", gauge.compactButton.emphasized && gauge.compactButton.isEnabled)

            gauge.display(header(fraction = 0.86, compactable = false))
            assertFalse("终端未运行时置灰", gauge.compactButton.isEnabled)
            assertFalse("置灰时不铺品牌底色", gauge.compactButton.emphasized)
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
            assertFalse("发出去了就不提示", panel.compactStatus.isVisible)
            sent = false
            panel.gauge.compactButton.doClick()
            assertEquals("点普通按钮同样会发送", 2, calls)
            assertTrue(panel.compactStatus.isVisible)
            assertEquals(ImuxBundle.message("session.info.compact.failed"), panel.compactStatus.text)
            panel.display(header(compactable = false), emptyList())
            panel.gauge.requestCompact()
            assertEquals("置灰时不应发送", 2, calls)
        }
    }

    @Test
    fun `展开技能时一轮排版就把说明排对、不先挤成一行再弹开，别的技能不跟着重建`() {
        val long = "这一段技能说明故意写得很长，长到在弹窗的宽度里一定要折成好几行才放得下，" +
            "用来检查第一次排版时文字框有没有按真实宽度算高度，而不是先按一行摆、画出来以后再弹开。"
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            val scroll = SessionInfoScrollPane(sections)
            sections.display(listOf(InfoPage("技能", (1..8).map {
                InfoRow("skill-$it", "$it $long", location = "~/.claude/skills/skill-$it/SKILL.md", calls = InfoCalls(it))
            }, showCalls = true)))
            scroll.setSize(460, 600)
            // 每个用户看得见的换行文字框，高度都等于它按当前宽度该有的高度——否则画出来就是挤着的，下一刻才弹开。
            fun assertWrapped(moment: String) = sections.all(JBTextArea::class.java).filter { it.visibleInTree() }.forEach {
                assertTrue("$moment：「${it.text.take(12)}」有宽度", it.width > 0)
                assertEquals("$moment：「${it.text.take(12)}」一轮排版后高度就对", it.preferredSize.height, it.height)
            }
            scroll.layOutOnce()
            assertWrapped("刚打开")
            assertTrue("说明确实折成了多行，测试才有意义",
                sections.all(JBTextArea::class.java).first().height > sections.all(JBTextArea::class.java).first().getFontMetrics(sections.font).height * 2)

            val others = sections.all(JBTextArea::class.java).filter { !it.text.startsWith("3 ") }
            sections.all(javax.swing.JButton::class.java).single { it.text == "skill-3" }.doClick()
            scroll.layOutOnce()
            assertWrapped("展开后")
            assertTrue("展开后显示了路径", sections.all(JBTextArea::class.java).any { it.text == "~/.claude/skills/skill-3/SKILL.md" && it.visibleInTree() })
            val after = sections.all(JBTextArea::class.java).filter { !it.text.startsWith("3 ") && !it.text.contains("skill-3/") }
            assertEquals("别的技能的文字框还是原来那些，没被重建", others.size, after.size)
            others.zip(after).forEach { (a, b) -> assertSame(a, b) }
        }
    }

    @Test
    fun `技能每一项都是展开箭头在最前、名字和原名在第一行、说明在下面，能展开与不能展开的名字左对齐`() {
        SwingUtilities.invokeAndWait {
            val sections = SessionInfoSections(accent)
            sections.display(listOf(InfoPage("技能", listOf(
                InfoRow("huashu-design", "制作可交互的界面原型。", label = "界面设计", location = "~/.claude/skills/huashu-design/SKILL.md", calls = InfoCalls(3)),
                InfoRow("claude-api", "Reference for the Claude API.", location = "~/.claude/skills/claude-api/SKILL.md", calls = InfoCalls(0)),
                InfoRow("agent-browser", "操作网页并截图。", label = "浏览器操作", calls = InfoCalls(2)),
            ), showCalls = true)))
            sections.setSize(460, 600)
            fun layoutTree(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach(::layoutTree) }
            repeat(4) { layoutTree(sections) }
            fun x(c: Component) = SwingUtilities.convertPoint(c.parent, c.location, sections).x

            // 能展开的（有中文名、没中文名各一个）：第一行最前面是带箭头的按钮，按钮上写名字。
            val withLabel = sections.all(javax.swing.JButton::class.java).single { it.text == "界面设计" }
            val withoutLabel = sections.all(javax.swing.JButton::class.java).single { it.text == "claude-api" }
            for (button in listOf(withLabel, withoutLabel)) {
                assertNotNull("${button.text} 前面有箭头", button.icon)
                assertEquals("${button.text} 的按钮在这一行最前面", 0, button.parent.components.indexOf(button))
                assertEquals("${button.text} 悬停不变手型，与 MCP 服务行一致", java.awt.Cursor.DEFAULT_CURSOR, button.cursor.type)
            }
            assertEquals("两种能展开的项箭头在同一列", x(withLabel), x(withoutLabel))
            // 有中文名的，原名跟在名字后面、同一行。
            assertTrue(withLabel.parent.all(javax.swing.JLabel::class.java).any { it.text == "huashu-design" })
            // 不能展开的：名字和能展开那几项的名字左对齐（让开箭头的宽度）。
            val plain = sections.all(javax.swing.JLabel::class.java).single { it.text == "浏览器操作" }
            assertEquals("名字左对齐", x(withLabel) + withLabel.icon.iconWidth + withLabel.iconTextGap, x(plain) + plain.insets.left)
            assertTrue(plain.parent.all(javax.swing.JLabel::class.java).any { it.text == "agent-browser" })
            // 名字和原名之间的空隙一样宽。
            fun gap(name: javax.swing.JComponent, id: String) =
                x(name.parent.all(javax.swing.JLabel::class.java).single { it.text == id }) - (x(name) + name.width)
            assertEquals("名字和原名的空隙一致", gap(withLabel, "huashu-design"), gap(plain, "agent-browser"))
            // 说明都在第一行下面。
            for ((first, text) in listOf(withLabel to "制作可交互的界面原型。", plain to "操作网页并截图。")) {
                val line = first.parent.parent
                val rowPanel = line.parent
                val description = rowPanel.all(JBTextArea::class.java).first { it.text == text }
                assertTrue("$text 在第一行下面", rowPanel.components.indexOf(line) < rowPanel.components.indexOf(description))
            }
        }
    }

    @Test
    fun `只有调用历史时标明来源，取得目录后去掉标记`() {
        SwingUtilities.invokeAndWait {
            val used = ImuxBundle.message("session.info.used")
            val usage = SessionUsage(toolCalls = mapOf("mcp__idea__read_file" to 2, "bash" to 1))
            val services = listOf(InfoRow("idea"))
            for (agent in AgentType.entries) {
                val panel = SessionInfoPanel("标题", agent.displayName, agent, {}, {})
                fun marked() = panel.sections.all(javax.swing.JLabel::class.java)
                    .any { it.visibleInTree() && it.text.orEmpty().contains(used) }
                panel.display(header(), sessionInfoPages(agent, usage, null, services))
                assertTrue("$agent 服务行标明仅已调用", marked())
                panel.tabs.select(2)
                assertTrue("$agent 其他工具标明仅已调用", marked())
                assertEquals(1, panel.tabs.countOf(2))
                panel.search.text = "bash"
                assertTrue("$agent 筛选后仍有标记", marked())
                panel.search.text = ""
                val report = PiSessionReport(PiReportType.SESSION_START, "tab", "session", "/project",
                    activeTools = listOf("bash", "mcp__idea__read_file"))
                panel.display(header(), sessionInfoPages(agent, usage, report, services, mapOf("idea" to listOf("read_file"))))
                assertEquals("$agent 只有 Pi 能用上报的其他工具清单", agent != AgentType.PI, marked())
                panel.tabs.select(0)
                assertFalse("$agent 服务目录与历史内容相同也要去掉标记", marked())
            }
        }
    }

    @Test
    fun `刷新后立即切页或搜索不恢复旧列表的位置，同页刷新仍恢复`() {
        lateinit var panel: SessionInfoPanel
        lateinit var bar: javax.swing.JScrollBar
        val pages = listOf(InfoPage("MCP", rows("service", 30)), InfoPage("技能", rows("skill", 30)))
        fun refresh(branch: String) {
            bar.value = 360
            assertEquals(360, bar.value)
            panel.display(header(branch = branch), pages)
        }
        SwingUtilities.invokeAndWait {
            panel = SessionInfoPanel("标题", "Codex", AgentType.CODEX, {}, {})
            val scroll = panel.preferredFocus as SessionInfoScrollPane
            bar = scroll.verticalScrollBar
            panel.display(header(), pages)
            scroll.setSize(450, 300)
            scroll.layOutOnce()
            refresh("dev")
            panel.tabs.select(1)
            scroll.layOutOnce()
        }
        SwingUtilities.invokeAndWait {
            assertEquals("切页后停在新页顶部", 0, bar.value)
            refresh("test")
            panel.search.text = "skill"
        }
        SwingUtilities.invokeAndWait {
            assertEquals("搜索后停在结果顶部", 0, bar.value)
            refresh("release")
            bar.value = 0 // 模拟重排把同一列表推回顶部。
        }
        SwingUtilities.invokeAndWait { assertEquals("同页刷新恢复原位", 360, bar.value) }
    }

    @Test
    fun `读取结束不覆盖压缩失败，重试成功清除压缩提示`() {
        SwingUtilities.invokeAndWait {
            var sent = false
            val panel = SessionInfoPanel("标题", "Claude Code", AgentType.CLAUDE, {}, {}, { sent })
            fun visible(key: String) = panel.all(javax.swing.JLabel::class.java)
                .any { it.visibleInTree() && it.text == ImuxBundle.message(key) }
            val header = header(compactable = true)
            panel.display(header, emptyList())
            panel.reading()
            panel.gauge.compactButton.doClick()
            assertTrue(visible("session.info.compact.failed"))
            panel.display(header, emptyList())
            assertTrue("快照没变也要保留失败提示", visible("session.info.compact.failed"))
            panel.reading()
            panel.display(header.copy(branch = "dev"), emptyList())
            panel.readFailed()
            assertTrue(visible("session.info.compact.failed"))
            assertTrue(visible("session.info.readFailed"))
            sent = true
            panel.gauge.compactButton.doClick()
            assertFalse(visible("session.info.compact.failed"))
            assertTrue(visible("session.info.readFailed"))
        }
    }

    @Test
    fun `还没读到清单的分段不写数量，读到空清单写 0`() {
        SwingUtilities.invokeAndWait {
            val panel = SessionInfoPanel("标题", "Pi · imux", AgentType.PI, {}, {})
            panel.display(header(), listOf(
                InfoPage("MCP", emptyList()),
                InfoPage("技能", emptyList(), reported = false, emptyKey = "session.info.skillsUnknown"),
            ))
            assertEquals("已确认的空清单写 0", 0, panel.tabs.countOf(0))
            assertNull("尚未上报的不写数字", panel.tabs.countOf(1))
        }
    }
}
