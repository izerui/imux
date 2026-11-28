package com.github.izerui.imux.voice

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** 探测到的搜狗语音助手安装。[archNodeDir] 是当前 CPU 架构对应的 prebuilds 目录。 */
data class SogouInstallation(
    val appRoot: String,
    val version: String,
    val archNodeDir: String,
)

sealed interface DetectionResult {
    data class Found(val install: SogouInstallation) : DetectionResult

    data class Missing(val reason: String) : DetectionResult
}

/** 安装探测的可注入抽象，便于状态机用假实现测试。 */
fun interface VoiceInstallationSource {
    fun detect(configuredPath: String): DetectionResult
}

/**
 * 探测本机搜狗语音助手安装并校验识别所需的原生文件是否齐全。只读不复制。
 *
 * 结构真值来自 spike 实测（macOS arm64）：
 * `<app>/Contents/Resources/app.asar.unpacked/node_modules/@tencent/<pkg>/prebuilds/<arch>/@tencent+<pkg>.node`
 * 与 `<app>/Contents/Resources/BeaconAPI_Base.framework`。
 * Windows 布局按包内 win32-x64 产物推断，尚未真机验证，标记实验性（见设计文档第 4 节）。
 */
class VoiceInstallationDetector(
    os: String = System.getProperty("os.name"),
    private val arch: String = System.getProperty("os.arch"),
    private val home: String = System.getProperty("user.home"),
    private val exists: (String) -> Boolean = { File(it).exists() },
) : VoiceInstallationSource {
    private val osName = os.lowercase()
    private val mac: Boolean get() = osName.contains("mac")
    private val windows: Boolean get() = osName.contains("win")

    private val archDir: String =
        when {
            mac && arch in setOf("aarch64", "arm64") -> "darwin-arm64"
            mac -> "darwin-x64"
            windows -> "win32-x64"
            else -> ""
        }

    override fun detect(configuredPath: String): DetectionResult {
        if (!mac && !windows) {
            return DetectionResult.Missing("Linux 平台不支持语音听写：搜狗未提供 Linux 识别模块")
        }
        val appRoot = configuredPath.ifBlank { defaultAppRoot() }
        if (!exists(appRoot)) {
            return DetectionResult.Missing("未找到搜狗语音助手安装：$appRoot")
        }
        val resources = if (mac) "$appRoot/Contents/Resources" else "$appRoot/Resources"
        val tencent = "$resources/app.asar.unpacked/node_modules/@tencent"

        for (pkg in PACKAGES) {
            val nodeFile = "$tencent/$pkg/prebuilds/$archDir/@tencent+$pkg.node"
            if (!exists(nodeFile)) {
                return DetectionResult.Missing("搜狗安装中缺少识别文件：$nodeFile")
            }
        }
        if (mac) {
            val framework = "$resources/BeaconAPI_Base.framework/Versions/A/BeaconAPI_Base"
            if (!exists(framework)) {
                return DetectionResult.Missing("搜狗安装中缺少 BeaconAPI_Base.framework：$framework")
            }
        }
        // Windows 版本来源待真机核实（安装目录可能无 Info.plist），取不到就用 unknown。
        val version = if (mac) readMacVersion(appRoot) else null
        return DetectionResult.Found(
            SogouInstallation(
                appRoot = appRoot,
                version = version ?: "unknown",
                archNodeDir = "$tencent/sogou_native_nsrss_pc/prebuilds/$archDir",
            ),
        )
    }

    private fun defaultAppRoot(): String =
        if (mac) {
            "$home/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app"
        } else {
            // Windows 真实安装路径待真机核实（Task 10 真机清单）。
            "$home/AppData/Local/Sogou/SpeechAssistant/sogou_voice_assistant"
        }

    private fun readMacVersion(appRoot: String): String? = readPlistVersion("$appRoot/Contents/Info.plist")

    /** 从 plist XML 中取 CFBundleShortVersionString；格式异常或文件缺失返回 null。 */
    private fun readPlistVersion(plistPath: String): String? =
        try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isNamespaceAware = false
            }
            val doc = factory.newDocumentBuilder().parse(File(plistPath))
            val keys = doc.getElementsByTagName("key")
            for (i in 0 until keys.length) {
                val key = keys.item(i)
                if (key.textContent == "CFBundleShortVersionString") {
                    val next = key.nextSibling
                    val value = generateSequence(next) { it.nextSibling }.firstOrNull { it is Element } as? Element
                    return value?.textContent?.takeIf { it.isNotBlank() }
                }
            }
            null
        } catch (_: Exception) {
            null
        }

    companion object {
        private val PACKAGES =
            listOf(
                "sogou_native_nsrss_pc",
                "sogou_native_audio_pc",
                "sogou_native_util_pc",
            )
    }
}
