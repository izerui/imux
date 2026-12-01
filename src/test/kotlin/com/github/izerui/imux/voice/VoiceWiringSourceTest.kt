package com.github.izerui.imux.voice

import com.github.izerui.imux.SourceCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 语音动作的接线是编译器管不到的注册层：类写了但 plugin.xml 没注册，
 * 用户就没有任何入口。用源结构断言钉住两个动作、两套快捷键都在。
 */
class VoiceWiringSourceTest {
    private val xml = SourceCode("src/main/resources/META-INF/plugin.xml").normalized

    @Test
    fun `plugin xml 注册了听写动作且不再有剪贴板听写动作`() {
        assertTrue(xml.contains("""id="imux.VoiceDictation""""))
        assertTrue(xml.contains("com.github.izerui.imux.voice.ui.VoiceDictationAction"))
        // 剪贴板听写已移除：识别结果只进活动终端，失败时通知，不写剪贴板
        assertFalse(xml.contains("VoiceClipboardDictation"))
        assertFalse(java.io.File("src/main/kotlin/com/github/izerui/imux/voice/VoiceClipboardDictationAction.kt").exists())
    }

    @Test
    fun `听写动作同时声明 Mac 的 meta alt V 与默认 keymap 的 ctrl alt V`() {
        // 两个平台各自一套，不能只声明 Mac（Windows 用户无入口）
        assertTrue(xml.contains("""first-keystroke="meta alt V""""))
        assertTrue(xml.contains("""first-keystroke="ctrl alt V""""))
    }

    @Test
    fun `语音提示接到底部独立浮层而非手机顶部通道`() {
        val editor = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt").normalized
        assertTrue(editor.contains("voiceNoticeOverlay.sink(NoticeSource.VOICE)"))
        assertTrue(editor.contains("add(voiceNotices)"))
        assertTrue(editor.contains("voiceNotices.setBounds"))
        val decorator = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized
        assertTrue(decorator.contains("override val noticeSource = NoticeSource.VOICE"))
    }

    @Test
    fun `听写动作挂在全局动作组且不依赖某个终端标签存在`() {
        // 注册在 <actions> 下即可全局快捷键唤起；不依赖某个终端标签存在
        assertTrue(xml.contains("imux.VoiceDictation"))
    }

    @Test
    fun `语音属于开启它的会话且切走不停`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 投递一律进开着语音的会话
        assertTrue(c.contains("sink.deliver(target, text, execute)"))
        // 不再有任何离开即停的监听：切标签、切出 IDE 都照常收音
        assertFalse(c.contains("ApplicationActivationListener"))
        assertFalse(c.contains("FileEditorManagerListener"))
        // 在别的会话开启：原会话攒着的先放回原会话，再转过去
        assertTrue(c.contains("state.inSession -> { switchingTarget = true try { pendingSend.flush() } finally { switchingTarget = false } manualSend.reset() target = session emitPending() SessionDecorations.changed() }"))
        // 会话关闭后话没处去，录音跟着停
        assertTrue(c.contains("if (service.state.inSession) stop()"))
        // 界面只用只启不停 / 只停不启，不用切换：连点或会话恰好已结束时，切换会把录音反着开关
        assertFalse(c.contains("service.toggle()"))
        assertTrue(c.contains("service.start()"))
        assertTrue(c.contains("service.stop()"))
    }

    @Test
    fun `会话按钮在自己的会话上开关语音`() {
        val d = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceDictationDecorator.kt").normalized
        assertTrue(d.contains("toggle = { controller.toggle(VoiceTarget(project, file)) }"))
        assertTrue(d.contains("sessionState(VoiceDictationService.getInstance().state, controller.isTarget(file))"))
    }

    @Test
    fun `语音提示条只在开着语音的会话上显示`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("controller.isTarget(file)"))
        assertTrue(n.contains("notices.persistent(if (isShowingTarget()) currentNotice() else null)"))
        assertTrue(n.contains("if (!isShowingTarget()) return@onEdt"))
    }

    @Test
    fun `开着语音的会话关闭时停止录音`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue("标签界面释放时通知控制器", n.contains("controller.sessionClosed(file)"))
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(
            "只在语音开在这个会话、且会话确实不在时才停（拖动标签重建不停）",
            c.contains("if (isTarget(file) && service.state.inSession && !sink.isOpen(target)) stop()"),
        )
    }

    @Test
    fun `待放入期间提示条按是否正在说话决定显示倒计时还是正在说的内容且不设发送按钮`() {
        val src = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt")
        val n = src.normalized
        assertTrue(n.contains("pendingNoticeText(preview, tempText),"))
        // 又开口时不画倒数线；没在说话时按剩余比例画
        assertTrue(n.contains("countdown = if (speaking) null else preview.remaining,"))
        // 听写文字放不下时保住末尾最新的话
        assertTrue(n.contains("keepEnd = true,"))
        assertFalse(n.contains("send.now"))
        assertFalse(n.contains("flushPending"))
        // 放进输入框与预览用同一条拼接规则
        val p = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoicePendingSend.kt").normalized
        assertTrue(p.contains("val joined = joinDictationText(text.toString(), next)"))
    }

    @Test
    fun `待放入时提示条提供重新说且只丢掉攒着的文字`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("NoticeAction(ImuxBundle.message(\"voice.notice.start.over\")) { controller.startOver() }"))
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 与关闭功能、出错时同一条丢弃路径：清掉攒着的整段、收起倒计时，不停录音
        assertTrue(c.contains("fun startOver() = discardPending()"))
        assertTrue(c.contains("private fun discardPending() { pendingSend.drop() countdownJob?.cancel() emitPending() }"))
    }

    @Test
    fun `倒计时中关掉自动发送立即放进输入框不再倒计时`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(c.contains("} else if (!state.autoSubmit && pendingSend.isWaiting) { flushPending() }"))
        // 只有开着自动发送才进倒计时
        assertTrue(c.contains("if (options.autoSubmit && options.autoSubmitDelaySeconds > 0) { pendingSend.append(text) restartCountdown() } else { deliver(text, execute = options.autoSubmit) }"))
    }

    @Test
    fun `倒计时中把停顿改成0秒立即放进并回车不让下一句插到前面`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(
            c.contains(
                "} else if (state.autoSubmit && state.autoSubmitDelaySeconds <= 0 && pendingSend.isWaiting) { flushPending() }",
            ),
        )
        // 0 秒时 onFinal 不进倒计时，每句直接带回车投递
        assertTrue(c.contains("if (options.autoSubmit && options.autoSubmitDelaySeconds > 0) { pendingSend.append(text) restartCountdown() } else { deliver(text, execute = options.autoSubmit) }"))
    }

    @Test
    fun `设置里关掉功能时攒着的文字丢弃而不是放进输入框发送`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 服务先把状态打回 IDLE：IDLE 这一支按此刻设置判断，关掉了就丢弃
        assertTrue(c.contains("VoiceState.IDLE -> if (settings.state.enabled) flushPending() else discardPending()"))
        assertFalse(c.contains("VoiceState.IDLE -> flushPending()"))
        // 本类自己的设置监听同样丢弃
        assertTrue(c.contains("if (!state.enabled) { discardPending() }"))
    }

    @Test
    fun `换会话时原会话攒着的话照常发出且不触发发送后停止`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 换会话那一支：发出原会话攒着的话时打上标记，发完复位
        assertTrue(c.contains("state.inSession -> { switchingTarget = true try { pendingSend.flush() } finally { switchingTarget = false }"))
        // 自动发出后的停止判断：换会话期间不停
        assertTrue(c.contains("if (!switchingTarget && shouldStopAfterSend(settings.state, service.state)) stop()"))
        // 手动回车那条路不受影响
        assertTrue(c.contains("if (manualSend.enterPressed() && shouldStopAfterSend(settings.state, service.state)) stop()"))
    }

    @Test
    fun `倒计时逐帧只通知开着语音的会话而状态变化通知全部会话`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        // 逐帧刷新：只给目标会话
        assertTrue(c.contains("while (isActive && pendingSend.isWaiting) { delay(COUNTDOWN_FRAME_MILLIS) emitPending(targetOnly = true) }"))
        // 分派：targetOnly 时按会话筛，否则全部
        assertTrue(c.contains("pendingListeners.forEach { (listener, file) -> if (!targetOnly || isTarget(file)) listener.onPending(preview) }"))
        // 其他调用点（放入、丢弃、换会话）仍通知全部会话
        assertFalse(c.contains("emitPending(targetOnly = false)"))
        assertTrue(c.contains("target = session emitPending()"))
        // 每个听写条登记时带上自己的会话
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("controller.addPendingListener(file, this)"))
    }

    @Test
    fun `顶部提示条与底部语音听写条都用同一个 32 的最小行高`() {
        val e = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt").normalized
        // 顶部
        assertTrue(e.contains("private val noticeOverlay = TerminalNoticeOverlay(this, onChanged = { onNoticesChanged() })"))
        // 底部：不再传自己的高度，走默认的提示条
        assertTrue(e.contains("private val voiceNoticeOverlay = TerminalNoticeOverlay(this, onChanged = { onNoticesChanged() })"))
        assertFalse(e.contains("minHeight"))
        val o = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/TerminalNoticeOverlay.kt").normalized
        assertTrue(o.contains("internal const val NOTICE_HEIGHT = 32"))
        assertTrue(o.contains("height = maxOf(height, JBUI.scale(NOTICE_HEIGHT))"))
    }

    @Test
    fun `倒数线一律 2 像素且常驻提示另调半透明`() {
        val o = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/TerminalNoticeOverlay.kt").normalized
        assertTrue(o.contains("remaining = countdown ?: notice.remainingFraction"))
        assertTrue(o.contains("if (!flash && countdown == null) return"))
        assertTrue(o.contains("g.fillRect(0, height - thickness, (width * remaining).toInt(), thickness)"))
        // 一次性提示与常驻提示的倒数线都画 2 像素（同一行粗细、不分支）；常驻提示另外半透明、一次性提示实色
        assertTrue(o.contains("val subtle = !flash"))
        assertTrue(o.contains("g.color = if (subtle) ColorUtil.withAlpha(BannerColors.ONLINE, SUBTLE_COUNTDOWN_ALPHA) else BannerColors.ONLINE"))
        assertTrue(o.contains("val thickness = JBUI.scale(COUNTDOWN_THICKNESS)"))
        assertTrue(o.contains("const val COUNTDOWN_THICKNESS = 2"))
        // 上报进度的线同为 2 像素
        val progress = SourceCode("src/main/kotlin/com/github/izerui/imux/terminal/SessionProgressBar.kt").normalized
        assertTrue(progress.contains("val thickness = JBUI.scale(2).coerceAtMost(height)"))
    }

    @Test
    fun `自动发出与手动回车发出都按设置停止录音`() {
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(c.contains("VoiceDeliveryResult.SentToTerminal -> afterDelivered(execute)"))
        assertTrue(c.contains("if (executed) { manualSend.reset() if (!switchingTarget && shouldStopAfterSend(settings.state, service.state)) stop() } else { manualSend.delivered() }"))
        assertTrue(c.contains("if (manualSend.enterPressed() && shouldStopAfterSend(settings.state, service.state)) stop()"))
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("view.keyEventsFlow.collect { if (isPlainEnterPress(it.awtEvent)) controller.userPressedEnter(file) }"))
        assertTrue("标签释放时停止监听按键", n.contains("enterJob.cancel()"))
    }

    @Test
    fun `听写条上的叉号关闭听写且丢掉攒着的文字`() {
        val n = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/ui/VoiceTerminalNotice.kt").normalized
        assertTrue(n.contains("closable = true, onClose = { controller.cancel() },"))
        val c = SourceCode("src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationController.kt").normalized
        assertTrue(c.contains("fun cancel() { cancelled = true discardPending() manualSend.reset() if (service.state.inSession) stop() }"))
        // 停止过程中吐出的最后一句不再放进去，下一轮开始才恢复
        assertTrue(c.contains("if (cancelled) return@onEdt"))
        assertTrue(c.contains("if (state == VoiceState.STARTING) { manualSend.reset() cancelled = false }"))
    }
}
