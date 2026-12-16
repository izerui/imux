package com.github.izerui.imux.voice

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.xmlb.annotations.OptionTag

/**
 * 这个系统上能不能语音听写：识别引擎是搜狗语音助手，它只有 macOS、Windows 版，Linux 上不可用。
 * 设置页的说明、下载引导和终端里的大麦克风按钮都按它判断，不各自再写一遍系统判断。
 */
internal val dictationSupportedOnThisPlatform: Boolean get() = !SystemInfo.isLinux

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
 * @param stopAfterSend 保留旧配置键；界面上的「持续听写」取反绑定。默认发送后停止，自动发送与手动回车都适用。
 * @param lastWorkingVersion 上次成功识别所用的搜狗版本，用于检测其升级后提示。
 * @param hoverButton 鼠标进终端时显示大麦克风按钮；默认开启。
 * @param hoverButtonX 大麦克风按钮被拖到的位置（中心在终端可放区域里的横向比例 0～1）；负数是没拖过、用默认位置（底部正中）。
 * @param hoverButtonY 同上，纵向比例。两个都在 0～1 才算拖过。
 */
data class VoiceSettingsState(
    // XML 持久化会跳过未标注的 final 字段；保留不可变状态，并显式声明原有配置键。
    @field:OptionTag @JvmField val enabled: Boolean = true,
    @field:OptionTag @JvmField val nodePath: String = "",
    @field:OptionTag @JvmField val sogouAppPath: String = "",
    @field:OptionTag @JvmField val autoSubmit: Boolean = true,
    @field:OptionTag @JvmField val autoSubmitDelaySeconds: Int = 3,
    @field:OptionTag @JvmField val stopAfterSend: Boolean = true,
    @field:OptionTag @JvmField val language: String = "zh-cmn-Hans-CN",
    @field:OptionTag @JvmField val lastWorkingVersion: String = "",
    @field:OptionTag @JvmField val hoverButton: Boolean = true,
    @field:OptionTag @JvmField val hoverButtonX: Double = -1.0,
    @field:OptionTag @JvmField val hoverButtonY: Double = -1.0,
) {
    /** 大麦克风按钮被拖到的位置；没拖过（或存的值不像样）时为 null，用默认位置。 */
    fun hoverButtonPosition(): com.github.izerui.imux.terminal.ShortcutPosition? =
        if (hoverButtonX in 0.0..1.0 && hoverButtonY in 0.0..1.0) com.github.izerui.imux.terminal.ShortcutPosition(hoverButtonX, hoverButtonY) else null

    /** 记下拖到的位置；null 是恢复默认位置。 */
    fun withHoverButtonPosition(position: com.github.izerui.imux.terminal.ShortcutPosition?): VoiceSettingsState =
        copy(hoverButtonX = position?.x ?: -1.0, hoverButtonY = position?.y ?: -1.0)
}
