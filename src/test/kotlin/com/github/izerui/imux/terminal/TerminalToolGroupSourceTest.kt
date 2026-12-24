package com.github.izerui.imux.terminal

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalToolGroupSourceTest {
    private val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt")
    private val overlay = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionTrailOverlay.kt").normalized

    @Test
    fun `终端顶部不再有常驻横幅，提示条叠在终端上层不改变终端尺寸`() {
        assertFalse("不能再把横幅放进终端上方的布局", editor.normalized.contains("BorderLayout.NORTH"))
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue(create.contains("return terminalLayer"))
        assertTrue("提示条压在导航轨道之上", create.contains("setLayer(notices, JLayeredPane.PALETTE_LAYER + 1)"))
        assertTrue("终端仍占满正文", create.contains("terminal.setBounds(0, 0, width, height)"))
    }

    @Test
    fun `其它功能以按钮加入图标组且语音提示使用独立通道`() {
        assertTrue(editor.normalized.contains("SessionDecorations.tools(project, virtualFile, this, decorationNotices, leading = true)"))
        assertTrue(editor.normalized.contains("SessionDecorations.tools(project, virtualFile, this, decorationNotices, leading = false)"))
        assertTrue(editor.normalized.contains("if (source == NoticeSource.VOICE) voiceNoticeOverlay.sink(NoticeSource.VOICE) else noticeOverlay.sink(source)"))
        assertTrue(editor.normalized.contains("setLayer(toolStrip.component, JLayeredPane.PALETTE_LAYER)"))
    }

    /** 语音按钮排第一，连接手机按钮留在结对、先聊再做、轨迹之后的原位，不能被语音挤动。 */
    @Test
    fun `图标组顺序是语音在前而连接手机仍在轨迹之后`() {
        val n = editor.normalized
        val voice = n.indexOf("leadingButtons +")
        val builtIn = n.indexOf("listOf(ToolPill(pairTool, pinned = true), ToolPill(talkTool), ToolPill(trailOverlay.tool)) +")
        val phone = n.indexOf("decorationButtons + ToolPill(infoTool) + warning")
        assertTrue("找不到语音按钮", voice >= 0)
        assertTrue("找不到内置按钮", builtIn >= 0)
        assertTrue("找不到连接手机等装饰按钮", phone >= 0)
        assertTrue("语音按钮应排在内置按钮之前", voice < builtIn)
        assertTrue("连接手机应排在内置按钮之后", builtIn < phone)
        val voiceDecorator = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized
        assertTrue("语音装饰声明排在最前", voiceDecorator.contains("override val leading = true"))
        val bridgeDecorator = SourceCode("src/main/kotlin/com/github/izerui/imux/bridge/ui/BridgeSessionDecorator.kt").normalized
        assertFalse("连接手机不能声明排在最前", bridgeDecorator.contains("leading = true"))
    }

    /** 朗读喇叭紧跟在麦克风后面：两者都排最前，且注册顺序固定为麦克风在前。 */
    @Test
    fun `朗读喇叭排在麦克风之后、内置按钮之前`() {
        val speechDecorator = SourceCode("src/main/kotlin/com/github/izerui/imux/speech/ui/SpeechDecorator.kt").normalized
        assertTrue("朗读装饰要声明排在最前（与麦克风同组）", speechDecorator.contains("override val leading = true"))
        val xml = java.io.File("src/main/resources/META-INF/plugin.xml").readText()
        val voice = xml.indexOf("<sessionDecorator id=\"voice\"")
        val speech = xml.indexOf("<sessionDecorator id=\"speech\" order=\"after voice\"")
        assertTrue("麦克风装饰要有 id 供排序", voice >= 0)
        assertTrue("朗读装饰要声明 order=\"after voice\"", speech >= 0)
        assertTrue("注册顺序也是麦克风在前", voice < speech)
    }

    @Test
    fun `会话轨迹是图标组里的开关按钮，不挂点外面收起`() {
        assertTrue(editor.normalized.contains("listOf(ToolPill(pairTool, pinned = true), ToolPill(talkTool), ToolPill(trailOverlay.tool))"))
        assertTrue(editor.normalized.contains("toolButtons.filter { it.tool !== trailOverlay.tool }.forEach(trailOutsideClicks::attach)"))
        assertTrue("展开时按钮呈按下状态", overlay.contains("selected = virtualFile.trailExpanded"))
        assertTrue(overlay.contains("setExpanded(!virtualFile.trailExpanded)"))
        assertFalse("横幅段已经不存在", overlay.contains("bannerSegment"))
    }

    @Test
    fun `图标组排在提示条下面，轨迹卡片再往下`() {
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue(create.contains("val stripY = noticeHeight + margin"))
        assertTrue("图标组宽度受终端宽度约束，不能直接用 preferredSize", create.contains("val strip = toolStrip.fit(stripRoom)"))
        assertTrue(create.contains("val stripRoom = (width - rightReserve - margin * 2).coerceAtLeast(0)"))
        assertTrue(create.contains("trailOverlay.layout(width, height, rightReserve, stripY + strip.height)"))
    }

    @Test
    fun `浮层容器观察当前终端并绑定编辑器生命周期`() {
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue(create.contains("val overlays = TerminalOverlayPane(terminal, this)"))
        assertTrue(create.contains("add(overlays)"))
        assertTrue(create.contains("overlays.setBounds(0, 0, width, height)"))
        assertFalse("布局不能覆盖拖选等独立显隐状态", create.contains("toolStrip.component.isVisible ="))
    }

    @Test
    fun `拖选终端文字时藏起图标组，松开后恢复，监听随编辑器切换摘除`() {
        val drag = editor.bodyAfter("object : EditorMouseMotionListener", '{')
        assertTrue(drag.contains("toolStrip?.component?.isVisible = false"))
        val release = editor.bodyAfter("override fun mouseReleased(event: EditorMouseEvent)", '{')
        assertTrue(release.contains("toolStrip?.component?.isVisible = true"))
        assertTrue(editor.bodyAfter("private fun refreshScrollButton()", '{').contains("removeEditorMouseMotionListener(editorDragListener)"))
        assertTrue(editor.bodyAfter("override fun dispose()", '{').contains("removeEditorMouseMotionListener(editorDragListener)"))
    }

    @Test
    fun `第一次看到图标组时用平台的 GotIt 说明一次`() {
        val gotIt = editor.bodyAfter("private fun showToolsGotIt()", '{')
        assertTrue(gotIt.contains("GotItTooltip(TOOLS_GOT_IT_ID,"))
        assertTrue(gotIt.contains(".show(target) { component, _ -> Point(component.width / 2, component.height) }"))
        assertTrue("不用挂在内部 Companion 上的锚点常量", !gotIt.contains("GotItTooltip.BOTTOM_MIDDLE"))
    }

    @Test
    fun `审查进度每秒刷新只在终端可见时进行，切回来时补一次`() {
        val timer = editor.normalized.substringAfter("private val peerElapsedTimer =").substringBefore("private var toolsGotItCreated")
        assertTrue(timer.contains("if (!disposed && terminalLayer?.isShowing == true) refreshPeer()"))
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue(create.contains("if (showingChanged && terminalLayer.isShowing && !disposed) refreshPeer()"))
    }

    @Test
    fun `结果 chip 内容没变时不重新布局`() {
        val chip = editor.bodyAfter("private fun refreshResultChip()", '{')
        assertTrue(chip.contains("if (shown == chipShown) return"))
        assertTrue("不再每次都刷新整个图标组", !chip.contains("toolStrip?.refresh()"))
    }

    @Test
    fun `第一次说明气泡一个编辑器只创建一次`() {
        val gotIt = editor.bodyAfter("private fun showToolsGotIt()", '{')
        assertTrue(gotIt.contains("if (disposed || toolsGotItCreated || !target.isShowing) return"))
        assertTrue(gotIt.indexOf("toolsGotItCreated = true") in 0 until gotIt.indexOf("GotItTooltip("))
    }

    @Test
    fun `会话互通的说明气泡：至少两个会话才出，一个编辑器只建一次，图标组说明没看过时先让它，显示和切回标签时都会再试，指向本会话的编辑器标签`() {
        val gotIt = editor.bodyAfter("private fun showSessionLinkGotIt()", '{')
        assertTrue(gotIt.contains("if (disposed || sessionLinkGotItCreated || !target.isShowing) return"))
        assertTrue(gotIt.contains("openTerminalFiles().size < 2) return"))
        assertTrue(gotIt.contains("if (toolsPending) return"))
        assertTrue(gotIt.indexOf("sessionLinkGotItCreated = true") in 0 until gotIt.indexOf("GotItTooltip(SESSION_LINK_GOT_IT_ID"))
        assertTrue("指向标签", gotIt.contains("tooltip.show(tabLabel)"))
        val label = editor.bodyAfter("private fun editorTabLabel(", '{')
        assertTrue("从终端往上找标签栏，取本页的标签", label.contains("parent.findInfo(child)") && label.contains("parent.getTabLabel(info)"))
        assertTrue("显示时试一次", editor.normalized.contains("invokeLater({ showToolsGotIt(); showSessionLinkGotIt() }, project.disposed)"))
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue("切回标签时再试", create.contains("if (showingChanged && terminalLayer.isShowing && !disposed) showSessionLinkGotIt()"))
    }

    @Test
    fun `单次审查失败后重试带上原来的审查要求`() {
        assertTrue(editor.normalized.contains("coordinator.reviewOnce(virtualFile.sessionKey, outcome.targetAgentType, outcome.instruction)"))
    }

    @Test
    fun `审查一次弹层把选中的审查者、要求和“同时开启结对编程”的勾选结果交给协调器`() {
        // 弹层自己怎样把三项填进请求，见 ReviewOncePanelTest；这里守的是编辑器把请求原样交给协调器。
        assertTrue(editor.normalized.contains("coordinator.reviewOnce(file.sessionKey, request.reviewer, request.instruction, request.keepPairing)"))
    }

    /**
     * 大麦克风按钮显不显示取决于「鼠标在不在终端区域里」。这件事必须挂在整个终端区域上用平台的 HoverListener 判断：
     * 只挂在终端文字区上时，鼠标移到图标组上就算离开、切标签收不到离开，曾为此打过计时复查和切标签两个补丁。
     */
    @Test
    fun `大麦克风按钮按整个终端区域的进出显示，进、移动、出三件事各接到按钮上并随编辑器释放，拖选状态按拖、移、松三种鼠标事件各自接上`() {
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        assertTrue("挂在整个终端区域上，随编辑器释放", create.contains("}.addTo(terminalLayer, this)"))
        assertTrue("进入时显示", create.contains("override fun mouseEntered(component: java.awt.Component, x: Int, y: Int) = hoverShortcut.terminalEntered()"))
        assertTrue("移动时补上进入（挂上监听前鼠标已在里面）", create.contains("override fun mouseMoved(component: java.awt.Component, x: Int, y: Int) = hoverShortcut.terminalEntered()"))
        assertTrue("离开时藏起", create.contains("override fun mouseExited(component: java.awt.Component) = hoverShortcut.terminalExited()"))
        assertFalse("不能再靠终端文字区的进出判断", editor.normalized.contains("override fun mouseExited(event: EditorMouseEvent)"))
        val n = editor.normalized
        assertTrue("拖着移动算拖选", n.contains("override fun mouseDragged(event: EditorMouseEvent) { toolStrip?.component?.isVisible = false hoverShortcut?.selectingText(true) }"))
        assertTrue("不按键地移动就不算（拖选中途切走窗口收不到松开时靠它恢复）", n.contains("override fun mouseMoved(event: EditorMouseEvent) { hoverShortcut?.selectingText(false) }"))
        assertTrue("松开不算", n.contains("toolStrip?.component?.isVisible = true hoverShortcut?.selectingText(false)"))
    }

    /**
     * 录音一开始底部冒出听写条，曾经把大按钮往上挤，正要点停止时点了个空。摆放必须只看终端大小和用户拖到的位置：
     * 默认位置按「听写条出现时」让出底部高度，而不是按听写条此刻的高度；大按钮在听写条、提示条之上，拖到和它们重叠处也点得到。
     */
    @Test
    fun `大麦克风按钮的位置不随听写条挪动，默认位置按听写条出现时让出底部，压在听写条和提示条之上、在轨迹卡片之下，并让开右上角图标组`() {
        val create = editor.bodyAfter("private fun createEditorComponent()", '{')
        // 整句比对：让出的高度只由这三项组成，没有听写条此刻的高度
        assertTrue("按一行听写条＋「回到底部」那一行和间距让出底部", create.contains("hoverShortcut.place(shortcutArea, JBUI.scale(NOTICE_HEIGHT) + toolbarHeight + JBUI.scale(12), toolStripKeepOut)"))
        assertTrue("右上角图标组连同一圈间距不让放", create.contains("val toolStripKeepOut = java.awt.Rectangle(toolStrip.component.bounds).apply { grow(margin, margin) }"))
        val area = create.substring(create.indexOf("val shortcutArea"), create.indexOf("hoverShortcut.place("))
        assertFalse("可放区域不能用听写条此刻的高度", area.contains("voiceHeight"))
        assertTrue("在听写条、提示条（PALETTE_LAYER + 1）之上", create.contains("setLayer(hoverShortcut, JLayeredPane.PALETTE_LAYER + 2)"))
        assertTrue("展开的轨迹卡片在大按钮之上", create.contains("setLayer(trailOverlay.card, JLayeredPane.PALETTE_LAYER + 3)"))
    }
}
