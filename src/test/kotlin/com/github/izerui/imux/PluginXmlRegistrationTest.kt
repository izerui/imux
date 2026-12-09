package com.github.izerui.imux

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 守住「写了扩展点实现类却忘记在 plugin.xml 注册」这个坑。
 *
 * 真实故障：AgentTerminalFileEditorProvider 类写好了但没注册，导致没有任何 provider
 * 接受 AgentTerminalVirtualFile；FileEditorManagerImpl.openFileImpl 发现该文件没有
 * 可用编辑器后当场调用 closeFile，表现为「标签页一闪而过」。
 *
 * 这类错误编译器查不出来、单元测试也碰不到，只能靠断言注册内容本身。
 */
class PluginXmlRegistrationTest {
    private val pluginXml: String by lazy {
        val file = File("src/main/resources/META-INF/plugin.xml")
        assertTrue("找不到 plugin.xml：${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `注册了终端编辑器的 FileEditorProvider`() {
        assertTrue(
            "plugin.xml 未注册 AgentTerminalFileEditorProvider，" +
                "会导致会话标签页打开后立即被平台关闭",
            pluginXml.contains("com.github.izerui.imux.terminal.AgentTerminalFileEditorProvider"),
        )
        assertTrue("注册应使用 fileEditorProvider 扩展点", pluginXml.contains("<fileEditorProvider"))
    }

    @Test
    fun `注册了终端标签标题提供器`() {
        assertTrue(
            "动态标签标题必须由 EditorTabTitleProvider 提供，不能重命名只读虚拟文件",
            pluginXml.contains("com.github.izerui.imux.terminal.AgentTerminalTabTitleProvider"),
        )
        assertTrue(
            "注册应使用 editorTabTitleProvider 扩展点",
            pluginXml.contains("<editorTabTitleProvider"),
        )
    }

    @Test
    fun `注册了终端标签图标提供器`() {
        assertTrue(
            "plugin.xml 未注册 AgentTerminalFileIconProvider，终端标签页不会显示 Agent 图标",
            pluginXml.contains("com.github.izerui.imux.terminal.AgentTerminalFileIconProvider"),
        )
        assertTrue("注册应使用 fileIconProvider 扩展点", pluginXml.contains("<fileIconProvider"))
    }

    @Test
    fun `注册了会话关闭前检查器`() {
        assertTrue(
            "用户关闭会话标签前必须经过 AgentSessionPreCloseCheck",
            pluginXml.contains("com.github.izerui.imux.terminal.AgentSessionPreCloseCheck"),
        )
        assertTrue(
            "关闭确认应使用平台的 virtualFilePreCloseCheck 扩展点",
            pluginXml.contains("<virtualFilePreCloseCheck"),
        )
    }

    @Test
    fun `注册了左侧工具窗口`() {
        assertTrue(
            "plugin.xml 未注册 AgentToolWindowFactory",
            pluginXml.contains("com.github.izerui.imux.toolwindow.AgentToolWindowFactory"),
        )
        assertTrue("工具窗口应停靠在左侧", pluginXml.contains("anchor=\"left\""))
    }

    /**
     * 窗口标题的未读与运行中数量靠覆盖平台的 FrameTitleBuilder 实现。这个覆盖只在
     * plugin.xml 里存在，类写好了却没注册的话平台照用原实现，标题一切正常，
     * 编译与单测都发现不了。
     */
    @Test
    fun `覆盖了平台的窗口标题构建器`() {
        assertTrue(
            "plugin.xml 未注册 AgentFrameTitleBuilder，窗口标题不会出现未读与运行中数量",
            pluginXml.contains("com.github.izerui.imux.frame.AgentFrameTitleBuilder"),
        )
        assertTrue(
            "必须声明 overrides=\"true\"，否则平台会因服务重复注册而报错",
            pluginXml.contains("serviceInterface=\"com.intellij.openapi.wm.impl.FrameTitleBuilder\"") &&
                pluginXml.contains("overrides=\"true\""),
        )
    }

    @Test
    fun `注册了项目启动活动`() {
        // 工具窗口的内容是懒加载的：监听若只在 createToolWindowContent 里启动，
        // 从没展开过 imux 面板的项目就一条轮次完成提醒都收不到，而用户不会察觉。
        assertTrue(
            "plugin.xml 未注册 ImuxStartupActivity，" +
                "未展开过工具窗口的项目将收不到任何会话完成提醒",
            pluginXml.contains("com.github.izerui.imux.monitor.ImuxStartupActivity"),
        )
        assertTrue("注册应使用 postStartupActivity 扩展点", pluginXml.contains("<postStartupActivity"))
    }

    @Test
    fun `声明了对终端插件的依赖`() {
        assertTrue(
            "终端 API 来自捆绑的 terminal 插件，必须声明依赖",
            pluginXml.contains("<depends>org.jetbrains.plugins.terminal</depends>"),
        )
    }

    @Test
    fun `IDEA MCP 设置注册为 Imux 独立子页`() {
        assertTrue(
            pluginXml.contains("""instance="com.github.izerui.imux.settings.ui.ImuxIdeaMcpConfigurable""""),
        )
        assertTrue(
            pluginXml.contains("""id="com.github.izerui.imux.settings.ideaMcp"""") &&
                pluginXml.contains("""parentId="com.github.izerui.imux.settings""""),
        )
    }

    @Test
    fun `plugin xml 引用的本地实现类都必须存在`() {
        val classNames =
            Regex(
                """(?:implementation|class|factoryClass)="(com\.github\.izerui\.imux\.[^"]+)"""",
            ).findAll(pluginXml).map { it.groupValues[1] }.toList()
        val missing =
            classNames.filterNot { className ->
                File("src/main/kotlin/${className.replace('.', '/')}.kt").exists()
            }

        assertTrue(
            "plugin.xml 引用了不存在的实现类；若它覆盖平台 action，会连平台原 action 一起移除：" +
                missing.joinToString(prefix = "\n"),
            missing.isEmpty(),
        )
    }

    @Test
    fun `会话复制动作注册到终端正文右键菜单`() {
        assertTrue(
            "终端正文右键菜单必须包含会话类型与 id 的复制动作",
            pluginXml.contains(
                """class="com.github.izerui.imux.terminal.CopySessionIdentityAction"""",
            ) &&
                pluginXml.contains(
                    """group-id="Terminal.ReworkedTerminalContextMenu"""",
                ),
        )
    }

    @Test
    fun `会话重命名动作注册到终端正文右键菜单`() {
        val action =
            pluginXml.substringAfter("""id="imux.RenameSessionTitle"""", "").substringBefore("</action>")
        assertTrue(
            "终端正文右键菜单必须能手动重命名会话标题",
            action.contains("""class="com.github.izerui.imux.terminal.RenameSessionTitleAction"""") &&
                action.contains("""group-id="Terminal.ReworkedTerminalContextMenu""""),
        )
    }

    @Test
    fun `会话轨迹只从右上角面板进入，另注册了面板切换动作`() {
        assertFalse(
            "右键菜单不再有「会话轨迹」，统一从会话标签页右上角面板进入",
            pluginXml.contains("""id="imux.ProgressOverview"""") || pluginXml.contains("ProgressOverviewAction"),
        )
        val toggle =
            pluginXml.substringAfter("""id="imux.ToggleSessionTrail"""", "").substringBefore("/>")
        assertTrue(
            "面板切换动作应注册，供用户在 Keymap 中绑定快捷键",
            toggle.contains("""class="com.github.izerui.imux.terminal.ToggleSessionTrailAction""""),
        )
        assertFalse("不预设快捷键，避免与终端或 CLI 冲突", toggle.contains("keyboard-shortcut"))
    }

    @Test
    fun `独立的标题重新生成动作已并入重命名框`() {
        assertFalse(
            "自动生成只是重命名框里的按钮，不再单独注册一个右键菜单项",
            pluginXml.contains("RegenerateSessionTitle"),
        )
    }

    @Test
    fun `会话交接动作注册到终端正文右键菜单`() {
        assertTrue(
            "终端正文右键菜单必须包含交给其他 Agent 继续工作的动作",
            pluginXml.contains(
                """class="com.github.izerui.imux.terminal.HandoffSessionActionGroup"""",
            ) &&
                Regex(
                    """<group\s+[^>]*id="imux\.HandoffSession"[^>]*popup="true"""",
                ).containsMatchIn(pluginXml) &&
                pluginXml.contains(
                    """group-id="Terminal.ReworkedTerminalContextMenu"""",
                ),
        )
    }

    @Test
    fun `项目新建菜单注册了 AI 智能体分组`() {
        assertTrue(
            "Project 新建菜单必须包含可展开的 AI 智能体分组",
            pluginXml.contains(
                """class="com.github.izerui.imux.toolwindow.ProjectNewAgentActionGroup"""",
            ) &&
                Regex(
                    """<group\s+[^>]*id="imux\.ProjectNewAgent"[^>]*popup="true"""",
                ).containsMatchIn(pluginXml) &&
                pluginXml.contains("""group-id="NewGroup"""),
        )
    }

    @Test
    fun `注册了应用级 Imux 设置页`() {
        assertTrue(
            "独立语言偏好必须能从 Settings | Tools | Imux 修改",
            pluginXml.contains("<applicationConfigurable") &&
                pluginXml.contains("com.github.izerui.imux.settings.ui.ImuxSettingsConfigurable") &&
                pluginXml.contains("parentId=\"tools\"") &&
                pluginXml.contains("displayName=\"Imux\""),
        )
    }

    @Test
    fun `注册了语音听写子页`() {
        assertTrue(
            "语音听写设置必须挂在 Imux 设置页下，否则用户找不到入口",
            pluginXml.contains("com.github.izerui.imux.settings.ui.ImuxVoiceConfigurable") &&
                pluginXml.contains("""id="com.github.izerui.imux.settings.voice"""") &&
                pluginXml.contains("""parentId="com.github.izerui.imux.settings""""),
        )
    }

    @Test
    fun `注册了 LSP 体检子页`() {
        assertTrue(
            "LSP 体检必须挂在 Imux 设置页下，否则用户找不到入口",
            pluginXml.contains("com.github.izerui.imux.settings.ui.ImuxLspConfigurable") &&
                pluginXml.contains("parentId=\"com.github.izerui.imux.settings\"") &&
                pluginXml.contains("key=\"settings.lsp.displayName\""),
        )
    }

    @Test
    fun `注册了 pi 会话上报的 HTTP 接收端`() {
        assertTrue(
            "缺了注册，pi 扩展报上来的会话切换没人接收，标签页不会跟随",
            pluginXml.contains("""<httpRequestHandler implementation="com.github.izerui.imux.monitor.PiSessionReportHandler"/>"""),
        )
    }

    @Test
    fun `右上角图标组已有的功能不再重复注册到右键菜单`() {
        listOf(
            "imux.PeerProgramming" to "PeerProgrammingActionGroup",
            "imux.ReviewOnce" to "ReviewOnceAction",
            "imux.ClarifyRequirement" to "ClarifyRequirementAction",
            "imux.bridge.ConnectToPhone" to "ConnectToPhoneGroup",
        ).forEach { (id, clazz) ->
            assertFalse(
                "结对编程、审查一次、先聊再做、连接手机统一从会话标签页右上角图标组进入，右键不应再有 $id",
                pluginXml.contains("""id="$id"""") || pluginXml.contains(clazz),
            )
        }
    }

    @Test
    fun `注册了新版本提醒的通知组和启动活动`() {
        assertTrue(
            "缺少 imux.update 通知组，发通知时 getNotificationGroup 会拿到 null",
            pluginXml.contains("<notificationGroup id=\"imux.update\" displayType=\"BALLOON\"/>"),
        )
        assertTrue(
            "未注册 UpdateReminderActivity，新版本检查永远不会启动",
            pluginXml.contains("com.github.izerui.imux.update.UpdateReminderActivity"),
        )
    }

    @Test
    fun `插件描述符合官方结构校验规则`() {
        val description =
            Regex(
                """<description><!\[CDATA\[(.*?)]\]></description>""",
                RegexOption.DOT_MATCHES_ALL,
            ).find(pluginXml)?.groupValues?.get(1)?.trim().orEmpty()

        assertTrue("插件描述必须至少包含 40 个字符", description.length >= 40)
        assertTrue(
            "插件描述必须以拉丁字符开头",
            description.firstOrNull()?.let { it in 'A'..'Z' || it in 'a'..'z' } == true,
        )
    }
}
