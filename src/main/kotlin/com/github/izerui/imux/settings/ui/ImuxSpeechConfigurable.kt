package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.speech.Mp3AudioOut
import com.github.izerui.imux.speech.OpenAiSpeechSynthesizer
import com.github.izerui.imux.speech.SPEECH_VOICE_PRESETS
import com.github.izerui.imux.speech.SpeechFailure
import com.github.izerui.imux.speech.SpeechKeyStore
import com.github.izerui.imux.speech.SpeechRequest
import com.github.izerui.imux.speech.SpeechDefaults
import com.github.izerui.imux.speech.SpeechSettings
import com.github.izerui.imux.speech.effectiveSpeechKey
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JTextField

/**
 * Settings → Tools → Imux → 朗读。
 *
 * 语音服务的地址、Key、音色、语速，以及「只念最终回复」。Key 存系统凭据库，读写放后台线程。
 * 「试听」用页面上尚未应用的值合成一句话并播放，失败原因原样显示在按钮旁。
 */
class ImuxSpeechConfigurable : BoundConfigurable(ImuxBundle.message("speech.settings.displayName")) {
    private val keyField = JBPasswordField()
    private var loadedKey = ""
    private val testGeneration = AtomicInteger()

    override fun createPanel(): DialogPanel {
        val settings = SpeechSettings.getInstance()
        lateinit var endpointField: JTextField
        lateinit var voiceBox: ComboBox<String>
        lateinit var speedField: JTextField
        lateinit var testStatus: javax.swing.JLabel
        loadKey()

        return panel {
            row {
                comment(ImuxBundle.message("speech.settings.intro"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
            group(ImuxBundle.message("speech.settings.group.behavior")) {
                row {
                    checkBox(ImuxBundle.message("speech.settings.enable"))
                        .bindSelected({ settings.state.enabled }, { v -> settings.update { it.copy(enabled = v) } })
                        .comment(ImuxBundle.message("speech.settings.enable.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
                row {
                    checkBox(ImuxBundle.message("speech.settings.finalOnly"))
                        .bindSelected({ settings.state.finalOnly }, { v -> settings.update { it.copy(finalOnly = v) } })
                        .comment(ImuxBundle.message("speech.settings.finalOnly.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                }
            }
            group(ImuxBundle.message("speech.settings.group.service")) {
                row(ImuxBundle.message("speech.settings.endpoint")) {
                    endpointField =
                        textField()
                            .align(AlignX.FILL)
                            .bindText({ settings.state.endpoint }, { v -> settings.update { it.copy(endpoint = v.trim().ifBlank { SpeechDefaults.endpoint }) } })
                            .comment(ImuxBundle.message("speech.settings.endpoint.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                            .component
                }
                row(ImuxBundle.message("speech.settings.apiKey")) {
                    cell(keyField)
                        .align(AlignX.FILL)
                        .comment(ImuxBundle.message("speech.settings.apiKey.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                        .onIsModified { String(keyField.password) != loadedKey }
                        .onApply {
                            val key = String(keyField.password).trim()
                            loadedKey = key
                            ApplicationManager.getApplication().executeOnPooledThread { SpeechKeyStore.save(key) }
                        }.onReset { keyField.text = loadedKey }
                }
                row(ImuxBundle.message("speech.settings.voice")) {
                    voiceBox =
                        comboBox(SPEECH_VOICE_PRESETS)
                            .applyToComponent { isEditable = true }
                            .onReset { voiceBox.selectedItem = settings.state.voice }
                            .onIsModified { voiceOf(voiceBox) != settings.state.voice }
                            .onApply { voiceOf(voiceBox).let { v -> settings.update { it.copy(voice = v) } } }
                            .comment(ImuxBundle.message("speech.settings.voice.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                            .component
                    voiceBox.selectedItem = settings.state.voice
                }
                row(ImuxBundle.message("speech.settings.speed")) {
                    speedField =
                        textField()
                            .columns(com.intellij.ui.dsl.builder.COLUMNS_TINY)
                            .bindText({ formatSpeed(settings.state.speed) }, { v -> settings.update { it.copy(speed = parseSpeed(v)) } })
                            .comment(ImuxBundle.message("speech.settings.speed.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
                            .component
                }
                row {
                    button(ImuxBundle.message("speech.settings.test")) {
                        val request =
                            SpeechRequest(
                                endpoint = endpointField.text.trim().ifBlank { SpeechDefaults.endpoint },
                                apiKey = effectiveSpeechKey(String(keyField.password), endpointField.text.trim().ifBlank { SpeechDefaults.endpoint }),
                                voice = voiceOf(voiceBox),
                                speed = parseSpeed(speedField.text),
                            )
                        test(request, testStatus)
                    }
                    testStatus = label("").component.apply { foreground = UIUtil.getContextHelpForeground() }
                }
            }
        }
    }

    private fun loadKey() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val key = SpeechKeyStore.saved()
            ApplicationManager.getApplication().invokeLater({
                loadedKey = key
                keyField.text = key
            }, ModalityState.any())
        }
    }

    private fun test(
        request: SpeechRequest,
        status: javax.swing.JLabel,
    ) {
        val generation = testGeneration.incrementAndGet()
        status.text = ImuxBundle.message("speech.settings.test.running")
        ApplicationManager.getApplication().executeOnPooledThread {
            val result =
                try {
                    val mp3 = OpenAiSpeechSynthesizer({ request }).synthesize(ImuxBundle.message("speech.settings.test.sentence"))
                    Mp3AudioOut().play(mp3) { generation != testGeneration.get() }
                    ImuxBundle.message("speech.settings.test.ok")
                } catch (e: SpeechFailure) {
                    ImuxBundle.message("speech.notice.failed", e.message ?: "")
                } catch (e: Exception) {
                    // 服务回了不是 MP3 的内容时解码器会抛运行时异常：同样如实显示，不能停在「正在合成」
                    ImuxBundle.message("speech.notice.failed", e.message ?: e.javaClass.simpleName)
                }
            ApplicationManager.getApplication().invokeLater({
                if (generation == testGeneration.get()) status.text = result
            }, ModalityState.any())
        }
    }

    override fun disposeUIResources() {
        // 页面关掉时停止试听
        testGeneration.incrementAndGet()
        super.disposeUIResources()
    }

    private fun voiceOf(box: ComboBox<String>): String =
        (box.editor?.item ?: box.selectedItem)?.toString()?.trim()?.ifBlank { null } ?: SPEECH_VOICE_PRESETS.first()
}

internal fun formatSpeed(speed: Double): String = "%.1f".format(java.util.Locale.ROOT, speed)

/** 语速限制在服务端接受的 0.5–2.0；写错了按 1.0。 */
internal fun parseSpeed(text: String): Double = text.trim().toDoubleOrNull()?.takeIf { !it.isNaN() }?.coerceIn(0.5, 2.0) ?: 1.0
