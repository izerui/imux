package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VoiceInstallationDetectorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val nodeFileNames =
        listOf(
            "@tencent+sogou_native_nsrss_pc.node",
            "@tencent+sogou_native_audio_pc.node",
            "@tencent+sogou_native_util_pc.node",
        )

    /** 在 root 下造一个 macOS 形态的搜狗 .app；[arch] 控制放 arm64 还是 x64 的二进制。 */
    private fun makeMacApp(root: File, arch: String = "darwin-arm64", withFramework: Boolean = true, skipNode: String? = null): File {
        val app = File(root, "sogou_voice_assistant.app")
        val tencent = File(app, "Contents/Resources/app.asar.unpacked/node_modules/@tencent")
        for (pkg in listOf("sogou_native_nsrss_pc", "sogou_native_audio_pc", "sogou_native_util_pc")) {
            val fileName = "@tencent+$pkg.node"
            if (skipNode == fileName) continue
            val dir = File(tencent, "$pkg/prebuilds/$arch")
            dir.mkdirs()
            File(dir, fileName).writeText("binary")
        }
        if (withFramework) {
            val fw = File(app, "Contents/Resources/BeaconAPI_Base.framework/Versions/A")
            fw.mkdirs()
            File(fw, "BeaconAPI_Base").writeText("fw")
        }
        File(app, "Contents").mkdirs()
        File(app, "Contents/Info.plist").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0"><dict>
              <key>CFBundleShortVersionString</key><string>1.0.12</string>
            </dict></plist>
            """.trimIndent(),
        )
        return app
    }

    private fun detector(os: String = "Mac OS X", arch: String = "aarch64", home: File = tmp.root) =
        VoiceInstallationDetector(os = os, arch = arch, home = home.absolutePath)

    @Test
    fun `默认位置存在完整结构时返回 Found 并读出版本`() {
        val app = makeMacApp(File(tmp.root, "Library/Application Support/Sogou/SpeechAssistant"))
        val result = detector().detect("")
        assertTrue(result.toString(), result is DetectionResult.Found)
        val found = result as DetectionResult.Found
        assertEquals(app.absolutePath, found.install.appRoot)
        assertEquals("1.0.12", found.install.version)
        assertTrue(found.install.archNodeDir.endsWith("darwin-arm64"))
    }

    @Test
    fun `手动指定路径优先于默认位置`() {
        // 默认位置故意不放任何东西
        val custom = makeMacApp(File(tmp.root, "elsewhere"))
        val result = detector().detect(custom.absolutePath)
        assertTrue(result is DetectionResult.Found)
        assertEquals(custom.absolutePath, (result as DetectionResult.Found).install.appRoot)
    }

    @Test
    fun `缺少识别模块时返回 Missing 且原因包含具体缺失文件名`() {
        makeMacApp(
            File(tmp.root, "Library/Application Support/Sogou/SpeechAssistant"),
            skipNode = "@tencent+sogou_native_nsrss_pc.node",
        )
        val result = detector().detect("")
        assertTrue(result is DetectionResult.Missing)
        val reason = (result as DetectionResult.Missing).reason
        assertTrue(reason, reason.contains("sogou_native_nsrss_pc"))
    }

    @Test
    fun `缺少 framework 时返回 Missing`() {
        makeMacApp(
            File(tmp.root, "Library/Application Support/Sogou/SpeechAssistant"),
            withFramework = false,
        )
        val result = detector().detect("")
        assertTrue(result is DetectionResult.Missing)
        assertTrue((result as DetectionResult.Missing).reason.contains("BeaconAPI_Base"))
    }

    @Test
    fun `苹果芯片查 darwin-arm64 目录`() {
        // 只放 x64 二进制：arm64 探测必须判定缺失，证明它查的是 arm64 目录
        makeMacApp(
            File(tmp.root, "Library/Application Support/Sogou/SpeechAssistant"),
            arch = "darwin-x64",
        )
        val result = detector(arch = "aarch64").detect("")
        assertTrue(result is DetectionResult.Missing)
        assertTrue((result as DetectionResult.Missing).reason.contains("darwin-arm64"))
    }

    @Test
    fun `Intel 芯片查 darwin-x64 目录`() {
        makeMacApp(
            File(tmp.root, "Library/Application Support/Sogou/SpeechAssistant"),
            arch = "darwin-x64",
        )
        val result = detector(os = "Mac OS X", arch = "x86_64").detect("")
        assertTrue(result is DetectionResult.Found)
        assertTrue((result as DetectionResult.Found).install.archNodeDir.endsWith("darwin-x64"))
    }

    @Test
    fun `Linux 一律返回 Missing`() {
        val result = detector(os = "Linux").detect("")
        assertTrue(result is DetectionResult.Missing)
    }

    @Test
    fun `默认位置什么都没有时返回 Missing`() {
        val result = detector(home = tmp.newFolder("empty-home")).detect("")
        assertTrue(result is DetectionResult.Missing)
    }
}
