package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.voice.engine.BridgeConfig
import com.github.izerui.imux.voice.engine.DetectionResult
import com.github.izerui.imux.voice.engine.NodeExecutable
import com.github.izerui.imux.voice.engine.NodeRuntimeDetector
import com.github.izerui.imux.voice.engine.RealVoiceBridge
import com.github.izerui.imux.voice.engine.VoiceBridge
import com.github.izerui.imux.voice.engine.VoiceBridgeFiles
import com.github.izerui.imux.voice.engine.VoiceCommand
import com.github.izerui.imux.voice.engine.VoiceEvent
import com.github.izerui.imux.voice.engine.VoiceInstallationDetector
import com.github.izerui.imux.voice.engine.VoiceInstallationSource
import com.github.izerui.imux.voice.engine.VoiceProtocol
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

enum class VoiceState {
    /** 前置条件不满足（无 Node、无搜狗、桥文件释放失败）；再按一次会重新探测。 */
    UNAVAILABLE,
    IDLE,

    /** 正在探测前置条件、拉起桥进程、等麦克风就绪。 */
    STARTING,
    RECORDING,

    /** 已请求停止，等引擎把最后一句吐完。 */
    STOPPING,

    /** 识别或进程出错；桥已关闭，再按一次重新开始。开启阶段出错会告诉用户原因，录音中途出错只安静结束。 */
    ERROR,
    ;

    /** 本轮还没结束：再按一次应当是“停止”而不是“开始”。 */
    val inSession: Boolean get() = this == STARTING || this == RECORDING || this == STOPPING
}

sealed interface VoiceToggleResult {
    data class NowIn(val state: VoiceState) : VoiceToggleResult

    data class Unavailable(val reason: String) : VoiceToggleResult
}

/**
 * 接收听写事件的端口。回调来自桥的 IO 线程或调用 [VoiceDictationService.toggle] 的线程，
 * 需要更新 Swing 时由实现方自行切到 EDT。
 */
interface VoiceEventSink {
    fun onState(state: VoiceState) {}

    fun onTemp(text: String) {}

    fun onFinal(text: String) {}

    /** [message] 已本地化。 */
    fun onError(message: String) {}

    /** 非阻断提示，如搜狗版本变化；[message] 已本地化。 */
    fun onNotice(message: String) {}
}

/**
 * 听写状态机：探测前置条件 → 起桥 → 转发识别事件 → 回收。
 *
 * 并发约定：所有状态读写都在 [lock] 内；唯一放在锁外的是前置条件探测（要跑 `node -v`，最长 5 秒），
 * 探测期间用户再按一次就把 [attempt] 作废，探测回来发现代次变了就不再起桥——
 * 否则会出现“界面已显示停止，后台却还拉起了一个录音进程”。
 *
 * 每个桥进程的事件只在它仍是当前桥时生效（`bridge === b`），旧桥迟到的事件一律丢弃。
 */
@Service(Service.Level.APP)
class VoiceDictationService @JvmOverloads constructor(
    private val nodeDetector: NodeRuntimeDetector = NodeRuntimeDetector(),
    private val installationSource: VoiceInstallationSource = VoiceInstallationDetector(),
    private val bridgeFiles: VoiceBridgeFiles = VoiceBridgeFiles(File(PathManager.getConfigPath(), "voice")),
    private val settings: VoiceSettings = VoiceSettings.getInstance(),
    private val bridgeFactory: () -> VoiceBridge = { RealVoiceBridge() },
    private val productId: String = if (SystemInfo.isWindows) "windows_trunk" else "macos_trunk",
) : Disposable {
    private val sinks = CopyOnWriteArrayList<VoiceEventSink>()
    private val lock = Any()

    @Volatile
    var state: VoiceState = VoiceState.IDLE
        private set
    private var bridge: VoiceBridge? = null
    private var attempt = 0L
    private var currentVersion: String? = null

    /**
     * 上次找到的 node，连同当时设置里的 node 路径。设置不变就直接用，不再每次开始都跑一遍 `node -v`（最长 5 秒）。
     * 代价：node 被卸载或升级后，要等一次开启失败才发现；开启阶段任何失败都会清掉它，下一次重新探测。
     */
    @Volatile
    private var cachedNode: Pair<String, NodeExecutable>? = null
    private val settingsListener: (VoiceSettingsState) -> Unit = { if (!it.enabled) shutdown() }

    init {
        settings.addListener(settingsListener)
    }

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

    /**
     * 动作入口：本轮进行中则停止，否则开始。会阻塞做前置条件探测，**不要在 EDT 调用**。
     */
    fun toggle(): VoiceToggleResult {
        val token =
            synchronized(lock) {
                if (state.inSession) return stopLocked()
                attempt += 1
                setState(VoiceState.STARTING)
                attempt
            }
        return start(token)
    }

    /**
     * 只启不停：已在启动、录音或收尾中就什么也不做。界面上的「开始」走这里而不是 [toggle]：
     * 点击到真正进入启动中之间有个空档，快速连点时第二下若走 toggle，会把第一下刚开始的一轮取消掉。
     */
    fun start(): VoiceToggleResult = prepareStart()?.invoke() ?: VoiceToggleResult.NowIn(state)

    /**
     * 在界面线程同步登记本轮，再把返回的耗时任务交给后台。
     * 否则任务排队时仍是 IDLE，关标签或按停止会漏掉它，稍后反而启动无人接收的录音。
     */
    internal fun prepareStart(): (() -> VoiceToggleResult)? {
        val token =
            synchronized(lock) {
                if (state.inSession) return null
                attempt += 1
                setState(VoiceState.STARTING)
                attempt
            }
        return { start(token) }
    }

    /** 只停不启：本轮还在进行就停止（保留最后一句），已经结束则什么也不做。 */
    fun stop() {
        synchronized(lock) { if (state.inSession) stopLocked() }
    }

    /** 立即结束：关进程、丢弃迟到结果、回到空闲。 */
    fun shutdown() {
        synchronized(lock) { resetLocked(VoiceState.IDLE) }
    }

    private fun stopLocked(): VoiceToggleResult {
        val b = bridge
        // 还在探测或桥还没开始录音：没有可等的最后一句，直接结束本轮。
        if (state == VoiceState.STARTING || b == null) {
            resetLocked(VoiceState.IDLE)
            return VoiceToggleResult.NowIn(VoiceState.IDLE)
        }
        if (state == VoiceState.STOPPING) return VoiceToggleResult.NowIn(VoiceState.STOPPING)
        if (!b.send(VoiceCommand.STOP)) {
            // 管道已断：等不到 complete 了，按进程异常收尾。
            failLocked(ImuxBundle.message("voice.error.bridge.exited", "-"))
            return VoiceToggleResult.NowIn(VoiceState.ERROR)
        }
        setState(VoiceState.STOPPING)
        return VoiceToggleResult.NowIn(VoiceState.STOPPING)
    }

    private fun start(token: Long): VoiceToggleResult {
        synchronized(lock) {
            if (token != attempt || state != VoiceState.STARTING) return VoiceToggleResult.NowIn(state)
        }
        val options = settings.state
        val prepared = prepare(options)
        synchronized(lock) {
            // 探测期间用户已经停止、关闭了功能，或又开始了新一轮：这次的结果作废。
            if (token != attempt || state != VoiceState.STARTING) return VoiceToggleResult.NowIn(state)
            val config =
                when (prepared) {
                    is Prepared.Failed -> return unavailableLocked(prepared.reason)
                    is Prepared.Ready -> prepared.config
                }
            if (prepared.versionNotice != null) notice(prepared.versionNotice)
            currentVersion = prepared.version
            val b = bridgeFactory()
            bridge = b
            try {
                b.start(
                    config,
                    onEvent = { event -> synchronized(lock) { if (bridge === b) handleEvent(event) } },
                    onExit = { code -> synchronized(lock) { if (bridge === b) handleExit(code) } },
                )
            } catch (e: IOException) {
                LOG.info("voice-bridge 启动失败", e)
                bridge = null
                return unavailableLocked(ImuxBundle.message("voice.error.bridge.start", e.message ?: config.nodeExe))
            }
            return VoiceToggleResult.NowIn(VoiceState.STARTING)
        }
    }

    private sealed interface Prepared {
        data class Ready(val config: BridgeConfig, val version: String?, val versionNotice: String?) : Prepared

        data class Failed(val reason: String) : Prepared
    }

    /** 锁外执行的前置条件探测；只读，不改状态。 */
    private fun prepare(options: VoiceSettingsState): Prepared {
        val node =
            cachedNode?.takeIf { it.first == options.nodePath }?.second
                ?: nodeDetector.detect(options.nodePath)?.also { cachedNode = options.nodePath to it }
                ?: return Prepared.Failed(ImuxBundle.message("voice.error.node.missing"))
        val install =
            when (val r = installationSource.detect(options.sogouAppPath)) {
                is DetectionResult.Found -> r.install
                is DetectionResult.Missing -> return Prepared.Failed(ImuxBundle.message("voice.error.sogou.unavailable", r.reason))
            }
        val layout = bridgeFiles.ensure().getOrElse {
            LOG.warn("语音桥文件释放失败", it)
            return Prepared.Failed(ImuxBundle.message("voice.error.bridge.files"))
        }
        val version = install.version
        val versionNotice =
            if (version != null && options.lastWorkingVersion.isNotBlank() && options.lastWorkingVersion != version) {
                ImuxBundle.message("voice.notice.version.changed", version, options.lastWorkingVersion)
            } else {
                null
            }
        val config =
            BridgeConfig(
                nodeExe = node.path,
                script = layout.script,
                nodeModulesRoot = layout.nodeModulesRoot,
                appRoot = install.appRoot,
                // 取不到版本（Windows）时退回已知可用的产品版本
                productVersion = version ?: FALLBACK_PRODUCT_VERSION,
                productId = productId,
                language = options.language,
            )
        return Prepared.Ready(config, version, versionNotice)
    }

    private fun handleEvent(event: VoiceEvent) {
        when (event) {
            VoiceEvent.Ready ->
                if (bridge?.send(VoiceCommand.START) != true) failLocked(ImuxBundle.message("voice.error.bridge.exited", "-"))
            VoiceEvent.Started -> if (state == VoiceState.STARTING) setState(VoiceState.RECORDING)
            VoiceEvent.Complete -> resetLocked(VoiceState.IDLE)
            is VoiceEvent.Temp -> sinks.forEach { it.onTemp(event.text) }
            is VoiceEvent.Final -> {
                sinks.forEach { it.onFinal(event.text) }
                // 只在版本真的变了时写设置：每句都写会让设置监听者每句触发一次。
                val version = currentVersion
                if (version != null && settings.state.lastWorkingVersion != version) {
                    settings.update { it.copy(lastWorkingVersion = version) }
                }
            }
            is VoiceEvent.Error -> failLocked(errorMessage(event))
        }
    }

    private fun handleExit(code: Int?) {
        // 走到这里说明是当前桥自己退出（主动关闭会先把 bridge 置空）。
        if (state.inSession) failLocked(ImuxBundle.message("voice.error.bridge.exited", code ?: "-"))
        else bridge = null
    }

    private fun errorMessage(event: VoiceEvent.Error): String =
        if (event.code == VoiceProtocol.MIC_PERMISSION_DENIED) {
            ImuxBundle.message("voice.error.mic.denied")
        } else {
            ImuxBundle.message("voice.error.engine", listOfNotNull(event.code, event.message.ifBlank { null }).joinToString(": "))
        }

    /**
     * 出错：关闭当前桥（不再复用一个状态未知的进程），进入 ERROR。
     * 只有开启阶段（还没开始录音）的错误告诉用户原因；录音中途出错只安静结束，不弹提示、不给重试，
     * 用户再按开始时若开不起来，届时再报错。
     */
    private fun failLocked(message: String) {
        val starting = state == VoiceState.STARTING
        if (starting) cachedNode = null
        resetLocked(VoiceState.ERROR)
        if (starting) error(message) else LOG.info("voice dictation ended by error: $message")
    }

    private fun unavailableLocked(reason: String): VoiceToggleResult {
        cachedNode = null
        resetLocked(VoiceState.UNAVAILABLE)
        error(reason)
        return VoiceToggleResult.Unavailable(reason)
    }

    /** 作废当前尝试、先摘掉再关闭桥（避免退出回调把主动关闭当成故障），然后切到 [next]。 */
    private fun resetLocked(next: VoiceState) {
        attempt += 1
        val previous = bridge
        bridge = null
        previous?.stopProcess()
        // 桥已摘掉，它迟到的事件会被 `bridge === b` 挡掉。
        if (state != next) setState(next)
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
        private const val FALLBACK_PRODUCT_VERSION = "1.0.12"

        fun getInstance(): VoiceDictationService =
            ApplicationManager.getApplication().getService(VoiceDictationService::class.java)
    }
}
