package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.ListEntry
import com.github.izerui.imux.settings.ImuxSettings
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListPopup
import com.intellij.openapi.util.Condition
import java.awt.Component
import java.time.Instant
import javax.swing.SwingConstants

/**
 * 「新建会话」的两种弹窗入口。
 *
 * - [show]：工具窗口「+」按钮下方的平台标准菜单。会话列表就在它下面，所以只列智能体，
 *   每项带数字编号、右侧灰字写厂商，上次用过的默认选中；末尾「管理智能体…」。
 * - [showCentered]：双击 ⌘ / Ctrl / Alt 在窗口正中弹出的启动器，见 [NewSessionLauncher]。
 *   那里不依附任何按钮、也看不到会话列表，所以做成「左栏列表 + 右栏预览」并列出最近会话。
 */
internal object NewSessionPopup {
    /** 上次选的智能体，用于默认选中。应用级：换工程后习惯不变；两个入口共用。 */
    private const val LAST_AGENT_KEY = "imux.newSession.lastAgent"

    /** Settings → Tools 下 imux 主设置页的显示名，与 plugin.xml 的 applicationConfigurable displayName 一致。 */
    private const val IMUX_SETTINGS_DISPLAY_NAME = "Imux"

    /** [anchor] 为 null 时（例如键盘触发，拿不到按钮组件）交给平台自己找位置。 */
    fun show(
        anchor: Component?,
        dataContext: DataContext,
        onChosen: (AgentType) -> Unit,
    ) {
        val popup = create(CommonDataKeys.PROJECT.getData(dataContext), dataContext, onChosen)
        if (anchor != null) {
            popup.showUnderneathOf(anchor)
        } else {
            popup.showInBestPositionFor(dataContext)
        }
    }

    /**
     * 显示在当前 IDE 窗口正中间。给双击 ⌘ / Alt 用：快捷键不依附任何按钮，
     * 跟着光标走的话位置每次都不一样，居中则每次都在同一处，与双击 Shift 的 Search Everywhere 一致。
     */
    fun showCentered(
        project: Project,
        onChosen: (AgentType) -> Unit,
    ) {
        val agents = enabledAgents()
        NewSessionLauncher.show(
            project = project,
            title = ImuxBundle.message("action.new.session.text"),
            content = launcherContent(agents, sessionsOf(project, agents), lastUsedAgent(), Instant.now()),
            onChosen = { agentType ->
                rememberLastUsed(agentType)
                onChosen(agentType)
            },
            onManage = { openSettings(project) },
        )
    }

    private fun create(
        project: Project?,
        dataContext: DataContext,
        onChosen: (AgentType) -> Unit,
    ): ListPopup {
        val agents = enabledAgents()
        val lastUsed = lastUsedAgent()?.takeIf { it in agents }
        val group =
            newSessionPopupGroup(
                agents = agents,
                lastUsed = lastUsed,
                onChosen = { agentType ->
                    rememberLastUsed(agentType)
                    onChosen(agentType)
                },
                onManage = { openSettings(project) },
            )
        val popup =
            JBPopupFactory.getInstance().createActionGroupPopup(
                null,
                group,
                dataContext,
                // 数字编号：1–9 直接选中执行；打字仍走快速搜索
                true,
                false,
                false,
                null,
                -1,
                Condition { it is AgentChoiceAction && it.agentType == lastUsed },
            )
        popup.setAdText(ImuxBundle.message("new.session.popup.hint"), SwingConstants.LEFT)
        return popup
    }

    private fun enabledAgents(): List<AgentType> = ImuxSettings.getInstance().enabledAgentTypes

    private fun lastUsedAgent(): AgentType? =
        PropertiesComponent.getInstance().getValue(LAST_AGENT_KEY)?.let { name ->
            AgentType.entries.firstOrNull { it.name == name }
        }

    private fun rememberLastUsed(agentType: AgentType) {
        PropertiesComponent.getInstance().setValue(LAST_AGENT_KEY, agentType.name)
    }

    /** 按显示名打开：工具窗口层不直接引用 settings.ui，见 PackageLayeringSourceTest。 */
    private fun openSettings(project: Project?) {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, IMUX_SETTINGS_DISPLAY_NAME)
    }

    /** 本工程里已启用智能体的全部会话。还在等首条消息的新会话没有标题和活动时间，不算。 */
    private fun sessionsOf(
        project: Project,
        agents: List<AgentType>,
    ): List<AgentSession> {
        val model = SessionMonitor.getInstance(project).model
        return agents.flatMap { model.entries(it) }.filterIsInstance<ListEntry.Existing>().map { it.session }
    }
}

/** 工具窗口「+」菜单的全部内容：智能体 → 分隔线 → 管理智能体。拆成纯函数供单测检查结构。 */
internal fun newSessionPopupGroup(
    agents: List<AgentType>,
    lastUsed: AgentType?,
    onChosen: (AgentType) -> Unit,
    onManage: () -> Unit,
): DefaultActionGroup =
    // 先拼好整张列表再交给构造函数：逐个 add() 会去查 ActionManager，纯单测里没有它
    DefaultActionGroup(
        buildList<AnAction> {
            agents.forEach { add(AgentChoiceAction(it, lastUsed = it == lastUsed, onChosen)) }
            add(Separator.create())
            add(ManageAgentsAction(onManage))
        },
    )

/** 每个 Agent 一项：标题是显示名，右侧灰字是厂商（上次用过的再注明），描述同为厂商名走状态栏提示。 */
internal fun agentActionGroup(
    agentTypes: List<AgentType> = AgentType.entries,
    onChosen: (AgentType) -> Unit,
): DefaultActionGroup = DefaultActionGroup(agentTypes.map { AgentChoiceAction(it, lastUsed = false, onChosen) })

internal class AgentChoiceAction(
    val agentType: AgentType,
    lastUsed: Boolean,
    private val onChosen: (AgentType) -> Unit,
) : DumbAwareAction(agentType.displayName, agentType.vendor, AgentIcons.forAgent(agentType)) {
    /** 菜单行右侧的灰字。 */
    val secondaryText: String =
        if (lastUsed) {
            ImuxBundle.message("new.session.popup.vendor.last.used", agentType.vendor)
        } else {
            agentType.vendor
        }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.putClientProperty(ActionUtil.SECONDARY_TEXT, secondaryText)
    }

    override fun actionPerformed(event: AnActionEvent) = perform()

    /** 选中后要做的事。与 [actionPerformed] 分开，单测不必构造平台事件就能验证。 */
    fun perform() = onChosen(agentType)
}

/** 末尾「管理智能体…」：打开 Settings → Tools → Imux，在那里勾选要显示的智能体。 */
internal class ManageAgentsAction(
    private val onManage: () -> Unit,
) : DumbAwareAction(ImuxBundle.message("new.session.popup.manage"), null, AllIcons.General.Settings) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(event: AnActionEvent) = perform()

    fun perform() = onManage()
}
