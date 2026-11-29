package com.github.izerui.imux.voice.settings

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.voice.DetectionResult
import com.github.izerui.imux.voice.NodeRuntimeDetector
import com.github.izerui.imux.voice.VoiceInstallationDetector
import com.github.izerui.imux.voice.VoiceSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.util.concurrent.atomic.AtomicInteger

/** Settings → Tools → Imux → Voice：开关、自动发送、Node 与搜狗安装路径检测。 */
class ImuxVoiceConfigurable : BoundConfigurable(ImuxBundle.message("voice.settings.displayName")) {
    private val checkGeneration = AtomicInteger()
    private var nodeStatus: JBLabel? = null
    private var sogouStatus: JBLabel? = null

    override fun createPanel(): DialogPanel {
        val settings = VoiceSettings.getInstance()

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
            group(ImuxBundle.message("voice.settings.group.general")) {
                row {
                    button(ImuxBundle.message("voice.settings.shortcut.configure")) {
                        com.intellij.openapi.options.ShowSettingsUtil.getInstance().showSettingsDialog(null, "preferences.keymap")
                    }.comment(ImuxBundle.message("voice.settings.shortcut.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    checkBox(ImuxBundle.message("voice.settings.enable"))
                        .bindSelected({ settings.state.enabled }, { v -> settings.update { it.copy(enabled = v) } })
                        .comment(
                            ImuxBundle.message("voice.settings.enable.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    checkBox(ImuxBundle.message("voice.settings.autosubmit"))
                        .bindSelected({ settings.state.autoSubmit }, { v -> settings.update { it.copy(autoSubmit = v) } })
                        .comment(
                            ImuxBundle.message("voice.settings.autosubmit.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    checkBox(ImuxBundle.message("voice.settings.clipboard"))
                        .bindSelected(
                            { settings.state.copyToClipboardMode },
                            { v -> settings.update { it.copy(copyToClipboardMode = v) } },
                        ).comment(
                            ImuxBundle.message("voice.settings.clipboard.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
            }
            group(ImuxBundle.message("voice.settings.group.runtime")) {
                row(ImuxBundle.message("voice.settings.node.path")) {
                    textField()
                        .bindText({ settings.state.nodePath }, { v -> settings.update { it.copy(nodePath = v.trim()) } })
                        .align(AlignX.FILL)
                        .comment(
                            ImuxBundle.message("voice.settings.node.path.comment"),
                            maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                        )
                    button(ImuxBundle.message("voice.settings.detect")) { checkNode() }
                    nodeStatus = cell(JBLabel("")).component
                }
                row(ImuxBundle.message("voice.settings.sogou.path")) {
                    textFieldWithBrowseButton(
                        FileChooserDescriptorFactory.createSingleFolderDescriptor()
                            .withTitle(ImuxBundle.message("voice.settings.sogou.browse.title")),
                    ).bindText({ settings.state.sogouAppPath }, { v -> settings.update { it.copy(sogouAppPath = v.trim()) } })
                        .align(AlignX.FILL)
                    button(ImuxBundle.message("voice.settings.detect")) { checkSogou() }
                    sogouStatus = cell(JBLabel("")).component
                }
            }
        }.also {
            // 打开设置页时给一版现状，但不阻塞界面
            checkNode()
            checkSogou()
        }
    }

    override fun disposeUIResources() {
        checkGeneration.incrementAndGet()
        nodeStatus = null
        sogouStatus = null
        super.disposeUIResources()
    }

    private fun checkNode() {
        val token = checkGeneration.incrementAndGet()
        nodeStatus?.text = ImuxBundle.message("voice.settings.checking")
        val configured = VoiceSettings.getInstance().state.nodePath
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = NodeRuntimeDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != checkGeneration.get()) return@invokeLater
                    nodeStatus?.text =
                        if (result != null) {
                            ImuxBundle.message("voice.settings.node.found", result.version ?: "?")
                        } else {
                            ImuxBundle.message("voice.settings.node.missing")
                        }
                },
                ModalityState.any(),
            )
        }
    }

    private fun checkSogou() {
        val token = checkGeneration.incrementAndGet()
        sogouStatus?.text = ImuxBundle.message("voice.settings.checking")
        val configured = VoiceSettings.getInstance().state.sogouAppPath
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = VoiceInstallationDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != checkGeneration.get()) return@invokeLater
                    sogouStatus?.text =
                        when (result) {
                            is DetectionResult.Found ->
                                ImuxBundle.message("voice.settings.sogou.found", result.install.version)
                            is DetectionResult.Missing ->
                                ImuxBundle.message("voice.settings.sogou.missing", result.reason)
                        }
                },
                ModalityState.any(),
            )
        }
    }
}
