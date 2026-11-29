package com.github.izerui.imux.voice

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

enum class VoiceState { UNAVAILABLE, IDLE, STARTING, RECORDING, STOPPING, ERROR }

sealed interface VoiceToggleResult {
    data class NowIn(val state: VoiceState) : VoiceToggleResult

    data class Unavailable(val reason: String) : VoiceToggleResult
}

/**
 * UI（动作、浮层）接收听写事件的端口。回调可能来自桥的 IO 线程，
 * 需要更新 Swing 时由实现方自行 invokeLater。
 */
interface VoiceEventSink {
    fun onState(state: VoiceState)

    fun onTemp(text: String)

    fun onVolume(value: Double)

    fun onFinal(text: String)

    fun onError(message: String)

    /** 非阻断提示，如搜狗版本变化。 */
    fun onNotice(message: String) {}
}

/**
 * 听写状态机：探测前置条件 → 起桥 → 转发识别事件 → 回收。
 * 识别结果只经 [VoiceEventSink.onFinal] 输出；投到终端还是剪贴板由接线层决定。
 */
@Service(Service.Level.APP)
class VoiceDictationService @JvmOverloads constructor(
    private val scope: CoroutineScope,
    private val nodeDetector: NodeRuntimeDetector = NodeRuntimeDetector(),
    private val installationSource: VoiceInstallationSource = VoiceInstallationDetector(),
    private val bridgeFiles: VoiceBridgeFiles = VoiceBridgeFiles(File(PathManager.getConfigPath(), "voice")),
    private val settings: VoiceSettings = VoiceSettings.getInstance(),
    private val bridgeFactory: () -> VoiceBridge = { RealVoiceBridge() },
    private val productId: String = if (System.getProperty("os.name").lowercase().contains("win")) "windows_trunk" else "macos_trunk",
) : com.intellij.openapi.Disposable {
    private val sinks = CopyOnWriteArrayList<VoiceEventSink>()
    private val lock = Any()

    @Volatile
    var state: VoiceState = VoiceState.IDLE
        private set
    private var bridge: VoiceBridge? = null
    private var currentVersion = ""
    private var discardFinals = false
    private val settingsListener: (VoiceSettingsState) -> Unit = { if (!it.enabled) shutdown() }

    init { settings.addListener(settingsListener) }

    override fun dispose() {
        settings.removeListener(settingsListener)
        shutdown()
        sinks.clear()
    }

    fun addSink(sink: VoiceEventSink) {
        sinks.add(sink)
        sink.onState(state)
    }

    fun removeSink(sink: VoiceEventSink) {
        sinks.remove(sink)
    }

    /** 动作入口：空闲则开始，录音中则停止。 */
    suspend fun toggle(): VoiceToggleResult {
        val shouldStop =
            synchronized(lock) {
                state == VoiceState.RECORDING || state == VoiceState.STARTING || state == VoiceState.STOPPING
            }
        return if (shouldStop) stopInternal() else startInternal()
    }

    /** 丢弃本轮最终结果的停止（Esc）。 */
    fun cancel() {
        synchronized(lock) {
            if (state == VoiceState.RECORDING || state == VoiceState.STARTING) {
                discardFinals = true
                setState(VoiceState.STOPPING)
                bridge?.send(VoiceCommand.Cancel)
            }
        }
    }

    fun shutdown() {
        synchronized(lock) {
            closeBridge()
            discardFinals = true
            setState(VoiceState.IDLE)
        }
    }

    /** 先摘掉当前桥，再关闭进程，避免退出回调把主动关闭当成故障。 */
    private fun closeBridge() {
        val previous = bridge
        bridge = null
        previous?.stopProcess()
    }

    private fun stopInternal(): VoiceToggleResult {
        if (state == VoiceState.STARTING) {
            shutdown()
            return VoiceToggleResult.NowIn(VoiceState.IDLE)
        }
        setState(VoiceState.STOPPING)
        bridge?.send(VoiceCommand.Stop)
        return VoiceToggleResult.NowIn(VoiceState.STOPPING)
    }

    private fun startInternal(): VoiceToggleResult {
        setState(VoiceState.STARTING)
        val options = settings.state
        val node = nodeDetector.detect(options.nodePath)
        if (node == null) {
            return unavailable("找不到 Node.js 运行环境，请在设置中指定 node 路径")
        }
        val install =
            when (val r = installationSource.detect(options.sogouAppPath)) {
                is DetectionResult.Found -> r.install
                is DetectionResult.Missing -> return unavailable("搜狗语音助手不可用：${r.reason}")
            }
        val layout = bridgeFiles.ensure().getOrNull()
            ?: return unavailable("语音桥文件释放失败，请检查插件配置目录权限")

        if (options.lastWorkingVersion.isNotBlank() && options.lastWorkingVersion != install.version) {
            notice(
                "搜狗语音助手已更新到 ${install.version}（上次可用版本 ${options.lastWorkingVersion}），" +
                    "若听写失效可在设置中指定旧版路径",
            )
        }

        currentVersion = install.version
        discardFinals = false
        val b = bridgeFactory()
        bridge = b
        b.start(
            BridgeConfig(
                nodeExe = node.path,
                script = layout.script,
                nodeModulesRoot = layout.nodeModulesRoot,
                appRoot = install.appRoot,
                // unknown（Windows 未取到版本）时退回 1.0.12，与已知可用的产品版本对齐
                productVersion = install.version.takeUnless { it == "unknown" } ?: "1.0.12",
                productId = productId,
                language = options.language,
            ),
            onEvent = { event -> synchronized(lock) { if (bridge === b) handleEvent(event) } },
            onExit = { code -> synchronized(lock) { if (bridge === b) handleExit(code) } },
        )
        return VoiceToggleResult.NowIn(VoiceState.STARTING)
    }

    private fun unavailable(reason: String): VoiceToggleResult {
        setState(VoiceState.UNAVAILABLE)
        error(reason)
        return VoiceToggleResult.Unavailable(reason)
    }

    private fun handleEvent(event: VoiceEvent) {
        when (event) {
            VoiceEvent.Ready -> bridge?.send(VoiceCommand.Start)
            VoiceEvent.Started -> setState(VoiceState.RECORDING)
            VoiceEvent.Complete -> {
                closeBridge()
                discardFinals = false
                setState(VoiceState.IDLE)
            }
            is VoiceEvent.Volume -> sinks.forEach { it.onVolume(event.value) }
            is VoiceEvent.Temp -> sinks.forEach { it.onTemp(event.text) }
            is VoiceEvent.Final -> {
                if (!discardFinals) {
                    sinks.forEach { it.onFinal(event.text) }
                    if (currentVersion.isNotBlank()) {
                        settings.update { it.copy(lastWorkingVersion = currentVersion) }
                    }
                }
            }
            is VoiceEvent.Error -> {
                setState(VoiceState.ERROR)
                error(event.message)
            }
        }
    }

    private fun handleExit(code: Int?) {
        if (state != VoiceState.IDLE) {
            bridge = null
            setState(VoiceState.ERROR)
            error("语音桥进程意外退出（$code），可重试")
        }
    }

    private fun setState(new: VoiceState) {
        state = new
        sinks.forEach { it.onState(new) }
    }

    private fun error(message: String) {
        LOG.info("voice dictation error: $message")
        sinks.forEach { it.onError(message) }
    }

    private fun notice(message: String) {
        sinks.forEach { it.onNotice(message) }
    }

    companion object {
        private val LOG = logger<VoiceDictationService>()

        fun getInstance(): VoiceDictationService =
            ApplicationManager.getApplication().getService(VoiceDictationService::class.java)
    }
}
