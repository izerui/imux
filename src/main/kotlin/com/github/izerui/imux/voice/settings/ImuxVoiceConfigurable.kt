package com.github.izerui.imux.voice.settings

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.voice.DetectionResult
import com.github.izerui.imux.voice.NodeExecutable
import com.github.izerui.imux.voice.NodeRuntimeDetector
import com.github.izerui.imux.voice.SogouInstallation
import com.github.izerui.imux.voice.VoiceInstallationDetector
import com.github.izerui.imux.voice.VoiceSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.TextAccessor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.util.concurrent.atomic.AtomicInteger

/** Settings → Tools → Imux → Voice：开关、自动发送、Node 与搜狗安装路径检测。 */
class ImuxVoiceConfigurable : BoundConfigurable(ImuxBundle.message("voice.settings.displayName")) {
    // Node 与搜狗各自维护请求代次，避免两个检测互相作废；页面释放时一并失效。
    private val nodeGeneration = AtomicInteger()
    private val sogouGeneration = AtomicInteger()
    private var nodeStatus: JBLabel? = null
    private var sogouStatus: JBLabel? = null
    private var nodeField: TextAccessor? = null
    private var sogouField: TextAccessor? = null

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
                    nodeField =
                        textField()
                            .bindText({ settings.state.nodePath }, { v -> settings.update { it.copy(nodePath = v.trim()) } })
                            .align(AlignX.FILL)
                            .comment(
                                ImuxBundle.message("voice.settings.node.path.comment"),
                                maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                            ).component
                    button(ImuxBundle.message("voice.settings.detect")) { checkNode() }
                    nodeStatus = cell(JBLabel("")).component
                }
                row(ImuxBundle.message("voice.settings.sogou.path")) {
                    sogouField =
                        textFieldWithBrowseButton(
                            FileChooserDescriptorFactory.createSingleFolderDescriptor()
                                .withTitle(ImuxBundle.message("voice.settings.sogou.browse.title")),
                        ).bindText({ settings.state.sogouAppPath }, { v -> settings.update { it.copy(sogouAppPath = v.trim()) } })
                            .align(AlignX.FILL).component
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
        nodeGeneration.incrementAndGet()
        sogouGeneration.incrementAndGet()
        nodeStatus = null
        sogouStatus = null
        nodeField = null
        sogouField = null
        super.disposeUIResources()
    }

    private fun checkNode() {
        val token = nodeGeneration.incrementAndGet()
        // 检测输入框里当前的路径，而不是已保存值：用户填了新路径、还没 Apply 也能立刻验证。
        val configured = nodeField?.text?.trim().orEmpty()
        nodeStatus?.text = ImuxBundle.message("voice.settings.checking")
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = NodeRuntimeDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != nodeGeneration.get()) return@invokeLater
                    nodeStatus?.text = formatNode(result)
                },
                ModalityState.any(),
            )
        }
    }

    private fun checkSogou() {
        val token = sogouGeneration.incrementAndGet()
        val configured = sogouField?.text?.trim().orEmpty()
        sogouStatus?.text = ImuxBundle.message("voice.settings.checking")
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = VoiceInstallationDetector().detect(configured)
            ApplicationManager.getApplication().invokeLater(
                {
                    if (token != sogouGeneration.get()) return@invokeLater
                    sogouStatus?.text = formatSogou(result)
                },
                ModalityState.any(),
            )
        }
    }

    private fun formatNode(node: NodeExecutable?): String =
        when {
            node == null -> ImuxBundle.message("voice.settings.node.missing")
            node.version != null -> "${node.version} · ${node.path}"
            else -> node.path
        }

    private fun formatSogou(result: DetectionResult): String =
        when (result) {
            is DetectionResult.Found -> "${result.install.version} · ${result.install.appRoot}"
            is DetectionResult.Missing -> result.reason
        }
}
