package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.PluginLanguage
import com.intellij.ide.DataManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.MutableProperty
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer

/** Application-level imux preferences. */
class ImuxSettingsConfigurable : BoundConfigurable("Imux") {
    override fun disposeUIResources() {
        ImuxSettings.getInstanceOrNull()?.clearPreviewLanguage()
        super.disposeUIResources()
    }

    override fun createPanel(): DialogPanel {
        val settings = ImuxSettings.getInstance()
        val agentCheckBoxes = mutableMapOf<AgentType, JBCheckBox>()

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
                row {
                    link(ImuxBundle.message("settings.sessions.terminal.font")) { event ->
                        val context = DataManager.getInstance().getDataContext(event.source as java.awt.Component)
                        val dialog = Settings.KEY.getData(context) ?: return@link
                        dialog.find("terminal")?.let { dialog.select(it) }
                    }
                }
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
            }
            group(ImuxBundle.message("settings.group.agents")) {
                AgentType.entries.forEach { agentType ->
                    row {
                        val cell = checkBox(agentType.displayName)
                        agentCheckBoxes[agentType] = cell.component
                        if (agentType == AgentType.CLAUDE) {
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
                    checkBox(ImuxBundle.message("settings.progress.nudge.enable"))
                        .bindSelected(settings.state::progressNudgeEnabled)
                        .comment(ImuxBundle.message("settings.progress.nudge.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            group(ImuxBundle.message("settings.group.peer.programming")) {
                row(ImuxBundle.message("settings.peer.max.rounds")) {
                    intTextField(1..50)
                        .bindIntText(settings.state::peerMaxRounds)
                        .comment(ImuxBundle.message("settings.peer.max.rounds.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row(ImuxBundle.message("settings.peer.default.partner")) {
                    comboBox(listOf<AgentType?>(null) + AgentType.entries, textListCellRenderer(ImuxBundle.message("settings.peer.default.partner.auto")) { it.displayName })
                        .bindItem(
                            { AgentType.entries.firstOrNull { it.cli == settings.state.peerDefaultPartner } },
                            { settings.state.peerDefaultPartner = it?.cli },
                        )
                        .comment(ImuxBundle.message("settings.peer.default.partner.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            group(ImuxBundle.message("settings.group.project.window")) {
                row {
                    checkBox(ImuxBundle.message("settings.project.new.agent.menu"))
                        .bindSelected(settings.state::showProjectNewAgentMenu)
                        .comment(ImuxBundle.message("settings.project.new.agent.menu.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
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

