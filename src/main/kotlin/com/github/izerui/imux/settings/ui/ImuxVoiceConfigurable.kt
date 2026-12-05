package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.voice.engine.DetectionResult
import com.github.izerui.imux.voice.engine.NodeRuntimeDetector
import com.github.izerui.imux.voice.engine.VoiceInstallationDetector
import com.github.izerui.imux.voice.VoiceSettings
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.keymap.impl.ui.KeymapPanel
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Cell
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.MutableProperty
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.selected
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JCheckBox
import javax.swing.text.JTextComponent

/**
 * Settings → Tools → Imux → 语音听写。
 *
 * 采用纵向详情列表（参考系统设置）：听写行为是开关行，识别引擎是“状态 + 详情”，
 * 检测结果在控件下方独占一行、等宽换行显示完整路径，窄窗口也不会被裁切。
 */
class ImuxVoiceConfigurable : BoundConfigurable(ImuxBundle.message("voice.settings.displayName")) {
    // Node 与搜狗各自维护请求代次，互不覆盖；页面释放时一并失效。
    private val nodeGeneration = AtomicInteger()
    private val sogouGeneration = AtomicInteger()

    private var nodeStatus: JBLabel? = null
    private var sogouStatus: JBLabel? = null
    private var nodePath: JBLabel? = null
    private var sogouPath: JBLabel? = null
    private var nodeField: JTextComponent? = null
    private var sogouField: JTextComponent? = null
    private var sogouInstallRow: Row? = null
    private var continuousBox: Cell<JCheckBox>? = null
    private var settingsListener: ((com.github.izerui.imux.voice.VoiceSettingsState) -> Unit)? = null

    override fun createPanel(): DialogPanel {
        val settings = VoiceSettings.getInstance()
        lateinit var autoSubmitToggle: Cell<JCheckBox>

        return panel {
            row {
                comment(ImuxBundle.message("voice.settings.intro"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
            if (SystemInfo.isLinux) {
                row {
                    comment(
                        ImuxBundle.message("voice.settings.linux.unsupported"),
                        maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }
            if (SystemInfo.isWindows) {
                row {
                    comment(
                        ImuxBundle.message("voice.settings.windows.experimental"),
                        maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }

            group(ImuxBundle.message("voice.settings.group.dictation")) {
                row {
                    checkBox(ImuxBundle.message("voice.settings.enable"))
                        .bindSelected({ settings.state.enabled }, { v -> settings.update { it.copy(enabled = v) } })
                        .comment(
                            ImuxBundle.message("voice.settings.enable.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    autoSubmitToggle =
                        checkBox(ImuxBundle.message("voice.settings.autosubmit"))
                            .bindSelected({ settings.state.autoSubmit }, { v -> settings.update { it.copy(autoSubmit = v) } })
                            .comment(
                                ImuxBundle.message("voice.settings.autosubmit.comment"),
                                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                            )
                }
                // 停顿时长只在自动发送时起作用：关掉自动发送就整行藏起，缩进表明从属于上一项
                indent {
                    row(ImuxBundle.message("voice.settings.autosubmit.delay")) {
                        intTextField(0..10)
                            .bindIntText(
                                MutableProperty(
                                    { settings.state.autoSubmitDelaySeconds },
                                    { v -> settings.update { it.copy(autoSubmitDelaySeconds = v) } },
                                ),
                            ).comment(
                                ImuxBundle.message("voice.settings.autosubmit.delay.comment"),
                                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }.visibleIf(autoSubmitToggle.selected)
                }
                // 与「说完自动发送」平级：自动发出或自己按回车发出，都按这一项决定是否停止录音
                row {
                    continuousBox = checkBox(ImuxBundle.message("voice.settings.continuous"))
                        .bindSelected({ !settings.state.stopAfterSend }, { v -> settings.update { it.copy(stopAfterSend = !v) } })
                        .comment(
                            ImuxBundle.message("voice.settings.continuous.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row(ImuxBundle.message("voice.settings.shortcut.label")) {
                    link(ImuxBundle.message("voice.settings.shortcut.configure")) {
                        openVoiceShortcutSettings(it.source as Component)
                    }.comment(
                        ImuxBundle.message("voice.settings.shortcut.comment"),
                        maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }

            group(ImuxBundle.message("voice.settings.group.runtime")) {
                engineRows(
                    title = ImuxBundle.message("voice.settings.node.name"),
                    hint = ImuxBundle.message("voice.settings.node.path.comment"),
                    fieldRef = { nodeField = it },
                    statusRef = { nodeStatus = it },
                    pathRef = { nodePath = it },
                    savedPath = { settings.state.nodePath },
                    onPathChange = { v -> settings.update { it.copy(nodePath = v.trim()) } },
                    onDetect = ::checkNode,
                )
                engineRows(
                    title = ImuxBundle.message("voice.settings.sogou.name"),
                    hint = ImuxBundle.message("voice.settings.sogou.path.comment"),
                    fieldRef = { sogouField = it },
                    statusRef = { sogouStatus = it },
                    pathRef = { sogouPath = it },
                    savedPath = { settings.state.sogouAppPath },
                    onPathChange = { v -> settings.update { it.copy(sogouAppPath = v.trim()) } },
                    onDetect = ::checkSogou,
                    browse = true,
                )
                // 没找到搜狗时才出现：说明要装什么、去哪装、装完怎么让组件落地。
                sogouInstallRow =
                    row("") {
                        browserLink(ImuxBundle.message("voice.settings.sogou.install.link"), sogouDownloadUrl())
                            .comment(
                                ImuxBundle.message("voice.settings.sogou.install.hint"),
                                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }.visible(false)
            }

            row {
                comment(ImuxBundle.message("voice.settings.privacy"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
        }.also {
            checkNode()
            checkSogou()
            watchContinuousDictation(settings)
        }
    }

    /**
     * 设置页开着时「持续听写」可能被 AI 或手机改掉（continuous_dictation 工具）。复选框停在旧值的话，会因为
     * 与当前值不一致被判为已修改，点 OK 就把刚改的偏好写回旧值；所以只在这一项真的变了时把复选框改成新值。
     */
    private fun watchContinuousDictation(settings: VoiceSettings) {
        var shownStopAfterSend = settings.state.stopAfterSend
        val listener: (com.github.izerui.imux.voice.VoiceSettingsState) -> Unit = listener@{ state ->
            if (state.stopAfterSend == shownStopAfterSend) return@listener
            shownStopAfterSend = state.stopAfterSend
            ApplicationManager.getApplication().invokeLater({
                continuousBox?.component?.isSelected = !state.stopAfterSend
            }, ModalityState.any())
        }
        settingsListener = listener
        settings.addListener(listener)
    }

    /**
     * 一个识别引擎占三行：标题/说明/手动路径输入、检测按钮、状态与完整路径。
     * 状态与路径放在按钮下面独占区域，避免长路径横向溢出。
     */
    private fun com.intellij.ui.dsl.builder.Panel.engineRows(
        title: String,
        hint: String,
        fieldRef: (JTextComponent) -> Unit,
        statusRef: (JBLabel) -> Unit,
        pathRef: (JBLabel) -> Unit,
        savedPath: () -> String,
        onPathChange: (String) -> Unit,
        onDetect: () -> Unit,
        browse: Boolean = false,
    ) {
        row(title) {
            comment(hint, maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
        }
        row("") {
            if (browse) {
                fieldRef(
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFolderDescriptor()
                            .withTitle(ImuxBundle.message("voice.settings.sogou.browse.title")),
                    ).bindText(savedPath, onPathChange)
                        .align(AlignX.FILL)
                        .component.textField,
                )
            } else {
                fieldRef(
                    textField()
                        .bindText(savedPath, onPathChange)
                        .align(AlignX.FILL)
                        .component,
                )
            }
            button(ImuxBundle.message("voice.settings.detect")) { onDetect() }
        }
        row("") {
            val status = JBLabel("")
            statusRef(status)
            cell(status)
        }
        row("") {
            val path = JBLabel("")
            // 平台的辅助说明文字：小号字跟随 IDE 字号设置，颜色跟随明暗主题
            path.font = JBUI.Fonts.smallFont()
            path.foreground = UIUtil.getContextHelpForeground()
            pathRef(path)
            cell(path).align(AlignX.FILL)
        }
    }

    override fun disposeUIResources() {
        nodeGeneration.incrementAndGet()
        sogouGeneration.incrementAndGet()
        nodeStatus = null
        sogouStatus = null
        nodePath = null
        sogouPath = null
        nodeField = null
        sogouField = null
        sogouInstallRow = null
        settingsListener?.let { VoiceSettings.getInstance().removeListener(it) }
        settingsListener = null
        continuousBox = null
        super.disposeUIResources()
    }

    private fun checkNode() {
        val token = nodeGeneration.incrementAndGet()
        nodeStatus?.text = ImuxBundle.message("voice.settings.checking")
        nodePath?.text = ""
        val configured = nodeField?.text?.trim().orEmpty()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = NodeRuntimeDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != nodeGeneration.get()) return@invokeLater
                    if (result != null) {
                        nodeStatus?.text = ImuxBundle.message("voice.settings.node.ready", result.version ?: "?")
                        nodePath?.text = result.path
                    } else {
                        nodeStatus?.text = ImuxBundle.message("voice.settings.node.missing")
                    }
                },
                ModalityState.any(),
            )
        }
    }

    private fun checkSogou() {
        val token = sogouGeneration.incrementAndGet()
        sogouStatus?.text = ImuxBundle.message("voice.settings.checking")
        sogouPath?.text = ""
        val configured = sogouField?.text?.trim().orEmpty()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = VoiceInstallationDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != sogouGeneration.get()) return@invokeLater
                    when (result) {
                        is DetectionResult.Found -> {
                            sogouStatus?.text = ImuxBundle.message("voice.settings.sogou.ready", result.install.version ?: "?")
                            sogouPath?.text = result.install.appRoot
                            sogouInstallRow?.visible(false)
                        }
                        is DetectionResult.Missing -> {
                            sogouStatus?.text = result.reason
                            // Linux 上搜狗没有识别引擎，装了也没用，不引导下载。
                            sogouInstallRow?.visible(!SystemInfo.isLinux)
                        }
                    }
                },
                ModalityState.any(),
            )
        }
    }
}

/** 搜狗输入法官方下载页：语音助手是输入法的语音组件，不单独提供下载。 */
internal fun sogouDownloadUrl(windows: Boolean = SystemInfo.isWindows): String =
    if (windows) "https://pinyin.sogou.com/" else "https://pinyin.sogou.com/mac/"

private fun openVoiceShortcutSettings(source: Component) {
    val context = DataManager.getInstance().getDataContext(source)
    val settings = Settings.KEY.getData(context)
    val keymap = settings?.find(KeymapPanel::class.java)
    if (settings != null && keymap != null) {
        // 复用当前设置窗口，保留尚未应用的修改；select 的回调不保证 UI 已初始化。
        settings.select(keymap).doWhenDone {
            settings.getConfigurableWithInitializedUiComponent("preferences.keymap", true)
            clearVoiceKeymapFilters(keymap)
            keymap.selectAction("imux.VoiceDictation")
        }
    } else {
        ShowSettingsUtil.getInstance().showSettingsDialog(CommonDataKeys.PROJECT.getData(context), KeymapPanel::class.java) {
            it.selectAction("imux.VoiceDictation")
        }
    }
}

private fun clearVoiceKeymapFilters(keymap: KeymapPanel) {
    // showOption 只清文字与按键筛选。262 的 KeymapEdit 工具栏以警告图标表示系统
    // 冲突筛选；复用它的原生 ToggleAction，不依赖内部文案类或私有字段。
    // 每次跳转现查，不保存组件或监听器；动作组包含当前隐藏的冲突筛选按钮。
    val context = DataManager.getInstance().getDataContext(keymap)
    UIUtil.uiTraverser(keymap)
        .filter(ActionToolbar::class.java)
        .filter { it.place == "KeymapEdit" }
        .mapNotNull { it.actionGroup as? DefaultActionGroup }
        .flatMap { it.childActionsOrStubs.asIterable() }
        .filterIsInstance<ToggleAction>()
        .filter { it.templatePresentation.icon == AllIcons.General.ShowWarning }
        .forEach { action ->
            val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
            if (action.isSelected(event)) action.setSelected(event, false)
        }
    keymap.showOption("")
}
