package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.BrandDefaultButton
import com.github.izerui.imux.icons.BrandDialogHeader
import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.normalizeManualTitle
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.terminal.frontend.view.TerminalView
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.Job
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.Action
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

internal fun renameSessionTitleAction(
    project: Project,
    session: AgentSession,
): DumbAwareAction =
    object : DumbAwareAction(
        ImuxBundle.message("action.rename.title.text"),
        ImuxBundle.message("action.rename.title.description"),
        AllIcons.Actions.Edit,
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

        override fun update(event: AnActionEvent) {
            event.presentation.isEnabled = !SessionMonitor.getInstance(project).isRenamingTitle(session.id)
        }

        override fun actionPerformed(event: AnActionEvent) {
            promptRenameSessionTitle(project, session)
        }
    }

/**
 * 弹出以 CLI 存着的完整标题为初值的重命名框，确认后交给 [SessionMonitor.renameTitle] 写回 CLI。
 *
 * 初值不能用 [AgentSession.title]，原因见 [com.github.izerui.imux.session.storedTitle]。
 */
internal fun promptRenameSessionTitle(
    project: Project,
    session: AgentSession,
) {
    val monitor = SessionMonitor.getInstance(project)
    monitor.loadEditableTitle(session) { original ->
        val dialog = RenameSessionTitleDialog(project, session, original)
        if (dialog.showAndGet()) monitor.renameTitle(session, dialog.enteredTitle, original)
    }
}

/**
 * 手动输入与模型生成合在同一个框里：「自动生成」只把候选标题填进输入框，
 * 用户还可以再改，点保存才写回——生成得不满意不会悄悄覆盖原标题。框下的说明把这条规则写给用户看。
 *
 * 外观与会话信息、手机说明一致：顶部是这个会话智能体的品牌色头部，「保存」画成品牌色。
 * 「保存」仍是平台的默认按钮（回车、校验置灰、生成中置灰都照平台的来），只换了画法。
 */
private class RenameSessionTitleDialog(
    private val project: Project,
    private val session: AgentSession,
    original: String,
) : DialogWrapper(project) {
    private val titleField = JBTextField(original)
    private val generateButton =
        JButton(ImuxBundle.message("action.generate.title.text"), GENERATE_ICON).apply {
            toolTipText = ImuxBundle.message("action.generate.title.description")
            addActionListener { generate() }
            // 文字在「自动生成」与「生成中…」之间切换，宽度取两者较大的，旁边的输入框不跟着跳
            val idle = preferredSize
            text = ImuxBundle.message("action.generate.title.running")
            val busy = preferredSize
            text = ImuxBundle.message("action.generate.title.text")
            preferredSize = Dimension(maxOf(idle.width, busy.width), idle.height)
        }
    private val header =
        BrandDialogHeader(
            session.agentType,
            ImuxBundle.message("action.rename.title.text"),
            ImuxBundle.message("dialog.rename.title.subtitle", session.agentType.displayName),
        )
    private var generation: Job? = null

    val enteredTitle: String get() = titleField.text

    init {
        title = ImuxBundle.message("action.rename.title.text")
        setOKButtonText(ImuxBundle.message("dialog.rename.title.save"))
        // 关闭对话框即取消生成：CLI 进程随之被杀，结果也不会回填到已销毁的组件上。
        Disposer.register(disposable) { generation?.cancel() }
        init()
        initValidation()
    }

    override fun createCenterPanel(): JComponent =
        JPanel(BorderLayout()).apply {
            add(header, BorderLayout.NORTH)
            add(
                panel {
                    // 标签单独一行放在框上方；原来写成行标签时平台会自动关联，现在手动关联，读屏软件才念得出框的名字
                    row { label(ImuxBundle.message("dialog.rename.title.message")).applyToComponent { labelFor = titleField } }
                    row {
                        cell(titleField)
                            .columns(COLUMNS_LARGE)
                            .align(AlignX.FILL)
                            .resizableColumn()
                            .focused()
                        cell(generateButton)
                    }
                    row {
                        comment(
                            ImuxBundle.message(
                                "dialog.rename.title.hint",
                                session.agentType.displayName,
                                ImuxBundle.message("action.generate.title.text"),
                            ),
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                    }
                }.apply { border = JBUI.Borders.empty(14, 16, 16, 16) },
                BorderLayout.CENTER,
            )
        }

    /**
     * 「保存」画成这个会话智能体的品牌色（只有默认按钮会换，「取消」照平台样式）。
     * 换掉了平台建按钮的那一步，所以像平台一样把默认动作的按钮设成窗口默认按钮：回车才会触发保存，品牌色也只画在默认按钮上。
     * 平台那一步还会处理文字里的助记符「&」，这里两个按钮的文字都不带，省掉。
     */
    override fun createJButtonForAction(action: Action): JButton =
        BrandDefaultButton(action) { session.agentType }.also { button ->
            if (action.getValue(DEFAULT_ACTION) == true) rootPane?.defaultButton = button
        }

    /** 紧凑样式：内容区不加窗口内边距，头部色带才能贴着窗口左上角（与手机说明、先聊再做一致）。 */
    override fun getStyle(): DialogStyle = DialogStyle.COMPACT

    override fun getPreferredFocusedComponent(): JComponent = titleField

    override fun doValidate(): ValidationInfo? =
        if (normalizeManualTitle(titleField.text) == null) {
            ValidationInfo(ImuxBundle.message("dialog.rename.title.empty"), titleField)
        } else {
            null
        }

    private fun generate() {
        setGenerating(true)
        setErrorText(null)
        generation =
            SessionMonitor.getInstance(project).generateTitle(
                session,
                // 按钮回调跑在对话框的模态状态里，结果要回到同一个模态状态才能更新对话框
                ModalityState.current(),
            ) { result ->
                setGenerating(false)
                result
                    .onSuccess {
                        titleField.text = it
                        titleField.requestFocusInWindow()
                    }.onFailure {
                        setErrorText(
                            ImuxBundle.message(
                                "notification.title.failed",
                                it.message ?: ImuxBundle.message("notification.title.unknown.error"),
                            ),
                            generateButton,
                        )
                    }
            }
    }

    /** 生成中：按钮转圈并写「生成中…」，输入框和保存暂时置灰；结束后复原。 */
    private fun setGenerating(generating: Boolean) {
        generateButton.isEnabled = !generating
        generateButton.icon = if (generating) AnimatedIcon.Default.INSTANCE else GENERATE_ICON
        generateButton.disabledIcon = generateButton.icon
        generateButton.text =
            ImuxBundle.message(if (generating) "action.generate.title.running" else "action.generate.title.text")
        titleField.isEnabled = !generating
        isOKActionEnabled = !generating
    }

    private companion object {
        // 魔法棒：平台里语义为「自动生成 / 一键处理」的图标，比原来的「刷新」更贴近「让模型拟一个标题」
        val GENERATE_ICON: Icon = AllIcons.Diff.MagicResolve
    }
}

/** Adds session-title renaming (manual input or model generation) to the terminal content context menu. */
class RenameSessionTitleAction : DumbAwareAction() {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.text = ImuxBundle.message("action.rename.title.text")
        event.presentation.description = ImuxBundle.message("action.rename.title.description")
        event.presentation.icon = AllIcons.Actions.Edit
        val session = sourceSession(event)
        event.presentation.isEnabledAndVisible =
            session != null &&
                !SessionMonitor.getInstance(event.project!!).isRenamingTitle(session.id)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val session = sourceSession(event) ?: return
        promptRenameSessionTitle(event.project!!, session)
    }

    private fun sourceSession(event: AnActionEvent): AgentSession? {
        val project = event.project ?: return null
        val terminalView = event.getData(TerminalView.DATA_KEY) ?: return null
        val (_, sessionId) = TerminalHost.getInstance(project).sessionIdentityFor(terminalView) ?: return null
        return SessionMonitor.getInstance(project).model.sessionOf(sessionId)
    }
}
