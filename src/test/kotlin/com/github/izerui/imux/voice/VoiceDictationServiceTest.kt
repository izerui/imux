package com.github.izerui.imux.voice

import com.github.izerui.imux.voice.engine.BridgeConfig
import com.github.izerui.imux.voice.engine.DetectionResult
import com.github.izerui.imux.voice.engine.NodeExecutable
import com.github.izerui.imux.voice.engine.NodeRuntimeDetector
import com.github.izerui.imux.voice.engine.SogouInstallation
import com.github.izerui.imux.voice.engine.VoiceBridge
import com.github.izerui.imux.voice.engine.VoiceBridgeFiles
import com.github.izerui.imux.voice.engine.VoiceCommand
import com.github.izerui.imux.voice.engine.VoiceEvent
import com.github.izerui.imux.voice.engine.VoiceInstallationSource
import com.github.izerui.imux.voice.engine.VoiceResourceReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VoiceDictationServiceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeBridge : VoiceBridge {
        @Volatile var running = false
        val startedConfigs = mutableListOf<BridgeConfig>()
        val commands = mutableListOf<VoiceCommand>()
        var exited = false
        private var eventCb: ((VoiceEvent) -> Unit)? = null
        private var exitCb: ((Int?) -> Unit)? = null

        override fun start(
            cfg: BridgeConfig,
            onEvent: (VoiceEvent) -> Unit,
            onExit: (Int?) -> Unit,
        ) {
            running = true
            startedConfigs.add(cfg)
            eventCb = onEvent
            exitCb = onExit
        }

        override fun send(command: VoiceCommand): Boolean {
            commands.add(command)
            return running
        }

        override fun stopProcess() {
            running = false
            exited = true
        }

        fun emit(event: VoiceEvent) = eventCb?.invoke(event)

        fun die(code: Int?) {
            running = false
            exitCb?.invoke(code)
        }
    }

    private class RecordingSink : VoiceEventSink {
        val states = mutableListOf<VoiceState>()
        val temps = mutableListOf<String>()
        val finals = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val notices = mutableListOf<String>()

        override fun onState(state: VoiceState) {
            states.add(state)
        }

        override fun onTemp(text: String) {
            temps.add(text)
        }

        override fun onFinal(text: String) {
            finals.add(text)
        }

        override fun onError(message: String) {
            errors.add(message)
        }

        override fun onNotice(message: String) {
            notices.add(message)
        }
    }

    private fun detectorWith(
        node: NodeExecutable? = NodeExecutable("/usr/local/bin/node", "22.22.0"),
        result: DetectionResult = DetectionResult.Found(
            SogouInstallation("/Applications/sogou.app", "1.0.12"),
        ),
    ): Pair<NodeRuntimeDetector, VoiceInstallationSource> {
        val nodeDetector =
            NodeRuntimeDetector(
                // node 放进 PATH，且只有它“可执行”，保证探测唯一命中这个路径
                pathEnv = node?.path?.substringBeforeLast('/').orEmpty(),
                home = tmp.root.absolutePath,
                isExecutable = { node != null && it == node.path },
                windows = false,
                runVersion = { node?.version },
            )
        val installDetector = VoiceInstallationSource { result }
        return nodeDetector to installDetector
    }

    private fun newService(
        bridge: FakeBridge,
        node: NodeExecutable? = NodeExecutable("/usr/local/bin/node", "22.22.0"),
        result: DetectionResult = DetectionResult.Found(
            SogouInstallation("/Applications/sogou.app", "1.0.12"),
        ),
        settings: VoiceSettings = VoiceSettings(),
    ): VoiceDictationService {
        val (nd, id) = detectorWith(node, result)
        return VoiceDictationService(
            nodeDetector = nd,
            installationSource = id,
            bridgeFiles = VoiceBridgeFiles(tmp.root, object : VoiceResourceReader {
                override fun read(relativePath: String): ByteArray = ByteArray(1)
            }),
            settings = settings,
            bridgeFactory = { bridge },
            productId = "macos_trunk",
        )
    }

    private fun VoiceDictationService.recordWith(sink: RecordingSink) = addSink(sink)

    /** 数 `node -v` 跑了几次的服务；[nodeOk] 为假时 node 探测不到。 */
    private fun countingService(
        bridges: () -> FakeBridge,
        settings: VoiceSettings = VoiceSettings(),
        nodeOk: () -> Boolean = { true },
    ): Pair<VoiceDictationService, () -> Int> {
        var probes = 0
        val nodePath = "/usr/local/bin/node"
        val nodeDetector =
            NodeRuntimeDetector(
                pathEnv = "/usr/local/bin",
                home = tmp.root.absolutePath,
                isExecutable = { nodeOk() && it == nodePath },
                windows = false,
                runVersion = { probes++; "v22.22.0" },
            )
        val service =
            VoiceDictationService(
                nodeDetector = nodeDetector,
                installationSource = VoiceInstallationSource { DetectionResult.Found(SogouInstallation("/Applications/sogou.app", "1.0.12")) },
                bridgeFiles = VoiceBridgeFiles(tmp.root, object : VoiceResourceReader {
                    override fun read(relativePath: String): ByteArray = ByteArray(1)
                }),
                settings = settings,
                bridgeFactory = bridges,
                productId = "macos_trunk",
            )
        return service to { probes }
    }

    @Test
    fun `设置不变时第二次开始不再重新探测 node`() {
        val (service, probes) = countingService({ FakeBridge() })
        service.start()
        service.shutdown()
        service.start()
        assertEquals(1, probes())
    }

    @Test
    fun `改了 node 路径后重新探测 node`() {
        val settings = VoiceSettings()
        val (service, probes) = countingService({ FakeBridge() }, settings)
        service.start()
        service.shutdown()
        settings.update { it.copy(enabled = true, nodePath = "/usr/local/bin/node") }
        service.start()
        assertEquals(2, probes())
    }

    @Test
    fun `开启阶段失败后下一次开始重新探测 node`() {
        var bridge = FakeBridge()
        val (service, probes) = countingService({ bridge })
        service.start()
        bridge.die(3)
        assertEquals(VoiceState.ERROR, service.state)
        bridge = FakeBridge()
        service.start()
        assertEquals(2, probes())
    }

    @Test
    fun `录音中途出错不清掉记住的 node`() {
        var bridge = FakeBridge()
        val (service, probes) = countingService({ bridge })
        service.start()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.die(1)
        bridge = FakeBridge()
        service.start()
        assertEquals(1, probes())
    }

    @Test
    fun `就绪并开始后进入录音状态并把临时结果转给监听者`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink()
        service.recordWith(sink)

        val r = service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.emit(VoiceEvent.Temp("今天"))

        assertTrue(r is VoiceToggleResult.NowIn)
        assertEquals(VoiceState.RECORDING, service.state)
        assertEquals(listOf("今天"), sink.temps)
    }

    @Test
    fun `稳定句作为最终结果转给监听者并记录可用版本`() {
        val bridge = FakeBridge()
        val settings = VoiceSettings()
        val service = newService(bridge, settings = settings)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.emit(VoiceEvent.Final("今天天气不错。"))

        assertEquals(listOf("今天天气不错。"), sink.finals)
        assertEquals("1.0.12", settings.state.lastWorkingVersion)
    }

    @Test
    fun `已在启动或录音中再次开始不会把本轮取消`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.start()
        bridge.emit(VoiceEvent.Ready)
        service.start()
        assertEquals("启动中再按开始仍在启动", VoiceState.STARTING, service.state)
        bridge.emit(VoiceEvent.Started)
        service.start()
        assertEquals("录音中再按开始仍在录音", VoiceState.RECORDING, service.state)
        assertTrue("没有发出停止", bridge.commands.none { it == VoiceCommand.STOP })
        assertEquals("桥只拉起一次", 1, bridge.startedConfigs.size)
    }

    @Test
    fun `启动任务排队时已经登记启动中但还未打开录音桥`() {
        val bridge = FakeBridge()
        val (service, probes) = countingService({ bridge })
        val queued = checkNotNull(service.prepareStart())
        assertEquals(VoiceState.STARTING, service.state)
        assertTrue("登记阶段不能打开录音桥", bridge.startedConfigs.isEmpty())
        assertEquals("Node 探测留在后台任务中", 0, probes())
        queued()
        assertEquals(1, probes())
        assertEquals(1, bridge.startedConfigs.size)
    }

    @Test
    fun `排队期间停止后迟到的启动任务不会打开录音桥`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val queued = checkNotNull(service.prepareStart())
        // 控制器在关闭标签、按停止时以 inSession 判断是否需要停止。
        if (service.state.inSession) service.stop()
        queued()
        assertEquals(VoiceState.IDLE, service.state)
        assertTrue("关闭之后不能迟到启动麦克风", bridge.startedConfigs.isEmpty())
    }

    @Test
    fun `排队期间关闭总开关后迟到的任务不会启动`() {
        val bridge = FakeBridge()
        val settings = VoiceSettings()
        val service = newService(bridge, settings = settings)
        val queued = checkNotNull(service.prepareStart())
        settings.update { it.copy(enabled = false) }
        queued()
        assertEquals(VoiceState.IDLE, service.state)
        assertTrue(bridge.startedConfigs.isEmpty())
    }

    @Test
    fun `旧排队任务作废后不会抢先启动新一轮`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val old = checkNotNull(service.prepareStart())
        service.stop()
        val current = checkNotNull(service.prepareStart())
        old()
        assertTrue("旧任务不能借新一轮的启动状态运行", bridge.startedConfigs.isEmpty())
        assertEquals(VoiceState.STARTING, service.state)
        current()
        assertEquals(1, bridge.startedConfigs.size)
    }

    @Test
    fun `停止并收到完成后回到空闲`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)

        service.toggle()
        assertEquals(VoiceState.STOPPING, service.state)
        bridge.emit(VoiceEvent.Complete)
        assertEquals(VoiceState.IDLE, service.state)
        assertTrue(bridge.commands.contains(VoiceCommand.STOP))
    }

    @Test
    fun `录音中途进程退出时安静结束不报错并允许再次开始`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.die(1)

        assertEquals(VoiceState.ERROR, service.state)
        assertTrue("录音中途出错不提示", sink.errors.isEmpty())

        // 再开始：新的一轮能重新启动
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        assertEquals(VoiceState.RECORDING, service.state)
    }

    @Test
    fun `找不到 node 时返回带原因的不可用结果`() {
        val bridge = FakeBridge()
        val service = newService(bridge, node = null)
        val r = service.toggle()
        assertTrue(r is VoiceToggleResult.Unavailable)
        assertTrue((r as VoiceToggleResult.Unavailable).reason.contains("node", ignoreCase = true))
        assertEquals(VoiceState.UNAVAILABLE, service.state)
        assertTrue(bridge.startedConfigs.isEmpty())
    }

    @Test
    fun `未装搜狗时返回带原因的不可用结果`() {
        val bridge = FakeBridge()
        val service =
            newService(
                bridge,
                result = DetectionResult.Missing("搜狗安装中缺少识别文件：sogou_native_nsrss_pc"),
            )
        val r = service.toggle()
        assertTrue(r is VoiceToggleResult.Unavailable)
        assertTrue((r as VoiceToggleResult.Unavailable).reason.contains("sogou_native_nsrss_pc"))
        assertEquals(VoiceState.UNAVAILABLE, service.state)
    }

    @Test
    fun `搜狗版本与上次可用版本不同时给出非阻断提示但仍启动`() {
        val bridge = FakeBridge()
        val settings = VoiceSettings().apply { update { it.copy(lastWorkingVersion = "1.0.10") } }
        val service =
            newService(
                bridge,
                result = DetectionResult.Found(
                    SogouInstallation("/Applications/sogou.app", "1.0.99"),
                ),
                settings = settings,
            )
        val sink = RecordingSink().also { service.addSink(it) }
        val r = service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)

        assertTrue(r is VoiceToggleResult.NowIn)
        assertEquals(VoiceState.RECORDING, service.state)
        assertTrue(sink.notices.any { it.contains("1.0.99") })
    }

    @Test
    fun `启动桥时把节点脚本搜狗路径和产品参数都传到位`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)

        assertEquals(1, bridge.startedConfigs.size)
        val cfg = bridge.startedConfigs.single()
        assertEquals("/usr/local/bin/node", cfg.nodeExe)
        assertEquals("/Applications/sogou.app", cfg.appRoot)
        assertEquals("1.0.12", cfg.productVersion)
        assertEquals("macos_trunk", cfg.productId)
        assertTrue(cfg.nodeModulesRoot.endsWith("bridge/node_modules"))
        assertTrue(bridge.commands.contains(VoiceCommand.START))
    }

    @Test
    fun `关闭设置立即停止录音并拒绝迟到结果`() {
        val bridge = FakeBridge()
        val settings = VoiceSettings()
        val service = newService(bridge, settings = settings)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        settings.update { it.copy(enabled = false) }
        bridge.emit(VoiceEvent.Final("不能发送"))
        assertTrue(bridge.exited)
        assertTrue(sink.finals.isEmpty())
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `就绪前停止不会被迟到的就绪事件重新开启`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        assertTrue(bridge.exited)
        assertTrue(bridge.commands.none { it == VoiceCommand.START })
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `正常完成后关闭本轮桥进程`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        service.toggle()
        bridge.emit(VoiceEvent.Complete)
        assertTrue(bridge.exited)
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `关闭服务后迟到的最终结果不再投递`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        service.shutdown()
        bridge.emit(VoiceEvent.Final("不应投递"))
        bridge.die(0)
        assertTrue(sink.finals.isEmpty())
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `关闭服务时桥进程被停止`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        service.shutdown()
        assertTrue(bridge.exited)
    }

    /** 真实缺陷：探测 node 期间再按一次，界面回到空闲，后台却照样拉起录音进程。 */
    @Test
    fun `探测前置条件期间用户停止则不再拉起桥进程`() {
        val bridge = FakeBridge()
        lateinit var service: VoiceDictationService
        val nodeDetector =
            NodeRuntimeDetector(
                pathEnv = "/usr/local/bin",
                home = tmp.root.absolutePath,
                windows = false,
                isExecutable = { it == "/usr/local/bin/node" },
                // 模拟 `node -v` 还没返回时用户又按了一次
                runVersion = { service.toggle(); "22.0.0" },
            )
        service =
            VoiceDictationService(
                nodeDetector = nodeDetector,
                installationSource = { DetectionResult.Found(SogouInstallation("/Applications/sogou.app", "1.0.12")) },
                bridgeFiles = VoiceBridgeFiles(tmp.root) { ByteArray(1) },
                settings = VoiceSettings(),
                bridgeFactory = { bridge },
                productId = "macos_trunk",
            )

        service.toggle()

        assertTrue("停止后不能再起桥", bridge.startedConfigs.isEmpty())
        assertEquals(VoiceState.IDLE, service.state)
    }

    /** 真实缺陷：识别出错后旧 node 进程不关，每重试一次漏一个进程。 */
    @Test
    fun `录音中途识别出错时关闭本轮桥进程并安静进入错误状态`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)

        bridge.emit(VoiceEvent.Error("ENGINE_ERROR", "-1: network"))

        assertTrue("出错的桥必须被关闭", bridge.exited)
        assertEquals(VoiceState.ERROR, service.state)
        assertTrue("录音中途出错不提示", sink.errors.isEmpty())
    }

    @Test
    fun `开启阶段进程退出时报错告诉用户`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.die(3)

        assertEquals(VoiceState.ERROR, service.state)
        assertEquals(1, sink.errors.size)
    }

    @Test
    fun `麦克风被拒时给出可操作的本地化说明而不是原始错误码`() {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)

        bridge.emit(VoiceEvent.Error("MIC_PERMISSION_DENIED", "microphone permission denied"))

        assertEquals(VoiceState.ERROR, service.state)
        assertTrue(sink.errors.single().contains("icrophone"))
        assertTrue("不能把错误码原样给用户", sink.errors.single().none { it == '_' })
    }

    /** 真实缺陷：node 路径无效时 ProcessBuilder 抛异常，按钮永远停在“启动中”。 */
    @Test
    fun `桥进程启动失败时回到可重试状态而不是卡在启动中`() {
        val failing =
            object : VoiceBridge {
                override fun start(
                    cfg: BridgeConfig,
                    onEvent: (VoiceEvent) -> Unit,
                    onExit: (Int?) -> Unit,
                ) = throw java.io.IOException("Cannot run program \"node\"")

                override fun send(command: VoiceCommand) = false

                override fun stopProcess() = Unit
            }
        val (nd, id) = detectorWith()
        val service =
            VoiceDictationService(
                nodeDetector = nd,
                installationSource = id,
                bridgeFiles = VoiceBridgeFiles(tmp.root) { ByteArray(1) },
                settings = VoiceSettings(),
                bridgeFactory = { failing },
                productId = "macos_trunk",
            )

        val r = service.toggle()

        assertTrue(r is VoiceToggleResult.Unavailable)
        assertEquals(VoiceState.UNAVAILABLE, service.state)
    }

    @Test
    fun `每句都识别时只在版本变化那一次写设置`() {
        val bridge = FakeBridge()
        val settings = VoiceSettings()
        var notifications = 0
        settings.addListener { notifications++ }
        val service = newService(bridge, settings = settings)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        repeat(3) { bridge.emit(VoiceEvent.Final("第${it}句。")) }

        assertEquals(1, notifications)
    }
}
