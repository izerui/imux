package com.github.izerui.imux.clarification

import com.github.izerui.imux.icons.BrandDefaultButton
import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.PluginLanguage
import com.intellij.ide.ui.laf.darcula.DarculaLaf
import com.intellij.mock.MockApplication
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.IconManager
import com.intellij.ui.icons.CoreIconManager
import com.intellij.util.ui.JBUI
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.FlowLayout
import java.awt.Rectangle
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.AbstractButton
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRootPane
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.LookAndFeel
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.text.JTextComponent

/**
 * 以实际渲染验收先聊再做窗口：在 Darcula 下构建 [ClarificationView]，配上按 [buttonBar] 画出的按钮栏，
 * 写出 build/ui-preview/ 下的 PNG，并检查文字没有被横向截断、内容在滚动面板里、
 * 640×520 下题目与全部选项不用滚动就能看到；同时用重建计数验收"不反复渲染"。
 */
class ClarificationViewPreviewTest {
    companion object {
        // 类级规则同时覆盖 BeforeClass、测试实例创建、测试正文和 AfterClass，避免布局锁与 HTML 文档锁交叉等待。
        @JvmField
        @ClassRule
        val onEdt = TestRule { base, _ ->
            object : Statement() {
                override fun evaluate() {
                    if (SwingUtilities.isEventDispatchThread()) {
                        base.evaluate()
                    } else {
                        var result: Result<Unit>? = null
                        SwingUtilities.invokeAndWait { result = runCatching { base.evaluate() } }
                        result!!.getOrThrow()
                    }
                }
            }
        }

        private val outDir = File("build/ui-preview")
        private val zh = ViewMessages { key, params -> ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, key, *params) }
        private val appDisposable = Disposer.newDisposable("ClarificationViewPreviewTest")
        private var originalLaf: LookAndFeel? = null
        private var activatedIcons = false

        @JvmStatic
        @BeforeClass
        fun installLaf() {
            assertTrue("预览初始化必须在 EDT", SwingUtilities.isEventDispatchThread())
            originalLaf = UIManager.getLookAndFeel()
            UIManager.setLookAndFeel(DarculaLaf())
            // 没有激活图标管理器时 AllIcons 全是占位的空图标；激活后预览里能看到真实的官方图标
            activatedIcons = runCatching { IconManager.activate(CoreIconManager()) }.isSuccess
            // UI DSL 与 Darcula 构造组件时要用到的最少服务，测试结束随 appDisposable 一并撤掉
            val app = MockApplication(appDisposable)
            ApplicationManager.setApplication(app, appDisposable)
            app.registerService(com.intellij.ui.ExperimentalUI::class.java, object : com.intellij.ui.ExperimentalUI() {
                override fun saveCurrentValueAndReapplyDefaultLaf() = Unit
            })
            app.registerService(
                com.intellij.openapi.client.ClientSessionsManager::class.java,
                com.intellij.openapi.client.ClientSessionsManager<com.intellij.openapi.client.ClientSession>(kotlinx.coroutines.GlobalScope),
            )
            outDir.mkdirs()
        }

        @JvmStatic
        @AfterClass
        fun uninstall() {
            assertTrue("预览清理必须在 EDT", SwingUtilities.isEventDispatchThread())
            Disposer.dispose(appDisposable)
            if (activatedIcons) IconManager.deactivate()
            originalLaf?.let { UIManager.setLookAndFeel(it) }
        }
    }

    /** 草稿存在这里（对话框里是存在流程上）；记下按钮栏需要刷新的次数。 */
    private class FakeCallbacks(private val preset: (BatchDrafts) -> Unit = {}) : ClarificationViewCallbacks {
        val drafts = mutableMapOf<List<Question>, BatchDrafts>()
        var pageChanges = 0
        var editedResult: String? = null

        override fun resultEdited(text: String) { editedResult = text }

        override fun draftsFor(batch: List<Question>): BatchDrafts = drafts.getOrPut(batch) { BatchDrafts(batch).also(preset) }

        override fun askingPageChanged() {
            pageChanges++
        }

        var agentChanges = 0

        override fun chatAgentChanged() {
            agentChanges++
        }

        override fun showAgentOutput(raw: String) = Unit
    }

    // ---- 夹具 ----

    private val requirement =
        "给终端增加断线重连：网络抖动或远程主机重启后，会话标签页能自动恢复连接，用户不用手动关掉再开一个新标签页，" +
            "也不会丢掉正在看的输出。"

    private fun confirmedAnswer(text: String) = AnswerRecord(Question("c", "H", "Q", false, emptyList()), Answer.OwnWords(text), text)

    private val record =
        ClarificationRecord(
            requirement,
            listOf(confirmedAnswer("断线后自动重连 3 次，间隔逐次加倍"), confirmedAnswer("多个标签页同时断线时逐个重连，不并发")),
        )

    private val longQuestion =
        Question(
            "d3", "失败提示",
            "重连 3 次都失败后，怎么告诉用户？如果用户此时正在别的标签页里工作，是否需要打断他（例如弹出通知），" +
                "还是等他切回这个标签页时再看到失败状态？",
            false,
            listOf(
                ChoiceOption("a", "显示错误并提供重试", "失败时在标签页里显示错误原因，并给出「重试」按钮", true),
                ChoiceOption("b", "只显示断开状态", "标签页标题显示断开，不提供重试入口，用户自己重新打开", false),
                ChoiceOption("c", "弹出 IDE 通知", "失败时弹出 IDE 通知，点击通知跳到这个标签页并显示重试", false),
            ),
            "失败时只在标签页标题上显示断开状态",
        )

    private val methodQuestion =
        Question(
            "d4", "重连方式", "断线后用什么方式重新连接？", false,
            listOf(
                ChoiceOption("a", "沿用 SSH 配置", "直接用标签页原来的 SSH 配置重连，不再询问", true),
                ChoiceOption("b", "每次询问", "每次重连前弹框确认目标主机与凭据", false),
            ),
            "沿用现有的 SSH 配置直接重连",
        )

    private val scopeQuestion =
        Question(
            "d5", "恢复范围", "重连成功后要恢复哪些内容？可以多选。", true,
            listOf(
                ChoiceOption("a", "工作目录", "重连后回到断线前的工作目录", true),
                ChoiceOption("b", "环境变量", "重新导出断线前会话里设置的环境变量", false),
                ChoiceOption("c", "最近输出", "保留断线前的输出，接在后面继续显示", false),
                ChoiceOption("d", "正在运行的命令", "断线前正在运行的命令在重连后重新执行", false),
            ),
            "只恢复连接，不恢复输出与工作目录",
        )

    private val batch = listOf(longQuestion, methodQuestion, scopeQuestion)
    private val openQuestion =
        Question(
            "open1", "实际体验", "最近一次等待让你困扰时，发生了什么？",
            false, emptyList(), "暂不推断你的经历", QuestionKind.OPEN,
            "我目前猜测，困扰可能来自等待中的不确定性，而不只是耗时。这个理解也可能不符合你的实际体验。",
        )

    private val resultText =
        """
        |给终端增加断线重连。
        |
        |1. 断线后自动重连 3 次，间隔逐次加倍；多个标签页同时断线时逐个重连，不并发。
        |2. 重连沿用标签页原来的 SSH 配置，不再询问。
        |3. 3 次都失败时在标签页里显示错误原因，并给出「重试」按钮。
        |4. 重连成功后回到断线前的工作目录，并保留断线前的输出。
        """.trimMargin()

    // ---- 渲染 ----

    private fun barFor(view: ClarificationView, state: ClarificationState): JPanel {
        val bar = buttonBar(state, view.askingPage())
        fun buttons(list: List<BarButton>) =
            JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(8), 0)).apply {
                isOpaque = false
                // 与真实窗口一样用品牌色默认按钮；发送写明交给会话里的 Claude Code
                list.forEach { b ->
                    val text =
                        if (b == BarButton.SEND) ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, "clarify.result.send.to", "Claude Code")
                        else ImuxBundle.message(PluginLanguage.SIMPLIFIED_CHINESE, b.labelKey)
                    val action = object : javax.swing.AbstractAction(text) { override fun actionPerformed(e: ActionEvent) = Unit }
                    add(BrandDefaultButton(action) { com.github.izerui.imux.model.AgentType.CLAUDE }.apply { name = b.name })
                }
            }
        // 与 DialogWrapper 的按钮栏一样，留白属于按钮栏自己
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(12, 16)
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                add(keyHintPanel().also { fillKeyHints(it, view.keyHints()) }, BorderLayout.WEST)
                add(buttons(bar.left), BorderLayout.EAST)
            }, BorderLayout.WEST)
            add(buttons(bar.right), BorderLayout.EAST)
        }
    }

    /** 视图 + 按钮栏组成整个窗口内容，按给定尺寸布局；返回根面板。 */
    private fun window(view: ClarificationView, state: ClarificationState, width: Int, height: Int): JRootPane {
        val bar = barFor(view, state)
        // 与真实窗口一致：内容区直接贴着窗口边缘放，不额外加边框——内边距必须来自视图自己
        val content =
            JPanel(BorderLayout()).apply {
                add(view.header, BorderLayout.NORTH)
                add(view.root, BorderLayout.CENTER)
                add(bar, BorderLayout.SOUTH)
            }
        val root = JRootPane().apply { contentPane = content }
        val default = buttonBar(state, view.askingPage()).default
        root.defaultButton = default?.let { d -> allOf<JButton>(bar).first { it.name == d.name } }
        root.setSize(width, height)
        // 自动换行的文字的首选高度取决于上一次布局给的宽度，布局几遍才稳定；没有窗口 peer 时逐层 doLayout
        repeat(4) {
            invalidateTree(root)
            layoutTree(root)
        }
        return root
    }

    private fun layoutTree(c: Component) {
        if (c is Container) {
            c.doLayout()
            c.components.forEach(::layoutTree)
        }
    }

    private fun invalidateTree(c: Component) {
        c.invalidate()
        if (c is Container) c.components.forEach(::invalidateTree)
    }

    private fun png(root: JRootPane, name: String): File {
        // 文档和商店配图复用这些预览；按双倍像素绘制，组件布局仍保持原尺寸。
        val image = BufferedImage(root.width * 2, root.height * 2, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.scale(2.0, 2.0)
        g.color = root.contentPane.background
        g.fillRect(0, 0, root.width, root.height)
        root.printAll(g)
        g.dispose()
        val file = File(outDir, "$name.png")
        ImageIO.write(image, "png", file)
        return file
    }

    private fun tree(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::tree) ?: emptyList())

    private inline fun <reified T : Component> allOf(c: Component): List<T> = tree(c).filterIsInstance<T>()

    private fun showing(c: Component, root: Component): Boolean {
        var x: Component? = c
        while (x != null && x !== root) {
            if (!x.isVisible) return false
            x = x.parent
        }
        return true
    }

    /**
     * 文字组件不得被横向截断：每个可见的标签、按钮、文本组件都落在滚动视口的可见宽度内，
     * 不换行的标签与按钮拿到的宽度不小于首选宽度（进度行、左栏题目项按设计省略显示，除外）。
     */
    private fun assertNoHorizontalClipping(view: ClarificationView, root: JRootPane, name: String) {
        val viewport = view.component.viewport
        val visibleWidth = viewport.width
        assertTrue("$name：视口有宽度", visibleWidth > 0)
        val texts = allOf<JComponent>(viewport.view).filter { (it is JLabel || it is AbstractButton || it is JTextComponent) && showing(it, root) }
        assertTrue("$name：有文字组件", texts.isNotEmpty())
        for (c in texts) {
            val r: Rectangle = SwingUtilities.convertRectangle(c.parent, c.bounds, viewport.view)
            val label = (c as? JLabel)?.text ?: (c as? AbstractButton)?.text ?: c.javaClass.simpleName
            assertTrue("$name：「$label」左边越界 x=${r.x}", r.x >= 0)
            assertTrue("$name：「$label」右边超出视口 ${r.x + r.width} > $visibleWidth", r.x + r.width <= visibleWidth)
            val ellipsized = c.javaClass.simpleName in setOf("EllipsisLabel", "NavLabel")
            if ((c is JLabel || c is AbstractButton) && !ellipsized) {
                assertTrue("$name：「$label」被截断 ${c.width} < ${c.preferredSize.width}", c.width >= c.preferredSize.width)
            }
        }
        for (b in allOf<JButton>(root.contentPane).filter { showing(it, root) && !SwingUtilities.isDescendingFrom(it, viewport) }) {
            val r = SwingUtilities.convertRectangle(b.parent, b.bounds, root)
            assertTrue("$name：按钮「${b.text}」超出窗口", r.x >= 0 && r.x + r.width <= root.width)
            assertTrue("$name：按钮「${b.text}」被截断", b.width >= b.preferredSize.width)
            assertTrue("$name：按钮栏在窗口内可见", r.y + r.height <= root.height)
        }
    }

    /** 题目、全部选项与"其他"都在视口里，不用滚动。 */
    private fun assertQuestionFits(view: ClarificationView, name: String) {
        val viewport = view.component.viewport
        val w = view.options!!
        for (c in w.buttons + w.otherButton + w.otherField) {
            val r = SwingUtilities.convertRectangle(c.parent, c.bounds, viewport)
            assertTrue("$name：「${(c as? AbstractButton)?.text ?: "其他输入框"}」在视口内 y=${r.y + r.height} > ${viewport.height}", r.y >= 0 && r.y + r.height <= viewport.height)
        }
        assertTrue("$name：内容不需要竖向滚动", view.component.viewport.view.preferredSize.height <= viewport.height)
    }

    /**
     * 内容与窗口左右边缘之间留出内边距：每个可见的文字、按钮、输入框、标签条、分隔线（窗口坐标）
     * 离左右边缘都不少于 [CONTENT_PADDING_H]。多行输入框按它所在的滚动面板算，标签条内部的标签不单独算。
     */
    private fun assertEdgePadding(view: ClarificationView, root: JRootPane, name: String) {
        val pad = JBUI.scale(CONTENT_PADDING_H)
        val inner = tree(view.component.viewport.view).filter { c ->
            c !== view.component.viewport.view &&
                (c is JScrollPane || c is javax.swing.JTabbedPane)
        }
        val checked =
            tree(view.component.viewport.view).filter { c ->
                showing(c, root) && c.width > 0 &&
                    (c is JLabel || c is AbstractButton || c is JTextComponent || c is javax.swing.JTabbedPane || c is javax.swing.JSeparator || c is JScrollPane) &&
                    inner.none { it !== c && SwingUtilities.isDescendingFrom(c, it) }
            }
        assertTrue("$name：有要检查的组件", checked.isNotEmpty())
        for (c in checked) {
            val r = SwingUtilities.convertRectangle(c.parent, c.bounds, root)
            val label = (c as? JLabel)?.text ?: (c as? AbstractButton)?.text ?: c.javaClass.simpleName
            assertTrue("$name：「$label」离左边缘 ${r.x} < $pad", r.x >= pad)
            assertTrue("$name：「$label」离右边缘 ${root.width - (r.x + r.width)} < $pad", r.x + r.width <= root.width - pad)
        }
    }

    private fun check(
        name: String,
        state: ClarificationState,
        record: ClarificationRecord,
        width: Int,
        height: Int,
        drafts: (BatchDrafts) -> Unit = {},
        prepare: (ClarificationView) -> Unit = {},
    ): ClarificationView {
        val view = ClarificationView(FakeCallbacks(drafts), zh)
        view.render(state, record, "")
        prepare(view)
        val root = window(view, state, width, height)
        val file = png(root, name)
        assertTrue("$name 已写出", file.length() > 0)
        assertTrue("$name：内容区在 JScrollPane 里", view.component is JScrollPane)
        assertNoHorizontalClipping(view, root, name)
        assertEdgePadding(view, root, name)
        return view
    }

    // ---- 渲染验收 ----

    @Test
    fun `输入页在两种尺寸下渲染且输入框填满剩余高度`() {
        for ((w, h) in listOf(640 to 520, 460 to 380)) {
            val view = check("input-${w}x$h", ClarificationState.Input, ClarificationRecord(""), w, h)
            val area = allOf<javax.swing.JTextArea>(view.component).single()
            val viewport = view.component.viewport
            val areaPane = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, area)!!
            assertTrue("${w}x$h：输入框高度 ${areaPane.height} 应超过视口 ${viewport.height} 的一半", areaPane.height * 2 > viewport.height)
        }
    }

    @Test
    fun `想下一步时显示进度与秒数，左栏列出你答过的两条`() {
        val state = ClarificationState.Investigating("读取 src/main/kotlin/com/github/izerui/imux/terminal/TerminalSessionReconnector.kt", System.currentTimeMillis() - 42_000, run = 3)
        val view = check("investigating-640x520", state, record, 640, 520)
        val texts = allOf<javax.swing.JEditorPane>(view.root).filter { showing(it, view.root) }.map { it.document.getText(0, it.document.length) }
        assertTrue("左栏有第一条", texts.any { it.contains("断线后自动重连 3 次") })
        assertTrue("左栏有第二条", texts.any { it.contains("多个标签页同时断线时逐个重连") })
        assertTrue("左栏标题是已经定下，带条数", allOf<JLabel>(view.root).any { it.text == "已经定下 · 2" })
        assertTrue("这一批写明正在准备下一批", texts.any { it.contains("正在准备下一批问题") })
        assertTrue("显示已用秒数", texts.any { it.contains("42") })
    }

    @Test
    fun `只有一题时左栏只列这一题、没有我的回答，题目与选项不用滚动`() {
        val view = check("asking-single-640x520", ClarificationState.Asking(listOf(methodQuestion)), record, 640, 520)
        assertEquals("左栏只有这一题", 1, view.navItems!!.size)
        assertTrue("这一题在左栏可见", showing(view.navItems!![0], view.root))
        assertFalse("没有我的回答这一项", view.navItems!!.any { it.titleLabel.text == "我的回答" })
        assertEquals("主按钮是好接着聊", AskingPage.SINGLE, view.askingPage())
        assertQuestionFits(view, "asking-single-640x520")
    }

    @Test
    fun `待整理材料显示来源提示且编辑前主操作为整理任务`() {
        val state = ClarificationState.Result(
            "原始目标：增加用户来源查询\n\nAgent 看法：可能需要通知。\n用户回答：先只做查询。",
            ContentOrigin.NOTES,
        )
        for ((width, height) in listOf(640 to 520, 460 to 400)) {
            val view = check("notes-${width}x$height", state, record, width, height)
            assertTrue("$width：标题明确不是最终任务", allOf<JLabel>(view.component).any { it.text == "待整理的讨论记录（可修改）" })
            val hints = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length) }
            assertTrue("$width：解释整理或编辑后发送", hints.any { it.contains("尚未形成最终任务") })
            val bar = buttonBar(state, null)
            assertEquals("$width：主操作为整理", BarButton.REFINE, bar.default)
            assertFalse("$width：不显示发送", BarButton.SEND in bar.left + bar.right)
        }
    }

    @Test
    fun `材料差异无法计算时显示提示并保留编辑内容`() {
        val state = ClarificationState.Result(
            "用户修订的任务内容", ContentOrigin.NOTES, "原始材料", comparisonFailed = true,
        )
        val view = check("notes-comparison-failed-460x400", state, record, 460, 400)
        val texts = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length) }
        assertTrue("解释比较失败", texts.any { it.contains("这次修改过于复杂") })
        assertEquals("用户修改未丢失", "用户修订的任务内容", view.resultText())
    }
    @Test
    fun `开放题在常规与窄窗口显示看法和多行输入而不出现其他选项`() {
        for ((w, h) in listOf(640 to 520, 460 to 400)) {
            val view = check("asking-open-${w}x$h", ClarificationState.Asking(listOf(openQuestion)), record, w, h)
            assertEquals("$w：没有选择按钮组", null, view.options)
            assertTrue("$w：没有其他单选按钮", allOf<javax.swing.JToggleButton>(view.component).isEmpty())
            val area = allOf<javax.swing.JTextArea>(view.component).single()
            assertEquals("$w：输入框有问题作为无障碍名称", openQuestion.text, area.accessibleContext.accessibleName)
            assertTrue("$w：输入框可写多行", area.rows >= 4)
            val texts = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length) }
            assertTrue("$w：显示对话者看法", texts.any { it.contains(openQuestion.context) })
            assertTrue("$w：显示完整问题", texts.any { it.contains(openQuestion.text) })
            area.text = "上周等待构建时。\n我其实不确定它是否还在运行。"
            assertEquals("$w：直接记录原话", Answer.OwnWords(area.text), view.answers()[openQuestion.id])
        }
    }

    @Test
    fun `开放单选多选混合批次切换保留草稿并正确汇总`() {
        val mixed = listOf(openQuestion, methodQuestion, scopeQuestion)
        val state = ClarificationState.Asking(mixed)
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(state, record, "")
        assertFalse("开始时未答", view.navItems!![0].answered)
        val text = "我不认同。\n问题是打断正在做的事。"
        allOf<javax.swing.JTextArea>(view.component).single().text = text
        assertTrue("开放题标为已答", view.navItems!![0].answered)
        view.selectTab(1)
        view.options!!.buttons[0].isSelected = true
        view.selectTab(2)
        view.options!!.buttons[0].isSelected = true
        view.options!!.buttons[2].isSelected = true
        view.selectTab(0)
        assertEquals("切回后开放回答不丢失", text, allOf<javax.swing.JTextArea>(view.component).single().text)
        assertEquals("开放回答", Answer.OwnWords(text), view.answers()[openQuestion.id])
        assertEquals("单选回答", Answer.Picked(listOf("a")), view.answers()[methodQuestion.id])
        assertEquals("多选回答", Answer.Picked(listOf("a", "c")), view.answers()[scopeQuestion.id])
        view.selectTab(3)
        val root = window(view, state, 640, 520)
        png(root, "asking-mixed-review-640x520")
        assertNoHorizontalClipping(view, root, "mixed-review")
        val review = allOf<javax.swing.JEditorPane>(view.component).joinToString("\n") { it.document.getText(0, it.document.length) }
        assertTrue("汇总显示开放回答", review.contains("我不认同。") && review.contains("问题是打断正在做的事。"))
        assertFalse("开放回答不是其他", review.contains("其他：我不认同"))
        view.selectTab(0)
        allOf<javax.swing.JTextArea>(view.component).single().text = " \n "
        assertFalse("清空后不再是已填回答", view.answers().containsKey(openQuestion.id))
        assertFalse("清空后题目项恢复未答", view.navItems!![0].answered)
        assertEquals("未答的预览写默认", "默认", view.navItems!![0].answerLabel.text)
    }

    @Test
    fun `开放输入沿用左右编辑键且回车换行不提交`() {
        val state = ClarificationState.Asking(listOf(openQuestion, methodQuestion))
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(state, record, "")
        val area = allOf<javax.swing.JTextArea>(view.component).single()
        area.text = "一个例子"
        val root = window(view, state, 640, 520)
        var submissions = 0
        root.defaultButton.addActionListener { submissions++ }
        // 离屏组件没有真实焦点，Darcula 的光标几何位置不可靠；验证优先于祖先切题键的原生编辑绑定。
        val focused = area.getInputMap(JComponent.WHEN_FOCUSED)
        assertEquals("左键是文本编辑", javax.swing.text.DefaultEditorKit.backwardAction, focused.get(KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, 0)))
        assertEquals("右键是文本编辑", javax.swing.text.DefaultEditorKit.forwardAction, focused.get(KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, 0)))
        area.caretPosition = area.document.length
        fire(area, JComponent.WHEN_FOCUSED, KeyEvent.VK_ENTER)
        assertEquals("回车输入换行", "一个例子\n", area.text)
        assertEquals("不触发提交", 0, submissions)
    }

    @Test
    fun `三题一批的长问题在两种尺寸下换行且不截断`() {
        // 第二题已经答过，左栏这一项染色并写出答了什么
        val drafts: (BatchDrafts) -> Unit = { it.draftOf(methodQuestion).picked += "a" }
        val big = check("asking-batch-640x520", ClarificationState.Asking(batch), record, 640, 520, drafts = drafts)
        val items = big.navItems!!
        assertEquals("左栏：三题加我的回答", 4, items.size)
        assertTrue("左栏在 640 宽时显示", items.all { showing(it, big.root) })
        assertFalse("第一题没答", items[0].answered)
        assertTrue("第二题答过", items[1].answered)
        assertEquals("第二题写出答了什么", "沿用 SSH 配置", items[1].answerLabel.text)
        assertEquals("tooltip 是完整标签与问句", "失败提示 — " + longQuestion.text, items[0].toolTipText)
        assertQuestionFits(big, "asking-batch-640x520")
        check("asking-batch-460x400", ClarificationState.Asking(batch), record, 460, 400, drafts = drafts)
    }

    @Test
    fun `多选题渲染为复选框且其他是额外一项，按打开时的默认尺寸不用滚动`() {
        val prepare: (ClarificationView) -> Unit = { v ->
            v.selectTab(2)
            v.options!!.buttons[0].isSelected = true
            v.options!!.buttons[2].isSelected = true
            v.options!!.otherField.text = "终端标题也恢复"
        }
        // 选项卡片按原型的留白，五项的多选题在 640×520 的最小窗口里要滚动；窗口打开时按内容定高（520～720），以这个尺寸验收
        val state = ClarificationState.Asking(batch)
        val width = JBUI.scale(ClarificationDialog.INITIAL_WIDTH)
        val probe = ClarificationView(FakeCallbacks(), zh).also { it.render(state, record, ""); prepare(it) }
        val rest = barFor(probe, state).preferredSize.height + probe.header.preferredSize.height
        val height = initialHeight(probe.preferredContentHeight(width), rest)
        val view = check("asking-multi-default-${width}x$height", state, record, width, height, prepare = prepare)
        val w = view.options!!
        assertTrue("多选题用复选框", w.buttons.all { it is javax.swing.JCheckBox })
        assertTrue("其他也是复选框", w.otherButton is javax.swing.JCheckBox)
        assertEquals(Answer.Picked(listOf("a", "c"), "终端标题也恢复"), view.answers()["d5"])
        assertQuestionFits(view, "asking-multi-default")
        // 最小窗口里不截断，只是要滚动
        check("asking-multi-640x520", state, record, 640, 520, prepare = prepare)
    }

    @Test
    fun `我的回答页逐题列出回答，没答的写明默认处理`() {
        val view =
            check(
                "asking-review-640x520", ClarificationState.Asking(batch), record, 640, 520,
                drafts = { d ->
                    d.draftOf(longQuestion).picked += "a"
                    d.draftOf(scopeQuestion).picked += listOf("a", "c")
                },
            ) { v -> v.selectTab(3) }
        assertEquals(AskingPage.REVIEW, view.askingPage())
        val texts = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length) }
        assertTrue("列出第一题的回答", texts.any { it.contains("显示错误并提供重试") })
        assertTrue("没答的第二题写明默认处理", texts.any { it.contains("沿用现有的 SSH 配置直接重连") })
        assertTrue("多选的回答都列出", texts.any { it.contains("工作目录") && it.contains("最近输出") })
    }

    @Test
    fun `结果页在两种尺寸下渲染且编辑框填满剩余高度`() {
        for ((w, h) in listOf(640 to 520, 460 to 380)) {
            val view = check("result-${w}x$h", ClarificationState.Result(resultText), record, w, h)
            assertEquals(resultText, view.resultText())
            val areaPane = SwingUtilities.getAncestorOfClass(JScrollPane::class.java, allOf<javax.swing.JTextArea>(view.component).single())!!
            assertTrue("${w}x$h：编辑框占视口大半", areaPane.height * 2 > view.component.viewport.height)
        }
    }

    @Test
    fun `失败页渲染`() {
        check(
            "failed-640x520",
            ClarificationState.Failed(FailureReason.AGENT_ERROR, "claude 进程以退出码 1 结束：Error: connect ECONNREFUSED 127.0.0.1:443，请检查网络或代理设置后重试", "{\"raw\":true}"),
            record,
            640,
            520,
        )
    }

    // ---- 不反复渲染 ----

    @Test
    fun `仅启用 Codex 时没有切换也返回 Codex`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        val enabled = listOf(com.github.izerui.imux.model.AgentType.CODEX)
        view.setAgentTypes(enabled, defaultAgentSelection(enabled, com.github.izerui.imux.model.AgentType.CLAUDE))
        view.render(ClarificationState.Input, record, "")
        assertEquals("只有一个可选时不显示切换", null, view.agentSegment)
        assertEquals(com.github.izerui.imux.model.AgentType.CODEX, view.selectedAgentType())
    }

    @Test
    fun `编辑结果立即通知流程且不等待发送`() {
        val callbacks = FakeCallbacks()
        val view = ClarificationView(callbacks, zh)
        view.render(ClarificationState.Result("使用 MySQL"), record, "")
        val editor = allOf<javax.swing.JTextArea>(view.component).single { it.isEditable }
        editor.text = "使用 PostgreSQL"
        assertEquals("使用 PostgreSQL", callbacks.editedResult)
        assertEquals("使用 PostgreSQL", view.resultText())
    }

    @Test
    fun `一百次进度更新不重建中间区域也不重建头部`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Investigating(null, 1_000L, run = 7), record, "")
        val centers = view.centerRebuilds
        val headers = view.headerRebuilds
        val label = allOf<JLabel>(view.component).single { it.javaClass.simpleName == "EllipsisLabel" && it.text == "正在思考…" }
        repeat(100) { i -> view.render(ClarificationState.Investigating("读取 File$i.kt", 1_000L, run = 7), record, "") }
        assertEquals("中间区域没有重建", centers, view.centerRebuilds)
        assertEquals("头部没有重建", headers, view.headerRebuilds)
        assertTrue("进度就地更新：${label.text}", label.text.contains("File99.kt"))
        view.tick(1_000L + 65_000)
        val elapsed = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length) }
        assertTrue("已用秒数就地更新", elapsed.any { it.contains("65") })
    }

    @Test
    fun `回复进度独立显示且耗时不预测后续问题或完成时间`() {
        val startedAt = System.currentTimeMillis() - 174_000L
        val state = ClarificationState.Investigating("正在回复…", startedAt, run = 7)
        val view = check("responding-640x520", state, record, 640, 520)
        val label = allOf<JLabel>(view.component).single { it.javaClass.simpleName == "EllipsisLabel" && it.text == "正在回复…" }
        assertEquals("不叠加思考前缀", "正在回复…", label.text)
        view.tick(startedAt + 174_000L)
        val texts = allOf<javax.swing.JEditorPane>(view.component).map { it.document.getText(0, it.document.length).trim() }
        assertTrue("仅显示实际耗时", texts.contains("已用 174 秒"))
        assertFalse("不承诺下一批问题", texts.any { it.contains("下一批") })
        assertFalse("不宣称通常两分钟", texts.any { it.contains("2 分钟") })
    }

    @Test
    fun `换标签只重建题目区域一次，切回来恢复原来的选择与其他文字`() {
        val callbacks = FakeCallbacks()
        val view = ClarificationView(callbacks, zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val centers = view.centerRebuilds
        view.options!!.buttons[1].isSelected = true
        val before = view.questionRebuilds

        view.selectTab(1)
        assertEquals("换到第二题只重建题目区域一次", before + 1, view.questionRebuilds)
        assertEquals("中间区域没有重建", centers, view.centerRebuilds)
        assertEquals("按钮栏收到一次换页通知", 1, callbacks.pageChanges)
        view.options!!.otherField.text = "先问用户再重连"

        view.selectTab(0)
        assertTrue("第一题原来的选择恢复", view.options!!.buttons[1].isSelected)
        view.selectTab(1)
        assertEquals("第二题的其他文字恢复", "先问用户再重连", view.options!!.otherField.text)
        assertTrue("第二题的其他仍是选中的", view.options!!.otherButton.isSelected)
        assertEquals(Answer.OwnWords("先问用户再重连"), view.answers()["d4"])
        assertEquals(Answer.Picked(listOf("b")), view.answers()["d3"])
    }

    @Test
    fun `目标不变时头部不重建，多答了一条也不重建`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val headers = view.headerRebuilds
        view.render(ClarificationState.Investigating(null, 5L, run = 9), record, "")
        assertEquals("目标不变：头部不重建", headers, view.headerRebuilds)
        val more = record.copy(history = record.history + confirmedAnswer("失败时显示错误并提供重试"))
        view.render(ClarificationState.Investigating(null, 5L, run = 9), more, "")
        assertEquals("多答了一条：头部不重建（回答在左栏）", headers, view.headerRebuilds)
    }

    @Test
    fun `同一批问题再次通知不重建提问页`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val centers = view.centerRebuilds
        val questions = view.questionRebuilds
        repeat(10) { view.render(ClarificationState.Asking(batch), record, "") }
        assertEquals(centers, view.centerRebuilds)
        assertEquals(questions, view.questionRebuilds)
    }

    // ---- 键盘 ----

    private fun fire(target: JComponent, condition: Int, key: Int) {
        val name = target.getInputMap(condition).get(KeyStroke.getKeyStroke(key, 0))
        assertNotNull("${KeyEvent.getKeyText(key)} 有绑定", name)
        target.actionMap.get(name)!!.actionPerformed(ActionEvent(target, ActionEvent.ACTION_PERFORMED, ""))
    }

    @Test
    fun `数字键选择选项，最后一个数字是其他`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        fire(view.component, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_2)
        assertTrue("2 选中第二个选项", view.options!!.buttons[1].isSelected)
        fire(view.component, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_4)
        assertTrue("4（选项数 + 1）选中其他", view.options!!.otherButton.isSelected)
        assertFalse("单选：选了其他后第二个选项取消", view.options!!.buttons[1].isSelected)

        view.selectTab(2)
        fire(view.component, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_1)
        fire(view.component, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_3)
        fire(view.component, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_1)
        assertFalse("多选：再按 1 取消勾选", view.options!!.buttons[0].isSelected)
        assertTrue("多选：3 保持勾选", view.options!!.buttons[2].isSelected)
    }

    @Test
    fun `选项上的左右键换题，单选题回车选中焦点所在的选项`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val second = view.options!!.buttons[1]
        fire(second, JComponent.WHEN_FOCUSED, KeyEvent.VK_ENTER)
        assertTrue("回车选中焦点所在的选项", second.isSelected)
        fire(second, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_RIGHT)
        assertEquals("→ 到第二题", 1, view.currentTab())
        fire(view.options!!.buttons[0], JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_LEFT)
        assertEquals("← 回到第一题", 0, view.currentTab())
        assertTrue("回来后选择还在", view.options!!.buttons[1].isSelected)
    }

    // ---- 品牌头与左栏 ----

    private fun clickNavAnswer(item: NavItem) {
        item.setSize(JBUI.size(190, 36))
        item.doLayout()
        item.addNotify()
        try {
            val answer = item.answerLabel
            assertTrue("答案文字已有轻量 peer", answer.isLightweight)
            assertFalse("悬浮提示使答案文字自身接收鼠标事件", answer.toolTipText.isNullOrBlank())
            // 事件交给实际被点击的文字，不能直接发给外层题目项，否则会绕过这次缺陷。
            answer.dispatchEvent(MouseEvent(answer, MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 2, 2, 1, false, MouseEvent.BUTTON1))
        } finally {
            item.removeNotify()
        }
    }

    @Test
    fun `点击左栏默认答案文字切到对应问题`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        assertEquals("起初在第一题", 0, view.currentTab())
        val second = view.navItems!![1]
        assertEquals("第二题尚未回答", "默认", second.answerLabel.text)

        clickNavAnswer(second)

        assertEquals("点击默认答案切到第二题", 1, view.currentTab())
        assertTrue("第二题在左栏选中", second.selected)
        assertTrue("切题没有替用户作答", view.answers().isEmpty())
    }

    @Test
    fun `点击左栏已填答案文字切题并保留选择`() {
        val view = ClarificationView(FakeCallbacks { it.draftOf(methodQuestion).picked += "a" }, zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val second = view.navItems!![1]
        assertEquals("显示第二题已填的答案", "沿用 SSH 配置", second.answerLabel.text)

        clickNavAnswer(second)

        assertEquals("点击已填答案切到第二题", 1, view.currentTab())
        assertEquals("原回答没有改变", Answer.Picked(listOf("a")), view.answers()[methodQuestion.id])
        assertTrue("第二题显示原来选中的选项", view.options!!.buttons[0].isSelected)
    }

    @Test
    fun `左栏题目只接受非弹出菜单的鼠标左键`() {
        val callbacks = FakeCallbacks()
        val view = ClarificationView(callbacks, zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val second = view.navItems!![1]
        second.addNotify()
        try {
            for (target in listOf<Component>(second) + second.components) {
                for ((button, popup) in listOf(MouseEvent.BUTTON3 to false, MouseEvent.BUTTON2 to false, MouseEvent.BUTTON1 to true)) {
                    target.dispatchEvent(MouseEvent(target, MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 2, 2, 1, popup, button))
                    assertEquals("${target.javaClass.simpleName}：鼠标键 $button、弹出菜单 $popup 不切题", 0, view.currentTab())
                }
                val before = callbacks.pageChanges
                target.dispatchEvent(MouseEvent(target, MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 2, 2, 1, false, MouseEvent.BUTTON1))
                assertEquals("${target.javaClass.simpleName}：左键切到第二题", 1, view.currentTab())
                assertEquals("${target.javaClass.simpleName}：一次点击只通知一次切题", before + 1, callbacks.pageChanges)
                view.selectTab(0)
            }
        } finally {
            second.removeNotify()
        }
    }

    @Test
    fun `左栏题目项能用键盘走到并切题，读屏当作页签且标出选中`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val second = view.navItems!![1]
        assertTrue("能获得焦点", second.isFocusable)
        assertEquals(javax.accessibility.AccessibleRole.PAGE_TAB, second.accessibleContext.accessibleRole)
        assertEquals("读屏名是题目标签", "重连方式", second.accessibleContext.accessibleName)
        fire(second, JComponent.WHEN_FOCUSED, KeyEvent.VK_ENTER)
        assertEquals("回车换到这一题", 1, view.currentTab())
        assertTrue("读屏状态：选中", second.accessibleContext.accessibleStateSet.contains(javax.accessibility.AccessibleState.SELECTED))
        fire(view.navItems!![2], JComponent.WHEN_FOCUSED, KeyEvent.VK_SPACE)
        assertEquals("空格也能换", 2, view.currentTab())
        fire(view.root, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_LEFT)
        assertEquals("焦点在左栏时 ← 也能换题", 1, view.currentTab())
    }

    @Test
    fun `按钮栏的键盘提示：选择题有数字键和换题，开放题不提示换题，输入页可换智能体时提示，我的回答页没有`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(listOf(openQuestion, methodQuestion)), record, "")
        assertEquals("开放题：没有提示", emptyList<KeyHint>(), view.keyHints())
        view.selectTab(1)
        assertEquals(listOf(KeyHint(listOf("1–3"), "选"), KeyHint(listOf("←", "→"), "换题")), view.keyHints())
        view.selectTab(2)
        assertEquals("我的回答页：没有提示", emptyList<KeyHint>(), view.keyHints())

        val input = ClarificationView(FakeCallbacks(), zh)
        input.setAgentTypes(com.github.izerui.imux.model.AgentType.entries, com.github.izerui.imux.model.AgentType.CLAUDE)
        input.render(ClarificationState.Input, ClarificationRecord(""), "")
        assertEquals(listOf(KeyHint(listOf("←", "→"), "换智能体")), input.keyHints())
    }

    @Test
    fun `输入页换智能体时通知窗口重画主按钮的品牌色`() {
        val callbacks = FakeCallbacks()
        val view = ClarificationView(callbacks, zh)
        view.setAgentTypes(com.github.izerui.imux.model.AgentType.entries, com.github.izerui.imux.model.AgentType.CLAUDE)
        view.render(ClarificationState.Input, ClarificationRecord(""), "")
        view.agentSegment!!.select(com.github.izerui.imux.model.AgentType.CODEX)
        assertEquals(1, callbacks.agentChanges)
    }


    @Test
    fun `第一次打开就有左栏提示，第一轮思考中写明正在准备第一批`() {
        val first = ClarificationRecord(requirement)
        fun sideTexts(v: ClarificationView) =
            allOf<javax.swing.JEditorPane>(v.root).filter { showing(it, v.root) && !SwingUtilities.isDescendingFrom(it, v.component) }
                .map { it.document.getText(0, it.document.length) }
        fun sideLabels(v: ClarificationView) = allOf<JLabel>(v.root).filter { showing(it, v.root) && !SwingUtilities.isDescendingFrom(it, v.component) }.map { it.text }

        val input = check("input-side-640x520", ClarificationState.Input, first, 640, 520)
        assertTrue("输入页：这一批的标题", "这一批" in sideLabels(input))
        assertTrue("输入页：说明题目会排在这里", sideTexts(input).any { it.contains("题目会排在这里") })
        assertTrue("输入页：已经定下写明还没有", sideTexts(input).any { it.contains("还没有。你选定的答案") })
        assertEquals("输入页：三行占位", 3, allOf<GhostRow>(input.root).size)

        val thinking = check("investigating-first-640x520", ClarificationState.Investigating(null, System.currentTimeMillis(), run = 1), first, 640, 520)
        assertTrue("第一轮：正在准备第一批", sideTexts(thinking).any { it.contains("准备第一批问题") })
        assertTrue("第一轮：已经定下还没有", sideTexts(thinking).any { it.trim() == "还没有" })
    }

    @Test
    fun `左栏独立滚动：当前页滚到底左栏不动，回答多时左栏下段自己出滚动条，上段这一批始终可见`() {
        val many = ClarificationRecord(requirement, (1..30).map { confirmedAnswer("第 $it 条定下的回答，写得稍微长一些好换行") })
        val state = ClarificationState.Asking(batch)
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(state, many, "")
        val root = window(view, state, 830, 520)
        png(root, "asking-side-scroll-830x520")
        val sideScroll = allOf<JScrollPane>(view.root).single { it !== view.component && !SwingUtilities.isDescendingFrom(it, view.component) }
        assertFalse("左栏不在当前页的滚动面板里", SwingUtilities.isDescendingFrom(sideScroll, view.component))
        assertTrue("左栏下段内容比可视区高：要自己滚动", sideScroll.viewport.view.preferredSize.height > sideScroll.viewport.height)
        assertTrue("这一批的题目项都在可视区", view.navItems!!.all { showing(it, view.root) && SwingUtilities.convertRectangle(it.parent, it.bounds, root).let { r -> r.y + r.height <= root.height } })
        assertFalse("题目项不在左栏的滚动区里", view.navItems!!.any { SwingUtilities.isDescendingFrom(it, sideScroll) })
    }

    @Test
    fun `头部写明和谁聊与目标，进度在输入、提问、成果、发送各停在对应一站`() {
        val codex = com.github.izerui.imux.model.AgentType.CODEX
        val view = ClarificationView(FakeCallbacks(), zh)
        view.setAgentTypes(listOf(codex), codex)
        view.render(ClarificationState.Input, ClarificationRecord(""), "")
        assertEquals("输入页标题是功能名", "先聊再做", view.header.title.text)
        assertEquals("输入：想法", ClarifyStage.IDEA, view.header.rail.stage)

        view.render(ClarificationState.Asking(batch), record, "", codex)
        assertEquals("和 Codex 聊", view.header.title.text)
        assertTrue("副标题是目标：${view.header.subtitle.text}", view.header.subtitle.text.startsWith("给终端增加断线重连"))
        assertEquals("色带用陪聊的智能体", codex, view.header.agent)
        assertEquals("提问：提问", ClarifyStage.ASKING, view.header.rail.stage)

        view.render(ClarificationState.Result(resultText), record, "", codex)
        assertEquals("成果：成果", ClarifyStage.RESULT, view.header.rail.stage)

        view.render(ClarificationState.Sending(resultText), record, "", codex)
        assertEquals("发送：交给终端", ClarifyStage.SEND, view.header.rail.stage)
        assertEquals("读屏念当前站", "交给终端", view.header.rail.accessibleContext.accessibleName)
    }

    @Test
    fun `输入页换智能体后头部色带跟着换，开始时交出选中的那个`() {
        val all = com.github.izerui.imux.model.AgentType.entries
        val view = ClarificationView(FakeCallbacks(), zh)
        view.setAgentTypes(all, com.github.izerui.imux.model.AgentType.CLAUDE)
        view.render(ClarificationState.Input, ClarificationRecord(""), "")
        assertEquals(com.github.izerui.imux.model.AgentType.CLAUDE, view.header.agent)
        view.agentSegment!!.select(com.github.izerui.imux.model.AgentType.PI)
        assertEquals("头部换成 Pi", com.github.izerui.imux.model.AgentType.PI, view.header.agent)
        assertEquals("开始时用 Pi", com.github.izerui.imux.model.AgentType.PI, view.selectedAgentType())
    }

    private fun assertMousePressKeepsChatAgent(button: Int, popup: Boolean, modifiers: Int) {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.setAgentTypes(AgentType.entries, AgentType.CLAUDE)
        view.render(ClarificationState.Input, ClarificationRecord(""), "检查键盘操作")
        val segment = view.agentSegment!!
        segment.setSize(300, 34)
        assertEquals(AgentType.CLAUDE, segment.selected)
        assertEquals(AgentType.CLAUDE, view.selectedAgentType())

        segment.dispatchEvent(MouseEvent(segment, MouseEvent.MOUSE_PRESSED, 0, modifiers, 250, 15, 1, popup, button))

        // 开始按钮读取的就是 selectedAgentType，不用选择回调次数代替最终交给谁。
        assertEquals("开始时仍交给 Claude", AgentType.CLAUDE, view.selectedAgentType())
        assertEquals("选择条仍显示 Claude", AgentType.CLAUDE, segment.selected)
        assertEquals("头部仍显示 Claude", AgentType.CLAUDE, view.header.agent)
    }

    @Test
    fun `输入页右键按下其他智能体后开始仍读取 Claude`() {
        assertMousePressKeepsChatAgent(MouseEvent.BUTTON3, popup = false, modifiers = InputEvent.BUTTON3_DOWN_MASK)
    }

    @Test
    fun `输入页中键按下其他智能体后开始仍读取 Claude`() {
        assertMousePressKeepsChatAgent(MouseEvent.BUTTON2, popup = false, modifiers = InputEvent.BUTTON2_DOWN_MASK)
    }

    @Test
    fun `输入页触发菜单的 Ctrl 左键按下其他智能体后开始仍读取 Claude`() {
        assertMousePressKeepsChatAgent(
            MouseEvent.BUTTON1,
            popup = true,
            modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.BUTTON1_DOWN_MASK,
        )
    }

    @Test
    fun `输入页正常左键与左右方向键选择后开始读取对应智能体`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        // 测的是点选与方向键，与有几家无关：固定三段，点击坐标才落在第三段上
        view.setAgentTypes(listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI), AgentType.CLAUDE)
        view.render(ClarificationState.Input, ClarificationRecord(""), "检查键盘操作")
        val segment = view.agentSegment!!
        segment.setSize(300, 34)
        assertEquals(AgentType.CLAUDE, view.selectedAgentType())

        segment.dispatchEvent(
            MouseEvent(segment, MouseEvent.MOUSE_PRESSED, 0, InputEvent.BUTTON1_DOWN_MASK, 250, 15, 1, false, MouseEvent.BUTTON1),
        )
        assertEquals("左键选择 Pi 后开始用 Pi", AgentType.PI, view.selectedAgentType())

        fire(segment, JComponent.WHEN_FOCUSED, KeyEvent.VK_LEFT)
        assertEquals("向左选择 Codex 后开始用 Codex", AgentType.CODEX, view.selectedAgentType())

        fire(segment, JComponent.WHEN_FOCUSED, KeyEvent.VK_RIGHT)
        assertEquals("向右选择 Pi 后开始用 Pi", AgentType.PI, view.selectedAgentType())
    }

    @Test
    fun `四个智能体在左栏出现时能按图标选择，拉宽后保留选择并恢复名称`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        val agents = listOf(AgentType.CLAUDE, AgentType.CODEX, AgentType.PI, AgentType.FREEHAND)
        view.setAgentTypes(agents, AgentType.CLAUDE)
        view.render(ClarificationState.Input, ClarificationRecord(""), "")
        val segment = view.agentSegment!!
        segment.font = segment.font.deriveFont(16f)
        val root = window(view, ClarificationState.Input, JBUI.scale(SIDE_MIN_CONTENT_WIDTH), JBUI.scale(520))
        fun pointer(index: Int) = MouseEvent(
            segment, MouseEvent.MOUSE_PRESSED, 0, InputEvent.BUTTON1_DOWN_MASK,
            segment.width * (2 * index + 1) / 8, segment.height / 2, 1, false, MouseEvent.BUTTON1,
        )
        png(root, "input-four-narrow")
        assertTrue("标签栏应完整留在窗口内", segment.visibleRect.width == segment.width && segment.width > 0)
        agents.forEachIndexed { index, agent ->
            assertEquals(agent.displayName, segment.getToolTipText(pointer(index)))
            segment.dispatchEvent(pointer(index))
            assertEquals(agent, view.selectedAgentType())
        }
        fire(segment, JComponent.WHEN_FOCUSED, KeyEvent.VK_LEFT)
        assertEquals(AgentType.PI, view.selectedAgentType())
        root.setSize(JBUI.scale(960), root.height)
        repeat(4) {
            invalidateTree(root)
            layoutTree(root)
        }
        png(root, "input-four-wide")
        assertTrue(segment.width >= segment.preferredSize.width)
        assertEquals(null, segment.getToolTipText(pointer(2)))
        assertEquals(AgentType.PI, view.selectedAgentType())
        segment.dispatchEvent(pointer(3))
        assertEquals(AgentType.FREEHAND, view.selectedAgentType())
    }

    @Test
    fun `窄窗口里左栏让位给题目，题目与选项仍不用滚动`() {
        val view = check("asking-batch-narrow-460x400", ClarificationState.Asking(batch), record, 460, 400)
        assertFalse("460 宽时左栏不显示", view.navItems!!.any { showing(it, view.root) })
        assertTrue("换题仍可用", view.currentTab() == 0)
        view.selectTab(1)
        assertEquals(1, view.currentTab())
    }

    private fun cardOf(button: Component): Container = SwingUtilities.getAncestorOfClass(RoundedBox::class.java, button)!!

    private fun clickDescription(button: Component) {
        val description = allOf<javax.swing.JEditorPane>(cardOf(button)).single()
        description.dispatchEvent(java.awt.event.MouseEvent(description, java.awt.event.MouseEvent.MOUSE_CLICKED, 0, 0, 2, 2, 1, false, java.awt.event.MouseEvent.BUTTON1))
    }

    @Test
    fun `点选项卡片的说明文字等于点选项：单选选中，多选再点取消`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        clickDescription(view.options!!.buttons[1])
        assertTrue("单选：点说明选中", view.options!!.buttons[1].isSelected)
        assertEquals(Answer.Picked(listOf("b")), view.answers()["d3"])
        view.selectTab(2)
        val first = view.options!!.buttons[0]
        clickDescription(first)
        assertTrue("多选：点一下勾上", first.isSelected)
        clickDescription(first)
        assertFalse("多选：再点取消", first.isSelected)
    }

    @Test
    fun `推荐写在小签上，读屏仍念出推荐`() {
        val view = ClarificationView(FakeCallbacks(), zh)
        view.render(ClarificationState.Asking(batch), record, "")
        val recommended = view.options!!.buttons[0]
        assertEquals("按钮文字只有选项名", "显示错误并提供重试", recommended.text)
        assertEquals("读屏名带推荐", "显示错误并提供重试（推荐）", recommended.accessibleContext.accessibleName)
        assertTrue("卡片上有推荐小签", allOf<JLabel>(cardOf(recommended)).any { it.text == "推荐" })
        assertFalse("没推荐的卡片没有小签", allOf<JLabel>(cardOf(view.options!!.buttons[1])).any { it.text == "推荐" })
    }

    // ---- 默认尺寸 ----

    @Test
    fun `各页按打开时的默认尺寸渲染：宽 830、高按内容限制在 520～720，内容少的页面都是 520`() {
        val asking = listOf(methodQuestion)
        val pages =
            listOf(
                Pair("input", ClarificationState.Input),
                Pair("investigating", ClarificationState.Investigating("读取 src/main/kotlin/com/github/izerui/imux/terminal/TerminalSessionReconnector.kt", System.currentTimeMillis() - 42_000, run = 3)),
                Pair("asking-single", ClarificationState.Asking(asking)),
                Pair("asking-batch", ClarificationState.Asking(batch)),
                Pair("asking-open", ClarificationState.Asking(listOf(openQuestion))),
                Pair("result", ClarificationState.Result(resultText)),
                Pair("failed", ClarificationState.Failed(FailureReason.TIMEOUT, "600", null)),
            )
        val width = JBUI.scale(ClarificationDialog.INITIAL_WIDTH)
        val heights = mutableMapOf<String, Int>()
        for ((page, state) in pages) {
            val view = ClarificationView(FakeCallbacks(), zh)
            view.render(state, record, "")
            val bar = barFor(view, state)
            // 预览里没有标题栏，窗口其余部分只有按钮栏
            val height = initialHeight(view.preferredContentHeight(width), bar.preferredSize.height)
            heights[page] = height
            assertTrue("$page：高度在 520～720 之间（$height）", height in JBUI.scale(MIN_INITIAL_HEIGHT)..JBUI.scale(MAX_INITIAL_HEIGHT))
            val root = window(view, state, width, height)
            png(root, "default-$page-${width}x$height")
            assertNoHorizontalClipping(view, root, "default-$page")
            assertEdgePadding(view, root, "default-$page")
        }
        // 内容少的页面（输入、调查中、一道短问题、失败）按最矮的 520 打开，与手动调到的舒适大小一致
        for (page in listOf("input", "investigating", "asking-single", "failed")) {
            org.junit.Assert.assertEquals("$page 应按最矮高度打开：$heights", JBUI.scale(MIN_INITIAL_HEIGHT), heights.getValue(page))
        }
    }

    @Test
    fun `讨论窗口初始宽 830，内容少时也有 520 高，长内容最多 720 高`() {
        org.junit.Assert.assertEquals(830, ClarificationDialog.INITIAL_WIDTH)
        org.junit.Assert.assertEquals(JBUI.scale(520), initialHeight(contentHeight = 50, restOfWindow = 80))
        org.junit.Assert.assertEquals(JBUI.scale(720), initialHeight(contentHeight = 5_000, restOfWindow = 80))
    }
}
