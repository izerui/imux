package com.github.izerui.imux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlatformApiAlignmentSourceTest {
    private fun source(path: String): String = File(path).takeIf(File::exists)?.readText().orEmpty()

    /** 断言「不许调用某 API」时用，免得注释里解释原因的那句话把测试带红。 */
    private fun stripComments(source: String): String =
        source
            .lineSequence()
            .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
            .joinToString("\n")

    @Test
    fun `标签标题使用 EditorTabTitleProvider 而不是重命名只读虚拟文件`() {
        val terminalHost =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt",
            )
        val titleProvider =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalTabTitleProvider.kt",
            )
        val virtualFile =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalVirtualFile.kt",
            )
        val pluginXml = source("src/main/resources/META-INF/plugin.xml")

        assertFalse(terminalHost.contains("WriteAction"))
        assertFalse(terminalHost.contains("file.rename("))
        assertTrue(terminalHost.contains("updateFilePresentation(file)"))
        assertTrue(terminalHost.contains("terminalView.title.change"))
        assertTrue(virtualFile.contains("""get() = "${'$'}{agentType.cli}: ${'$'}tabTitle""""))
        assertFalse(virtualFile.contains("override fun getName(): String = displayName"))
        assertTrue(titleProvider.contains("EditorTabTitleProvider"))
        assertTrue(titleProvider.contains("getEditorTabTooltipHtml"))
        assertTrue(titleProvider.contains("HtmlChunk.text(it.tabTitle)"))
        assertTrue(pluginXml.contains("<editorTabTitleProvider"))
    }

    @Test
    fun `终端各处展示名读取同一份当前标题`() {
        val editor =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt",
            )

        assertTrue(
            "FileEditor 名称应与虚拟文件一样带 Agent 类型前缀",
            editor.contains("override fun getName(): String = virtualFile.displayName"),
        )
    }

    /**
     * 插件的 jar 不在系统 classpath 上，[java.sql.DriverManager] 靠 ServiceLoader
     * 发现驱动时用的却是系统类加载器，于是 `sqlite-jdbc` 明明打进了包也会报
     * 「No suitable driver found」——实测正式 IDE 日志里刷了上百条，
     * codex 的标题库从来没读成功过，标题一直回退到首条用户消息。
     *
     * 这个差异单测复现不了：Gradle 的测试 JVM 里 DriverManager 一切正常。
     * 只能在源码层面把它钉死。
     */
    @Test
    fun `读 sqlite 不走 DriverManager`() {
        val index =
            source(
                "src/main/kotlin/com/github/izerui/imux/session/CodexThreadIndex.kt",
            )

        // 只禁实际调用；注释里那段「不要改回 DriverManager」的原因说明要留着
        assertFalse(
            "插件类加载器下 DriverManager 找不到驱动",
            index.contains("DriverManager.getConnection"),
        )
        assertTrue(index.contains("SQLiteDataSource"))
    }

    /**
     * pending key 换成真实会话 id 是核心状态迁移，不能挂在界面的重绘上。
     *
     * `drainNewBindings()` 是破坏性读取，取走即清空。原先它的唯一消费点在
     * `AgentSessionTree.reload()` 里，于是这笔迁移发生与否取决于「那棵 Swing 树
     * 有没有重绘」——而树是工具窗口懒加载出来、可被销毁的东西。它一旦没接住，
     * 终端就永远停留在 pending key 下：再点该会话会重开一个 --resume 终端，
     * 与仍在运行的原终端抢同一个会话。
     */
    @Test
    fun `绑定迁移由 monitor 消费而不是界面`() {
        val coordinator =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/DriftCoordinator.kt",
            )
        val tree =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentSessionTree.kt",
            )

        assertTrue(coordinator.contains("drainNewBindings()"))
        assertTrue(coordinator.contains("rebindKey("))
        assertFalse("界面不该消费绑定", tree.contains("drainNewBindings"))
        assertFalse("界面不该负责换 key", tree.contains("rebindKey"))
    }

    @Test
    fun `运行态与未读变化通过官方文件呈现刷新标签图标`() {
        val provider =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileIconProvider.kt",
            )
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        val icons = source("src/main/kotlin/com/github/izerui/imux/icons/AgentIcons.kt")

        assertTrue(provider.contains("SessionMonitor.getInstance(project)"))
        // 状态修饰品牌图标而不取代它
        assertTrue(provider.contains("AgentIcons.forTab(agentType, running, unread, phoneConnected)"))
        // 帧调度交给平台 API，不自己造帧循环
        assertTrue(icons.contains("AnimatedIcon("))
        // 未读格与会话列表用同一个常量，两处样式才一致
        assertTrue(icons.contains("AllIcons.General.Modified"))
        assertTrue(monitor.contains("val runningChanged = previousRunning != running"))
        // 标签图标与窗口标题读同一个信号，漏掉任一处都会让那处停在上一次的运行态
        assertTrue(
            "运行态变化要同时刷新标签图标与窗口标题",
            Regex("""if \(runningChanged\) \{\s*updateOpenTabIcons\(\)\s*updateFrameTitle\(\)""")
                .containsMatchIn(monitor),
        )
        // 新进入运行态的会话应取消副驾驶
        assertTrue(
            "新进入运行态时应取消副驾驶",
            monitor.contains("peerCoordinator.onTurnStarted(sessionId)"),
        )
        assertTrue(
            "取消范围应为新进入运行态的会话",
            monitor.contains("(working - previousWorking).forEach"),
        )
        // 同一轮询中完成但仍在运行的会话不应启动副驾驶
        assertTrue(
            "仍在运行的已完成会话不应触发 onTurnCompleted",
            monitor.contains("dispatchCompletedPeerReview(sessionId, working, peerCoordinator::onTurnCompleted)"),
        )
        assertTrue(monitor.contains("updateFilePresentation(file)"))
        val unreadTracker =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/UnreadTracker.kt",
            )
        assertTrue(
            "未读状态变化时必须刷新标签图标",
            Regex("""updateOpenTabIcons\(setOf\(sessionId\)\)""")
                .findAll(unreadTracker)
                .count() >= 2,
        )
    }

    /**
     * 覆盖后的 [com.intellij.openapi.wm.impl.FrameTitleBuilder] 对 IDE 里**所有**项目
     * 窗口生效，包括从没开过 AI 会话的项目。若用 `SessionMonitor.getInstance(project)`
     * 查未读，平台每渲染一次标题就会把这个项目服务连同它的轮询协程一起创建出来——
     * 用户没用过 imux，却被扫了一遍会话目录。
     *
     * 这条差异在开发沙箱里看不出来（那儿只有一个项目、还总是开着工具窗口），
     * 单测也碰不到服务容器，只能在源码层面钉死。
     */
    @Test
    fun `窗口标题查未读不得意外创建项目服务`() {
        val builder =
            source(
                "src/main/kotlin/com/github/izerui/imux/frame/AgentFrameTitleBuilder.kt",
            )

        assertTrue(builder.contains("getServiceIfCreated(SessionMonitor::class.java)"))
        // 只禁实际调用；注释里那段「为什么不能用 getInstance」的说明要留着
        assertFalse(
            "getInstance 会创建服务，标题渲染不该有这个副作用",
            stripComments(builder).contains("SessionMonitor.getInstance("),
        )
        // 标题也可能在项目关闭过程中被重算
        assertTrue(builder.contains("project.isDisposed"))
    }

    @Test
    fun `窗口标题中运行会话不重复计入未读数量`() {
        val builder =
            source(
                "src/main/kotlin/com/github/izerui/imux/frame/AgentFrameTitleBuilder.kt",
            )

        assertTrue(
            "标题计数必须先取得运行会话集合",
            builder.contains("val runningIds = monitor?.runningIds.orEmpty()"),
        )
        assertTrue(
            "未读数量必须排除同一批运行会话",
            builder.contains("monitor?.unreadCount(excluding = runningIds)"),
        )
        assertTrue(
            "运行数量仍应来自完整运行会话集合",
            builder.contains("runningCount = runningIds.size"),
        )
    }

    /**
     * 光有 builder 不够：它只在平台自发重算标题时被调用（切文件、项目状态变化）。
     * 未读刚变化的那一刻没有任何重算触发，标记要等到用户下次切文件才出现或消失——
     * 而「切文件」本身往往就是清未读的动作，用户根本看不到标记亮起。
     *
     * 所以 markUnread / clearUnread 两处都必须主动推一次标题。
     */
    @Test
    fun `未读变化时主动刷新窗口标题`() {
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        assertTrue(
            "标记与清除未读都要刷新标题，缺一处就会出现「标记不消失」或「标记不出现」",
            Regex("""updateFrameTitle\(\)""").findAll(monitor).count() >= 3,
        )
        assertTrue(monitor.contains("WindowManager.getInstance().getIdeFrame(project)"))
        assertTrue("设置标题要碰 Swing，必须在 EDT", monitor.contains("Dispatchers.EDT"))
    }

    /**
     * 平台把标题拆成项目名段与文件名段，`setFrameTitle` 只盖 AWT 标题、不写项目名字段，
     * 于是切一次文件平台就用「缓存的未装饰项目名 + 新文件名」重拼，装饰全丢。
     *
     * `updateTitle(String, Project)` 是写项目名字段的唯一公开入口（public suspend，
     * 不带 `$intellij_platform_ide_impl` 后缀即非 internal），装饰写进去才活得过重算。
     */
    @Test
    fun `状态装饰写进项目名字段而不是直接盖标题`() {
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        assertTrue(
            "updateTitle 才写项目名字段，装饰才活得过平台重算",
            monitor.contains("updateTitle("),
        )
        assertFalse(
            "setFrameTitle 只盖 AWT 标题，切一次文件装饰就被冲掉",
            stripComments(monitor).contains("setFrameTitle("),
        )
    }

    /**
     * 平台没有隐藏文件名段的设置项：`fullPathsInWindowHeader` 只在全路径与短名之间切，
     * `ide.show.fileType.icon.in.titleBar` 管的是图标。唯一途径是覆写文件名段的生成端。
     *
     * 不能改用 `setFileTitle("")` 清空——平台每次 selectionChanged 都会用
     * `getFileTitleAsync` 的结果写回，清空会被立刻覆盖。
     */
    @Test
    fun `窗口标题不显示文件名段`() {
        val builder =
            source(
                "src/main/kotlin/com/github/izerui/imux/frame/AgentFrameTitleBuilder.kt",
            )

        assertTrue("同步与异步两个重载都要覆写，平台两条路径都会走", builder.contains("getFileTitle("))
        assertTrue(builder.contains("getFileTitleAsync("))
    }

    @Test
    fun `已打开标记覆盖已有与待绑定会话`() {
        val tree =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentSessionTree.kt",
            )

        assertTrue(tree.contains("data class PendingSession("))
        assertTrue(tree.contains("val target = model.pendingTarget(entry.pending, openTabs)"))
        assertTrue(tree.contains("opened = target != null && target in openTabs"))
        assertTrue(
            Regex(
                """is NodeData\.PendingSession ->\s*\{?\s*""" +
                    """sessionStatusIcon\(\s*running = false,\s*unread = false,\s*opened = data\.opened,?\s*\)""",
            ).containsMatchIn(tree),
        )
    }

    @Test
    fun `界面监听器绑定父级 Disposable`() {
        val terminalHost =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt",
            )
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )
        val factory =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentToolWindowFactory.kt",
            )

        assertTrue(terminalHost.contains("EventDispatcher"))
        assertTrue(terminalHost.contains("addListener(listener, parentDisposable)"))
        assertTrue(monitor.contains("EventDispatcher"))
        assertTrue(monitor.contains("addListener(listener, parentDisposable)"))
        assertTrue(factory.contains("content.setDisposer(contentDisposable)"))
    }

    @Test
    fun `终端交互使用终端与 Editor 官方事件`() {
        val editor =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt",
            )
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        assertTrue(editor.contains("keyEventsFlow.conflate().collect"))
        assertTrue(
            editor.indexOf("if (!monitor.isUnread(virtualFile.sessionKey)) return@collect") <
                editor.indexOf("withContext(Dispatchers.EDT)"),
        )
        assertFalse(editor.contains("keyEventsFlow.collect"))
        assertFalse(editor.contains("addInputInterceptor("))
        assertTrue(editor.contains("EditorMouseListener"))
        assertFalse(monitor.contains("addAWTEventListener"))
        assertFalse(monitor.contains("Toolkit.getDefaultToolkit()"))
    }

    @Test
    fun `终端创建仅为跨 262 detachTab 返回类型漂移使用受控反射`() {
        val terminalHost =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt",
            )
        val reporterScript =
            source(
                "src/main/kotlin/com/github/izerui/imux/launch/PiReporterScript.kt",
            )

        assertFalse(terminalHost.contains(".shouldAddToToolWindow("))
        assertTrue(terminalHost.contains("detachTabAcross262(manager, tab)"))
        assertTrue(
            terminalHost.contains(
                ".getMethod(\"detachTab\", TerminalToolWindowTab::class.java)",
            ),
        )
        assertFalse(terminalHost.contains("manager.detachTab(tab)"))
        assertFalse(terminalHost.contains("getDeclaredMethod("))
        assertTrue(terminalHost.contains("requestFocus(false)"))
        assertFalse(terminalHost.contains("deferSessionStartUntilUiShown"))
        assertFalse(reporterScript.contains("PluginManagerCore"))
        assertFalse(reporterScript.contains("PluginManager.getPlugin("))
        assertFalse(reporterScript.contains("getPluginByClass("))
        assertTrue(reporterScript.contains("PathManager.getPluginsDir()"))
    }

    @Test
    fun `项目服务使用注入的 CoroutineScope 调度扫描与界面更新`() {
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        assertTrue(monitor.contains("CoroutineScope"))
        assertTrue(monitor.contains("Dispatchers.IO"))
        assertTrue(monitor.contains("Dispatchers.EDT"))
        assertFalse(monitor.contains("executeOnPooledThread"))
        assertFalse(monitor.contains("ApplicationManager.getApplication().invokeLater"))
    }

    @Test
    fun `Action 使用 DumbAwareAction Presentation 与明确更新线程`() {
        val editor =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt",
            )
        val factory =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentToolWindowFactory.kt",
            )

        assertTrue(editor.contains("DumbAwareAction("))
        assertTrue(editor.contains("event.presentation.isEnabledAndVisible"))
        assertTrue(editor.contains("scrollButton?.update()"))
        assertTrue(editor.contains("override fun getActionUpdateThread(): ActionUpdateThread"))
        assertFalse(editor.contains("toolbarComponent.isVisible ="))
        assertTrue(factory.contains("DumbAwareAction"))
        assertTrue(factory.contains("ActionUpdateThread"))
    }

    @Test
    fun `焦点工具窗口颜色图标与快捷键使用平台 API`() {
        val editor =
            source(
                "src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt",
            )
        val factory =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentToolWindowFactory.kt",
            )
        val tree =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentSessionTree.kt",
            )

        assertTrue(editor.contains("IdeFocusManager"))
        assertTrue(factory.contains("IdeFocusManager"))
        assertFalse(editor.contains("requestFocusInWindow()"))
        assertFalse(factory.contains("requestFocusInWindow()"))
        assertTrue(factory.contains("SimpleToolWindowPanel"))
        assertTrue(factory.contains("setTitleActions("))
        assertTrue(factory.contains("toolWindowShown("))
        assertTrue(tree.contains("AllIcons.General.Modified"))
        assertTrue(tree.contains("AnimatedIcon.Default.INSTANCE"))
        assertTrue(tree.contains("AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED"))
        assertFalse(tree.contains("AllIcons.Nodes.RunnableMark"))
        assertTrue(tree.contains("CommonShortcuts.ENTER"))
        assertFalse(tree.contains("JBColor("))
        assertFalse(tree.contains("\"● \""))
        assertFalse(tree.contains("\"▶ \""))
    }

    /**
     * 单击/双击开关组件写好了，但只有 `setAdditionalGearActions(` 把它挂上齿轮菜单才生效。
     * 这一行一旦被误删，⋮ 菜单里的开关就消失，而现有单测依然全绿——编译器查不出、
     * 单测碰不到，只能在源码层面钉死这次挂载。
     */
    @Test
    fun `单击双击开关挂在工具窗口齿轮菜单上`() {
        val factory =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentToolWindowFactory.kt",
            )

        assertTrue(factory.contains("setAdditionalGearActions("))
        assertTrue(factory.contains("ToggleSingleClickAction()"))
        assertTrue(
            "ToggleAction.update 必须保留平台的 selected 状态同步",
            Regex(
                """override fun update\(event: AnActionEvent\) \{\s*""" +
                    """super\.update\(event\)\s*""" +
                    """event\.presentation\.text = ImuxBundle\.message\("action\.single\.click\.text"\)""",
            ).containsMatchIn(factory),
        )
    }

    /**
     * 工具窗口内容直到首次展开才创建。标题监听若绑在 contentDisposable 上，用户在首次
     * 展开前切换语言时，侧边栏标题收不到事件；之后展开也不会重放已经发生的变化。
     */
    @Test
    fun `工具窗口标题监听不依赖内容懒加载`() {
        val factory =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentToolWindowFactory.kt",
            )

        assertTrue(factory.contains("addLanguageListener(toolWindow.disposable)"))
        assertTrue(
            Regex(
                """override fun init\(toolWindow: ToolWindow\) \{[\s\S]*?""" +
                    """toolWindow\.stripeTitle = ImuxBundle\.message\("toolwindow\.title"\)[\s\S]*?""" +
                    """addLanguageListener\(toolWindow\.disposable\)""",
            ).containsMatchIn(factory),
        )
    }

    /**
     * 会话默认标题在扫描时已经物化为字符串。语言切换若只刷新窗口标题，树和已打开标签页
     * 会继续使用旧字符串；而扫描中的刷新请求若直接丢弃，这次切换可能永远没有补扫机会。
     */
    @Test
    fun `语言切换可靠重扫会话默认标题`() {
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        assertTrue(
            Regex(
                """addLanguageListener\(this\) \{\s*refresh\(\)\s*updateFrameTitle\(\)\s*}""",
            ).containsMatchIn(monitor),
        )
        assertTrue(monitor.contains("refreshRequested.set(true)"))
        assertTrue(monitor.contains("refreshRequested.getAndSet(false)"))
        assertTrue(
            "扫描结束前到达的刷新必须在 worker 复位后补接",
            monitor.contains("if (refreshRequested.get() && !project.isDisposed) startRefreshWorker()"),
        )
    }

    /**
     * 会话树的行高原先完全交给主题：`Tree` 不设 rowHeight，平台就去读当前 LaF 的
     * `Tree.rowHeight`。Islands（2026.2 默认主题）给的是 24，而不少第三方主题
     * ——例如 GitHub Dark Dimmed——的 `ui.Tree` 是空的，只能吃 Darcula 基线，
     * 于是同一份代码在开发沙箱里间距舒展、在装了主题的正式 IDE 里挤成一团。
     *
     * 行高是这个面板的产品要求（16px 图标上下各留 4px），不该随主题漂移，
     * 所以按 Islands 的 24 钉死。这条差异只在装了第三方主题的 IDE 里显形，
     * 单测起不了 LaF，只能在源码层面守住。
     */
    @Test
    fun `会话树行高固定不随主题漂移`() {
        val tree =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/AgentSessionTree.kt",
            )

        assertTrue(tree.contains("private const val ROW_HEIGHT = 24"))
        assertTrue(tree.contains("rowHeight = JBUI.scale(ROW_HEIGHT)"))
    }

    /**
     * 系统通知点下去要落到那个会话上，而不是只把 IDEA 叫醒。
     *
     * 原先调的是三参 [com.intellij.ui.SystemNotifications.notify]，点击回调整个没传——
     * 于是点它只等于激活 IDEA 应用，停在哪个窗口全看系统心情。多开项目窗口时最难受：
     * 人是被叫回来了，却停在别的项目上，还得自己翻。
     *
     * 平台其实给了四参重载：`MacOsNotifications` 生成 activationId 把 Runnable 存进映射，
     * 点击时经 NSUserNotificationCenter 的 delegate 取回执行。
     *
     * 光传回调还不够。`FileEditorManager.openFile` 与 `IdeFocusManager.requestFocusInProject`
     * 都只在项目**内部**调焦点，谁都不会把那个 JFrame 提到前台，所以回调里必须显式
     * `focusProjectWindow`。而回调来自 JNA 的原生线程，落到 EDT 才能碰 UI。
     *
     * 这条差异只在正式 IDE 里显形——单测起不了 NSUserNotificationCenter，
     * 只能在源码层面守住。
     */
    @Test
    fun `系统通知点击回到对应项目窗口并打开会话`() {
        val notifier =
            source(
                "src/main/kotlin/com/github/izerui/imux/turn/TurnNotifier.kt",
            )

        // 四参重载，末位的 trailing lambda 就是点击回调
        assertTrue(
            "系统通知要带点击回调，否则点了无处可去",
            notifier.contains("notify(GROUP_ID, subtitle, title) {"),
        )
        assertTrue(
            "项目内部的焦点调用提不动 JFrame，必须显式激活窗口",
            notifier.contains("ProjectUtil.focusProjectWindow(target, true)"),
        )
        // 回调由 JNA 原生线程发起，碰 UI 前必须回 EDT
        assertTrue(notifier.contains("invokeLater"))
    }

    /**
     * 同时挂着多条系统通知时，第二条起点下去必然毫无反应。
     *
     * 平台把点击回调存在应用级的 `MacOsNotifications.myCallbacksByActivationId` 里，
     * 而任意一条被点击时执行的 `cleanupDeliveredNotifications()` 清的是**整张表**
     * （`map.clear()`），不是它自己那条。于是点掉第一条之后其余全成死通知：
     * `map.remove` 取不到回调就静默 return，既不跳转、也不撤通知——撤通知的动作
     * 就在 `callback != null` 分支里面。症状是「点了没反应、通知还赖着，但有时候又好的」。
     *
     * 多开工程必然踩到：每个项目各发各的提醒，离开一会儿通知中心里就是好几条。
     * 单开一个工程通常只有一条，点它永远算「第一条」，所以一直看着正常——
     * 这也是为什么这个坑能长期藏着。
     *
     * 所以发新通知前必须先把已投递的撤掉，让能点的永远只有回调还在的那一条。
     * 平台没公开撤通知的入口（`removeDeliveredNotifications` 是私有静态方法），
     * 只能按平台自己的写法走 Foundation 调同一个 selector。
     *
     * 这条差异只在正式 IDE 的真实点击里显形，单测起不了 NSUserNotificationCenter，
     * 只能在源码层面守住。
     */
    @Test
    fun `发系统通知前撤掉已投递的那些`() {
        val notifier =
            source(
                "src/main/kotlin/com/github/izerui/imux/turn/TurnNotifier.kt",
            )

        // 撤旧必须发生在发新之前，否则刚发出的那条会被自己撤掉
        val dismissAt = notifier.indexOf("dismissDeliveredSystemNotifications()\n")
        val notifyAt = notifier.indexOf("notify(GROUP_ID, subtitle, title) {")
        assertTrue("必须先撤掉已投递的系统通知", dismissAt in 0 until notifyAt)

        // 走平台自己那套 Foundation 调用，别自己造 JNA
        assertTrue(
            notifier.contains(
                "Foundation.invoke(\"NSUserNotificationCenter\", \"defaultUserNotificationCenter\")",
            ),
        )
        assertTrue(notifier.contains("Foundation.invoke(center, \"removeAllDeliveredNotifications\")"))
        // 非 macOS 没有这套机制，进去就会炸
        assertTrue(notifier.contains("if (!SystemInfo.isMac) return"))
    }

    /**
     * 系统通知的点击回调被平台的应用级静态单例攥着
     * （`MacOsNotifications.myCallbacksByActivationId`，上限 32 条、满了才整体清空）。
     * 回调捕获了什么，什么就跟着一起留到那时——捕获 Project 等于把它连同
     * [com.github.izerui.imux.monitor.SessionMonitor]、`TerminalHost` 整条服务链
     * 钉在静态字段上，用户关掉项目也回收不了。
     *
     * 所以打开动作只能经无捕获的顶层函数引用传进去，回调本身只带走两个字符串，
     * Project 到点击那一刻才按 locationHash 现查。
     *
     * 改回就地写 lambda 会让泄漏悄悄回来：编译照过、单测照绿、界面行为也一模一样，
     * 只有堆里那份 Project 不肯走。只能在源码层面守住。
     */
    @Test
    fun `系统通知回调不捕获 Project 与服务实例`() {
        val notifier =
            source(
                "src/main/kotlin/com/github/izerui/imux/turn/TurnNotifier.kt",
            )
        val monitor =
            source(
                "src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt",
            )

        // 回调里认 locationHash，不认捕获来的 Project
        assertTrue(notifier.contains("val locationHash = project.locationHash"))
        assertTrue(notifier.contains("it.locationHash == locationHash"))
        // 打开动作由外部以 (Project, String) 传入，TurnNotifier 自己不持有服务
        assertTrue(notifier.contains("openSession: (Project, String) -> Unit"))

        // 顶层函数（无缩进声明）才没有捕获；挪进类里就成了带 this 的方法引用
        assertTrue(
            "打开动作必须是顶层函数，否则函数引用会捕获宿主实例",
            Regex(
                """(?m)^internal fun openSessionFromNotification\(\s*""" +
                    """project: Project,\s*sessionId: String,?\s*\)""",
            ).containsMatchIn(monitor),
        )
        assertTrue(monitor.contains("::openSessionFromNotification"))
    }

    @Test
    fun `relative time and duration use plugin message bundles`() {
        val relativeTime =
            source(
                "src/main/kotlin/com/github/izerui/imux/toolwindow/RelativeTime.kt",
            )
        val completionSubtitle =
            source(
                "src/main/kotlin/com/github/izerui/imux/turn/CompletionSubtitle.kt",
            )

        assertFalse(relativeTime.contains("DateFormatUtil.formatBetweenDates"))
        assertFalse(completionSubtitle.contains("NlsMessages.formatDuration"))
        assertTrue(relativeTime.contains("ImuxBundle.message"))
        assertTrue(completionSubtitle.contains("ImuxBundle.message"))
        assertTrue(completionSubtitle.contains("duration.elapsed"))
    }
}
