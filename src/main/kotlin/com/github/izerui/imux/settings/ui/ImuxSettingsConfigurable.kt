package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.NEW_AGENT_SESSION_ACTION_ID
import com.github.izerui.imux.activeShortcutText
import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.keepalive.KEEPALIVE_AUTO_HOURS
import com.github.izerui.imux.keepalive.KEEPALIVE_AUTO_MINUTES
import com.github.izerui.imux.keepalive.KEEPALIVE_DEFAULT_AUTO_HOURS
import com.github.izerui.imux.keepalive.KEEPALIVE_DEFAULT_MIN_TOKENS
import com.github.izerui.imux.keepalive.KEEPALIVE_MIN_TOKENS
import com.github.izerui.imux.keepalive.keepaliveMinTokensText
import com.github.izerui.imux.keepalive.durationText
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.settings.ToolCallDisplay
import com.intellij.ide.DataManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.keymap.Keymap
import com.intellij.openapi.keymap.KeymapManagerListener
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.MutableProperty
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.dsl.builder.selected
import javax.swing.JLabel

/** Application-level imux preferences. */
class ImuxSettingsConfigurable : BoundConfigurable("Imux") {
    override fun disposeUIResources() {
        ImuxSettings.getInstanceOrNull()?.clearPreviewLanguage()
        super.disposeUIResources()
    }

    override fun createPanel(): DialogPanel {
        val settings = ImuxSettings.getInstance()
        val agentCheckBoxes = mutableMapOf<AgentType, JBCheckBox>()
        var newSessionShortcut: JLabel? = null

        // 设置窗口里切页不会重新加载这一页：在 Keymap 改了新建会话的快捷键并应用后，靠平台的键位变更事件刷新这行文字。
        // 订阅挂在本页的 disposable 上（平台在 createPanel 之前建好、disposeUIResources 时注销），页面关了就撤。
        disposable?.let { pageDisposable ->
            ApplicationManager.getApplication().messageBus.connect(pageDisposable).subscribe(
                KeymapManagerListener.TOPIC,
                object : KeymapManagerListener {
                    override fun activeKeymapChanged(keymap: Keymap?) = refreshShortcut()

                    override fun shortcutChanged(keymap: Keymap, actionId: String, fromSettings: Boolean) {
                        if (actionId == NEW_SESSION_ACTION_ID) refreshShortcut()
                    }

                    override fun shortcutsChanged(keymap: Keymap, actionIds: Collection<String>, fromSettings: Boolean) {
                        if (NEW_SESSION_ACTION_ID in actionIds) refreshShortcut()
                    }

                    private fun refreshShortcut() {
                        ApplicationManager.getApplication().invokeLater(
                            { newSessionShortcut?.text = newSessionShortcutText() },
                            ModalityState.any(),
                        )
                    }
                },
            )
        }

        return panel {
            row(ImuxBundle.message("settings.interface.language")) {
                comboBox(PluginLanguage.entries).bindItem(
                    { settings.language },
                    { language -> language?.let { applyLanguageSelection(settings, it) } },
                ).applyToComponent {
                    addActionListener {
                        val newLang = selectedItem as? PluginLanguage ?: return@addActionListener
                        settings.setPreviewLanguage(newLang)
                    }
                }
                comment(ImuxBundle.message("settings.interface.language.comment"))
            }
            group(ImuxBundle.message("settings.group.sessions")) {
                buttonsGroup(ImuxBundle.message("settings.open.session")) {
                    row {
                        radioButton(ImuxBundle.message("settings.open.session.single.click"), true)
                        radioButton(ImuxBundle.message("settings.open.session.double.click"), false)
                    }
                }.bind(
                    MutableProperty(
                        { settings.state.openWithSingleClick },
                        { settings.state.openWithSingleClick = it },
                    ),
                    Boolean::class.javaObjectType,
                )
                row {
                    checkBox(ImuxBundle.message("settings.confirm.before.closing.session"))
                        .bindSelected(settings.state::confirmBeforeClosingSession)
                        .comment(ImuxBundle.message("settings.confirm.before.closing.session.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                // 新建会话的两个入口放在一起：双击快捷键（只在 Keymap 里能改，这里给个直达链接）和 Project 视图的「新建」菜单
                row(ImuxBundle.message("settings.sessions.new.shortcut")) {
                    newSessionShortcut = label(newSessionShortcutText()).component
                    link(ImuxBundle.message("settings.sessions.new.shortcut.configure")) { event ->
                        openShortcutSettings(event.source as java.awt.Component, NEW_SESSION_ACTION_ID)
                    }
                }.rowComment(ImuxBundle.message("settings.sessions.new.shortcut.comment"))
                row {
                    checkBox(ImuxBundle.message("settings.project.new.agent.menu"))
                        .bindSelected(settings.state::showProjectNewAgentMenu)
                        .comment(ImuxBundle.message("settings.project.new.agent.menu.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                // 字号归终端设置管，这里只给个直达链接，排在 imux 自己的选项之后
                row {
                    link(ImuxBundle.message("settings.sessions.terminal.font")) { event ->
                        val context = DataManager.getInstance().getDataContext(event.source as java.awt.Component)
                        val dialog = Settings.KEY.getData(context) ?: return@link
                        dialog.find("terminal")?.let { dialog.select(it) }
                    }
                }
            }
            group(ImuxBundle.message("settings.group.agents")) {
                AgentType.entries.forEach { agentType ->
                    row {
                        val cell = checkBox(agentType.displayName)
                        agentCheckBoxes[agentType] = cell.component
                        // 当前平台不能用的家：置灰、不勾，旁边写明（只有 Windows 有这种情况）
                        if (!settings.availableHere(agentType)) {
                            cell.enabled(false)
                            cell.comment(ImuxBundle.message("settings.agents.unavailable.windows"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                        }
                        // 「至少启用一个」的校验挂在第一个复选框上即可，不是 Claude 专属
                        if (agentType == AgentType.entries.first()) {
                            cell.validationOnApply {
                                if (agentCheckBoxes.values.none(JBCheckBox::isSelected)) {
                                    error(ImuxBundle.message("settings.agents.validation"))
                                } else {
                                    null
                                }
                            }
                        }
                    }
                }
                row {
                    comment(ImuxBundle.message("settings.available.agents.comment"))
                }
            }
            // 回复引导词与副驾驶提示词都不开放编辑，始终用随插件更新、跟随界面语言的默认版本。
            group(ImuxBundle.message("settings.group.reply.style")) {
                row {
                    checkBox(ImuxBundle.message("settings.reply.plain.enable"))
                        .bindSelected(settings.state::plainReplyEnabled)
                        .comment(ImuxBundle.message("settings.reply.plain.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    checkBox(ImuxBundle.message("settings.fix.root.cause.enable"))
                        .bindSelected(settings.state::rootCauseFixEnabled)
                        .comment(ImuxBundle.message("settings.fix.root.cause.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    checkBox(ImuxBundle.message("settings.progress.nudge.enable"))
                        .bindSelected(settings.state::progressNudgeEnabled)
                        .comment(ImuxBundle.message("settings.progress.nudge.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            // 只改终端里怎么显示，不改 AI 收到什么、做什么（折叠附带的「用途说明按界面语言写」是为显示服务的）
            group(ImuxBundle.message("settings.group.display")) {
                row(ImuxBundle.message("settings.fold.tool.calls.label")) {
                    comboBox(ToolCallDisplay.entries, textListCellRenderer("") {
                        when (it) {
                            ToolCallDisplay.ORIGINAL -> ImuxBundle.message("settings.fold.tool.calls.original")
                            ToolCallDisplay.FOLD -> ImuxBundle.message("settings.fold.tool.calls.fold")
                            ToolCallDisplay.HIDE -> ImuxBundle.message("settings.fold.tool.calls.hide")
                        }
                    })
                        .bindItem({ settings.state.toolCallDisplay }, { mode -> mode?.let { settings.state.toolCallDisplay = it } })
                        .comment(ImuxBundle.message("settings.fold.tool.calls.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    checkBox(ImuxBundle.message("settings.cache.reminder.enable"))
                        .bindSelected(settings.state::promptCacheReminderEnabled)
                        .comment(ImuxBundle.message("settings.cache.reminder.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            // 缓存保温：花钱续缓存的行为，和上面显示缓存倒计时的小表分开放
            group(ImuxBundle.message("settings.group.keepalive")) {
                // Claude Code、Freehand 会话每轮做完后自动保温一段时间（默认开）；按缓存档位各有一个默认时长，
                // 和保温按钮下拉里这一档的时长对应。按钮上手动选的时长优先，手动关掉的会话不再自动开。
                lateinit var auto: Cell<JBCheckBox>
                row {
                    auto = checkBox(ImuxBundle.message("settings.keepalive.auto"))
                        .bindSelected(settings.state::cacheKeepaliveAutoEnabled)
                        .comment(ImuxBundle.message("settings.keepalive.auto.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                indent {
                    row(ImuxBundle.message("settings.keepalive.auto.fiveMinutes")) {
                        comboBox(KEEPALIVE_AUTO_MINUTES, textListCellRenderer("") { durationText(java.time.Duration.ofMinutes(it.toLong())) })
                            .bindItem({ settings.state.cacheKeepaliveAutoMinutes }, { settings.state.cacheKeepaliveAutoMinutes = it ?: 30 })
                    }.enabledIf(auto.selected)
                    row(ImuxBundle.message("settings.keepalive.auto.oneHour")) {
                        comboBox(KEEPALIVE_AUTO_HOURS, textListCellRenderer("") { durationText(java.time.Duration.ofHours(it.toLong())) })
                            .bindItem(
                                { settings.state.cacheKeepaliveAutoHours },
                                { settings.state.cacheKeepaliveAutoHours = it ?: KEEPALIVE_DEFAULT_AUTO_HOURS },
                            )
                    }.enabledIf(auto.selected)
                }
                // 上下文小于起步值不保温：自动的和按钮上选的都按它判断，没达到时按钮悬停写明。
                row(ImuxBundle.message("settings.keepalive.minTokens")) {
                    comboBox(KEEPALIVE_MIN_TOKENS, textListCellRenderer("") { keepaliveMinTokensText(it) })
                        .bindItem({ settings.state.cacheKeepaliveMinTokens }, { settings.state.cacheKeepaliveMinTokens = it ?: KEEPALIVE_DEFAULT_MIN_TOKENS })
                        .comment(ImuxBundle.message("settings.keepalive.minTokens.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                // 保温到期时压缩：回来只需重建摘要；压缩会丢细节，默认关。按钮悬停说明里写明是否会压缩。
                row {
                    checkBox(ImuxBundle.message("settings.keepalive.compactAtEnd"))
                        .bindSelected(settings.state::cacheKeepaliveCompactAtEnd)
                        .comment(ImuxBundle.message("settings.keepalive.compactAtEnd.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            group(ImuxBundle.message("settings.group.peer.programming")) {
                row(ImuxBundle.message("settings.peer.max.rounds")) {
                    intTextField(1..50)
                        .bindIntText(settings.state::peerMaxRounds)
                        .comment(ImuxBundle.message("settings.peer.max.rounds.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row(ImuxBundle.message("settings.peer.default.partner")) {
                    comboBox(listOf<AgentType?>(null) + AgentType.entries.filter(settings::availableHere), textListCellRenderer(ImuxBundle.message("settings.peer.default.partner.auto")) { it.displayName })
                        .bindItem(
                            { AgentType.entries.firstOrNull { it.cli == settings.state.peerDefaultPartner } },
                            { settings.state.peerDefaultPartner = it?.cli },
                        )
                        .comment(ImuxBundle.message("settings.peer.default.partner.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            // 桌面监视器只有 macOS 版（desktop/macos），其他系统上不显示这一组，免得给出下不了用的安装包。
            if (SystemInfo.isMac) {
                group(ImuxBundle.message("settings.group.desktop.monitor")) {
                    row {
                        comment(ImuxBundle.message("settings.desktop.monitor.comment"))
                    }
                    row {
                        browserLink(ImuxBundle.message("settings.desktop.monitor.download"), DESKTOP_MONITOR_DMG_URL)
                        browserLink(ImuxBundle.message("settings.desktop.monitor.release"), DESKTOP_MONITOR_RELEASE_URL)
                    }
                }
            }

            onReset {
                agentCheckBoxes.forEach { (agentType, checkBox) ->
                    checkBox.isSelected = agentType in settings.enabledAgentTypes
                }
                settings.clearPreviewLanguage()
            }
            onIsModified {
                selectedAgentTypes(agentCheckBoxes) != settings.enabledAgentTypes.toSet()
            }
            onApply {
                settings.setEnabledAgentTypes(selectedAgentTypes(agentCheckBoxes))
            }
        }
    }
}

/** 双击 ⌘ / Ctrl / Alt 新建会话的动作，见 plugin.xml 的 imux.NewAgentSession。 */
internal const val NEW_SESSION_ACTION_ID = NEW_AGENT_SESSION_ACTION_ID

private fun newSessionShortcutText(): String =
    activeShortcutText(NEW_SESSION_ACTION_ID) ?: ImuxBundle.message("settings.sessions.new.shortcut.none")

/**
 * 桌面监视器的固定下载地址：`.github/workflows/desktop-macos.yml` 每次把 `desktop-latest` 这个 tag 挪到最新提交，
 * 并替换发布页里的 dmg，所以地址不变。README 与 docs/guide.md 用的是同一组地址。
 */
internal const val DESKTOP_MONITOR_RELEASE_URL = "https://github.com/izerui/imux/releases/tag/desktop-latest"
internal const val DESKTOP_MONITOR_DMG_URL = "https://github.com/izerui/imux/releases/download/desktop-latest/ImuxMonitor.dmg"

/** UI DSL 会在每次 Apply 时调用 setter；未改语言时不能把自动检测结果写成显式偏好。 */
internal fun applyLanguageSelection(
    settings: ImuxSettings,
    language: PluginLanguage,
) {
    if (settings.state.languageId == null && settings.language == language) return
    settings.setLanguage(language)
}

private fun selectedAgentTypes(agentCheckBoxes: Map<AgentType, JBCheckBox>): Set<AgentType> =
    agentCheckBoxes.filterValues(JBCheckBox::isSelected).keys

