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

    // 主动关闭进程时，stdout/stderr 读线程会抛 IOException（流被关闭），这是正常收尾而非故障。
    @Volatile
    private var closing = false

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
            try {
                BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8)).useLines { lines ->
                    lines.forEach { line ->
                        VoiceProtocol.parseEvent(line)?.let(onEvent)
                    }
                }
            } catch (e: java.io.IOException) {
                // 主动 destroy 关闭了管道；非关闭中的异常仍记日志。
                if (!closing) LOG.info("voice-bridge stdout 读取结束：${e.message}")
            }
        }, "voice-bridge-stdout").apply { isDaemon = true }.start()

        Thread({
            try {
                BufferedReader(InputStreamReader(p.errorStream, StandardCharsets.UTF_8)).useLines { lines ->
                    lines.forEach { line ->
                        if (!line.contains("profiling:") && !line.endsWith(".gcda")) {
                            LOG.info("[voice-bridge] $line")
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                // 主动关闭管道，忽略。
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
        closing = true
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

    private companion object {
        val LOG = com.intellij.openapi.diagnostic.logger<RealVoiceBridge>()
    }
}
