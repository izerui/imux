package com.github.izerui.imux.voice.engine

import com.intellij.openapi.diagnostic.logger
import java.io.BufferedReader
import java.io.File
import java.io.IOException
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
    /** 启动失败（node 路径无效、权限不足）时抛 [IOException]，由调用方转成可重试的错误。 */
    @Throws(IOException::class)
    fun start(
        cfg: BridgeConfig,
        onEvent: (VoiceEvent) -> Unit,
        onExit: (Int?) -> Unit,
    )

    /** 进程已退出或管道已关闭时返回 false，不抛异常。 */
    fun send(command: VoiceCommand): Boolean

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
        val pb = ProcessBuilder(command).directory(cfg.script.parentFile)
        // 只追加桥需要的 NODE_PATH，不覆盖其余环境。
        pb.environment()["NODE_PATH"] = cfg.nodeModulesRoot
        val p = pb.start()
        process = p

        daemon("voice-bridge-stdout") {
            readLines(p.inputStream) { line -> VoiceProtocol.parseEvent(line)?.let(onEvent) }
        }
        daemon("voice-bridge-stderr") {
            readLines(p.errorStream) { line ->
                if (!line.contains("profiling:") && !line.endsWith(".gcda")) LOG.info("[voice-bridge] $line")
            }
        }
        daemon("voice-bridge-exit") { onExit(p.waitFor()) }
    }

    override fun send(command: VoiceCommand): Boolean {
        val p = process ?: return false
        return try {
            p.outputStream.write((command.toLine() + "\n").toByteArray(StandardCharsets.UTF_8))
            p.outputStream.flush()
            true
        } catch (e: IOException) {
            LOG.info("voice-bridge 命令未送达（进程可能已退出）：${e.message}")
            false
        }
    }

    override fun stopProcess() {
        closing = true
        val p = process ?: return
        process = null
        try {
            p.outputStream.write((VoiceCommand.SHUTDOWN.toLine() + "\n").toByteArray(StandardCharsets.UTF_8))
            p.outputStream.flush()
        } catch (_: IOException) {
            // 进程可能已关闭，destroy 兜底
        }
        p.destroy()
    }

    private fun readLines(
        stream: java.io.InputStream,
        onLine: (String) -> Unit,
    ) {
        try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).useLines { lines -> lines.forEach(onLine) }
        } catch (e: IOException) {
            // 主动 destroy 关闭了管道；非关闭中的异常仍记日志。
            if (!closing) LOG.info("voice-bridge 读取结束：${e.message}")
        }
    }

    private fun daemon(
        name: String,
        body: () -> Unit,
    ) = Thread(body, name).apply { isDaemon = true }.start()

    private companion object {
        val LOG = logger<RealVoiceBridge>()
    }
}
