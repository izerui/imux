package com.github.izerui.imux.speech

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 朗读的应用级设置，持久化在独立的 imux-speech.xml。API Key 不落这个文件，存在系统凭据库（[SpeechKeyStore]）。
 */
@Service(Service.Level.APP)
@State(name = "ImuxSpeech", storages = [Storage("imux-speech.xml", roamingType = RoamingType.DISABLED)])
class SpeechSettings : SerializablePersistentStateComponent<SpeechSettingsState>(SpeechSettingsState()) {
    private val listeners = CopyOnWriteArrayList<(SpeechSettingsState) -> Unit>()

    fun addListener(listener: (SpeechSettingsState) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (SpeechSettingsState) -> Unit) {
        listeners.remove(listener)
    }

    /** 修改并通知监听者；值没变时不通知。监听者在调用线程上收到回调。 */
    fun update(transform: (SpeechSettingsState) -> SpeechSettingsState) {
        val before = state
        val after = updateState { transform(it) }
        if (after != before) listeners.forEach { it(after) }
    }

    companion object {
        fun getInstance(): SpeechSettings = ApplicationManager.getApplication().getService(SpeechSettings::class.java)
    }
}

/**
 * @param enabled 功能总开关：关掉后会话右上角不显示喇叭按钮，正在念的也停下。
 * @param endpoint OpenAI 兼容语音服务的地址，`https://host/v1` 或 `https://host` 均可。默认是打包时注入的
 *   [SpeechDefaults.endpoint]（源码里不写死）；没有注入时为空，开启朗读后第一次要念时如实提示「没有设置语音服务地址」。
 * @param voice 音色；open-tts 认微软音色名（如 zh-CN-XiaoxiaoNeural）与 OpenAI 别名（alloy、nova……）。
 * @param speed 语速 0.5–2.0。
 * @param finalOnly 只念每一轮的最终回复；默认关闭，AI 写下一段就念一段。
 */
data class SpeechSettingsState(
    @JvmField val enabled: Boolean = true,
    @JvmField val endpoint: String = SpeechDefaults.endpoint,
    @JvmField val voice: String = DEFAULT_SPEECH_VOICE,
    @JvmField val speed: Double = 1.0,
    @JvmField val finalOnly: Boolean = false,
)

const val DEFAULT_SPEECH_VOICE = "zh-CN-XiaoxiaoNeural"

/** 常用音色，设置页的下拉候选；也可以手填其它音色名。 */
val SPEECH_VOICE_PRESETS =
    listOf(
        "zh-CN-XiaoxiaoNeural",
        "zh-CN-YunxiNeural",
        "zh-CN-XiaoyiNeural",
        "zh-CN-YunjianNeural",
        "zh-TW-HsiaoChenNeural",
        "en-US-AriaNeural",
        "en-US-GuyNeural",
        "ja-JP-NanamiNeural",
    )

/**
 * 语音服务的 API Key，存在 IDE 的系统凭据库（macOS 钥匙串 / Windows 凭据管理器 / KeePass）。
 * 读写可能阻塞，勿在 EDT 调用。
 */
object SpeechKeyStore {
    private val attributes get() = CredentialAttributes(generateServiceName("imux speech", "apiKey"))

    /** 用户存的 Key；没有时为空串。 */
    fun saved(): String = PasswordSafe.instance.getPassword(attributes).orEmpty().trim()

    /** 实际要带的 Key：自己存的优先；没存时只对默认服务带默认 Key，不把它发给别家服务。 */
    fun effective(endpoint: String): String = effectiveSpeechKey(saved(), endpoint)

    fun save(key: String) {
        PasswordSafe.instance.setPassword(attributes, key.trim().ifBlank { null })
    }
}

/**
 * 默认语音服务：打包时由 build.gradle.kts 的 generateSpeechDefaults 从本机不进仓库的文件注入到
 * `imux/speech-defaults.properties`。源码里不写死地址与 Key，公开仓库里因此没有它们；没有注入时两项都是空串。
 */
object SpeechDefaults {
    private val values: java.util.Properties by lazy {
        java.util.Properties().apply {
            SpeechDefaults::class.java.getResourceAsStream("/imux/speech-defaults.properties")?.use { load(it) }
        }
    }

    val endpoint: String get() = values.getProperty("endpoint").orEmpty().trim()

    internal val apiKey: String get() = values.getProperty("apiKey").orEmpty().trim()
}

/** 自己存的 Key 优先；没存时，只有请求发往默认服务才带默认 Key。 */
internal fun effectiveSpeechKey(
    saved: String,
    endpoint: String,
    defaultEndpoint: String = SpeechDefaults.endpoint,
    defaultKey: String = SpeechDefaults.apiKey,
): String =
    saved.trim().ifBlank {
        if (defaultEndpoint.isNotBlank() && endpoint.isNotBlank() && speechUrl(endpoint) == speechUrl(defaultEndpoint)) defaultKey else ""
    }
