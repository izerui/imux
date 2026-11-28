package com.github.izerui.imux.voice

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/** 传给桥进程的完整启动参数。 */
data class BridgeConfig(
    val nodeExe: String,
    val script: File,
    val nodeModulesRoot: String,
    val appRoot: String,
    val productVersion: String,
    val productId: String,
    val language: String,
)

/** 听写状态机与桥进程之间的窄接口，便于测试注入假实现。 */
interface VoiceBridge {
    val running: Boolean

    fun start(
        cfg: BridgeConfig,
        onEvent: (VoiceEvent) -> Unit,
        onExit: (Int?) -> Unit,
    )

    fun send(command: VoiceCommand)

    fun stopProcess()
}

/**
 * 用 ProcessBuilder 拉起 voice-bridge.mjs。
 *
 * 参数以数组传递、不经 shell，含空格的 app-root（Application Support）在三个平台都安全，
 * 不踩 PowerShell 引号坑。stdout 逐行解析成 [VoiceEvent]，stderr 过滤腾讯库的 profiling 噪音。
 */
class RealVoiceBridge : VoiceBridge {
    @Volatile
    private var process: Process? = null

    override val running: Boolean
        get() = process?.isAlive == true

    override fun start(
        cfg: BridgeConfig,
        onEvent: (VoiceEvent) -> Unit,
        onExit: (Int?) -> Unit,
    ) {
        val command =
            listOf(
                cfg.nodeExe,
                "--force-node-api-uncaught-exceptions-policy=true",
                cfg.script.absolutePath,
                "--app-root=${cfg.appRoot}",
                "--product-version=${cfg.productVersion}",
                "--product-id=${cfg.productId}",
                "--language=${cfg.language}",
            )
        val pb =
            ProcessBuilder(command)
                .directory(cfg.script.parentFile)
                .redirectErrorStream(false)
        // 只追加桥需要的 NODE_PATH，不覆盖其余环境。
        pb.environment()["NODE_PATH"] = cfg.nodeModulesRoot
        val p = pb.start()
        process = p

        Thread({
            BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    VoiceProtocol.parseEvent(line)?.let(onEvent)
                }
            }
        }, "voice-bridge-stdout").apply { isDaemon = true }.start()

        Thread({
            BufferedReader(InputStreamReader(p.errorStream, StandardCharsets.UTF_8)).useLines { lines ->
                lines.forEach { line ->
                    if (!line.contains("profiling:") && !line.endsWith(".gcda")) {
                        com.intellij.openapi.diagnostic.logger<RealVoiceBridge>().info("[voice-bridge] $line")
                    }
                }
            }
        }, "voice-bridge-stderr").apply { isDaemon = true }.start()

        Thread({
            onExit(p.waitFor())
        }, "voice-bridge-exit").apply { isDaemon = true }.start()
    }

    override fun send(command: VoiceCommand) {
        val p = process ?: return
        p.outputStream.write((command.toLine() + "\n").toByteArray(StandardCharsets.UTF_8))
        p.outputStream.flush()
    }

    override fun stopProcess() {
        process?.let { p ->
            try {
                p.outputStream.write((VoiceCommand.Shutdown.toLine() + "\n").toByteArray(StandardCharsets.UTF_8))
                p.outputStream.flush()
            } catch (_: Exception) {
                // 进程可能已关闭，destroy 兜底
            }
            p.destroy()
        }
        process = null
    }
}
