package com.github.izerui.imux.voice.engine

import java.io.File
import java.security.MessageDigest

/** 从插件资源中读取桥所需文件（相对 /voice 的路径）。 */
fun interface VoiceResourceReader {
    fun read(relativePath: String): ByteArray?
}

/** 默认从 classpath /voice 下读资源（打包后在 jar 内）。 */
object ClasspathVoiceResourceReader : VoiceResourceReader {
    override fun read(relativePath: String): ByteArray? =
        object {}.javaClass.getResourceAsStream("/voice/$relativePath")?.use { it.readAllBytes() }
}

/** 释放后的桥文件布局。[nodeModulesRoot] 要作为 NODE_PATH 传给桥进程。 */
data class BridgeLayout(
    val script: File,
    val nodeModulesRoot: String,
)

/**
 * 把桥脚本与 node-gyp-build 从插件资源释放到插件配置目录。
 *
 * 原生模块不能从 jar 内 require，所以脚本必须落到磁盘；按内容 hash 幂等释放，
 * 插件升级带来新脚本时自动覆盖。搜狗的二进制不在这里——它们留在搜狗安装目录。
 */
class VoiceBridgeFiles(
    private val destRoot: File,
    private val reader: VoiceResourceReader = ClasspathVoiceResourceReader,
) {
    fun ensure(): Result<BridgeLayout> =
        runCatching {
            val bridgeDir = File(destRoot, "bridge")
            val contents =
                REQUIRED_FILES.associateWith { path ->
                    reader.read(path) ?: error("插件资源中缺少语音桥文件：$path")
                }
            val hash = hashOf(contents)

            val hashFile = File(bridgeDir, HASH_FILE)
            // 每个必需文件都要在：清理工具或用户删掉其中一部分（如 node_modules）时整套重新释放，不能只看 hash 与脚本。
            val upToDate = hashFile.isFile && hashFile.readText() == hash && REQUIRED_FILES.all { File(bridgeDir, it).isFile }
            if (!upToDate) {
                bridgeDir.mkdirs()
                for ((path, bytes) in contents) {
                    val target = File(bridgeDir, path)
                    target.parentFile?.mkdirs()
                    target.writeBytes(bytes)
                }
                // LICENSE 可选：资源里有就一并释放，没有不影响运行
                reader.read(LICENSE)?.let { File(bridgeDir, LICENSE).writeBytes(it) }
                hashFile.writeText(hash)
            }
            BridgeLayout(
                script = File(bridgeDir, SCRIPT),
                nodeModulesRoot = File(bridgeDir, "node_modules").absolutePath,
            )
        }

    private fun hashOf(contents: Map<String, ByteArray>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((path, bytes) in contents) {
            md.update(path.toByteArray())
            md.update(bytes)
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    companion object {
        const val SCRIPT = "voice-bridge.mjs"
        const val LICENSE = "node_modules/node-gyp-build/LICENSE"
        const val HASH_FILE = ".content-hash"

        val REQUIRED_FILES =
            listOf(
                SCRIPT,
                "node_modules/node-gyp-build/package.json",
                "node_modules/node-gyp-build/index.js",
                "node_modules/node-gyp-build/node-gyp-build.js",
            )
    }
}
