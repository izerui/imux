package com.github.izerui.imux.voice

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.annotations.OptionTag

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

    /**
     * 修改并通知监听者；值没变时不通知。监听者在调用线程上收到回调（可能是桥的 IO 线程），
     * 需要碰界面的监听者自行切到 EDT。
     */
    fun update(transform: (VoiceSettingsState) -> VoiceSettingsState) {
        val before = state
        val after = updateState { transform(it) }
        if (after != before) listeners.forEach { it(after) }
    }

    companion object {
        fun getInstance(): VoiceSettings = ApplicationManager.getApplication().getService(VoiceSettings::class.java)
    }
}

/**
 * @param nodePath 手动指定的 node 可执行文件；空串表示自动探测。
 * @param sogouAppPath 手动指定的搜狗语音助手 .app；空串表示自动探测。
 * @param autoSubmit 识别出的稳定句是否自动回车发送；默认开启。
 * @param autoSubmitDelaySeconds 自动发送前等待多久没有新句子，留出补充、改口的时间；0 表示不等待，识别出一句就放进并回车。
 * @param stopAfterSend 消息发出后是否停止录音（只听写一次）；自动发送与用户手动按回车发送都适用。默认关闭，发送后继续聆听。
 * @param lastWorkingVersion 上次成功识别所用的搜狗版本，用于检测其升级后提示。
 */
data class VoiceSettingsState(
    // XML 持久化会跳过未标注的 final 字段；保留不可变状态，并显式声明原有配置键。
    @field:OptionTag @JvmField val enabled: Boolean = true,
    @field:OptionTag @JvmField val nodePath: String = "",
    @field:OptionTag @JvmField val sogouAppPath: String = "",
    @field:OptionTag @JvmField val autoSubmit: Boolean = true,
    @field:OptionTag @JvmField val autoSubmitDelaySeconds: Int = 3,
    @field:OptionTag @JvmField val stopAfterSend: Boolean = false,
    @field:OptionTag @JvmField val language: String = "zh-cmn-Hans-CN",
    @field:OptionTag @JvmField val lastWorkingVersion: String = "",
)
