package com.github.izerui.imux.voice

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

/**
 * 语音听写的应用级设置。与搜狗识别相关的路径、开关都在这里；
 * 持久化在独立的 imux-voice.xml，不与桥接设置混写。
 */
@Service(Service.Level.APP)
@State(name = "ImuxVoice", storages = [Storage("imux-voice.xml", roamingType = RoamingType.DISABLED)])
class VoiceSettings : SerializablePersistentStateComponent<VoiceSettingsState>(VoiceSettingsState()) {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(VoiceSettingsState) -> Unit>()

    fun addListener(listener: (VoiceSettingsState) -> Unit) { listeners.add(listener) }

    fun removeListener(listener: (VoiceSettingsState) -> Unit) { listeners.remove(listener) }

    fun update(transform: (VoiceSettingsState) -> VoiceSettingsState) {
        updateState { transform(it) }
        listeners.forEach { it(state) }
    }

    companion object {
        fun getInstance(): VoiceSettings = ApplicationManager.getApplication().getService(VoiceSettings::class.java)
    }
}

/**
 * @param nodePath 手动指定的 node 可执行文件；空串表示自动探测。
 * @param sogouAppPath 手动指定的搜狗语音助手 .app；空串表示自动探测。
 * @param autoSubmit 识别出的稳定句是否自动回车发送；默认只填入输入行。
 * @param copyToClipboardMode true 时识别结果不进终端，改写剪贴板。
 * @param lastWorkingVersion 上次成功识别所用的搜狗版本，用于检测其升级后提示。
 */
data class VoiceSettingsState(
    @JvmField val enabled: Boolean = true,
    @JvmField val nodePath: String = "",
    @JvmField val sogouAppPath: String = "",
    @JvmField val autoSubmit: Boolean = false,
    @JvmField val language: String = "zh-cmn-Hans-CN",
    @JvmField val copyToClipboardMode: Boolean = false,
    @JvmField val lastWorkingVersion: String = "",
)
