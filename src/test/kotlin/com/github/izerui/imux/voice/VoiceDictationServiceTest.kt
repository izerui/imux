package com.github.izerui.imux.voice

import com.github.izerui.imux.voice.VoiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
        @Volatile override var running = false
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

        override fun send(command: VoiceCommand) {
            commands.add(command)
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
        val volumes = mutableListOf<Double>()
        val errors = mutableListOf<String>()
        val notices = mutableListOf<String>()

        override fun onState(state: VoiceState) {
            states.add(state)
        }

        override fun onTemp(text: String) {
            temps.add(text)
        }

        override fun onVolume(value: Double) {
            volumes.add(value)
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
            SogouInstallation("/Applications/sogou.app", "1.0.12", "/arch"),
        ),
    ): Pair<NodeRuntimeDetector, VoiceInstallationSource> {
        val nodeDetector =
            NodeRuntimeDetector(
                // node 放进 PATH，且只有它“可执行”，保证探测唯一命中这个路径
                pathEnv = node?.path?.substringBeforeLast('/').orEmpty(),
                home = tmp.root.absolutePath,
                isExecutable = { node != null && it == node.path },
                runVersion = { node?.version },
            )
        val installDetector = VoiceInstallationSource { result }
        return nodeDetector to installDetector
    }

    private fun newService(
        bridge: FakeBridge,
        node: NodeExecutable? = NodeExecutable("/usr/local/bin/node", "22.22.0"),
        result: DetectionResult = DetectionResult.Found(
            SogouInstallation("/Applications/sogou.app", "1.0.12", "/arch"),
        ),
        settings: VoiceSettings = VoiceSettings(),
    ): VoiceDictationService {
        val (nd, id) = detectorWith(node, result)
        return VoiceDictationService(
            scope = CoroutineScope(Dispatchers.Unconfined),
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

    @Test
    fun `就绪并开始后进入录音状态并把临时结果与音量转给监听者`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink()
        service.recordWith(sink)

        val r = service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.emit(VoiceEvent.Volume(0.3))
        bridge.emit(VoiceEvent.Temp("今天"))

        assertTrue(r is VoiceToggleResult.NowIn)
        assertEquals(VoiceState.RECORDING, service.state)
        assertEquals(listOf(0.3), sink.volumes)
        assertEquals(listOf("今天"), sink.temps)
    }

    @Test
    fun `稳定句作为最终结果转给监听者并记录可用版本`() = runBlocking {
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
    fun `停止并收到完成后回到空闲`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)

        service.toggle()
        assertEquals(VoiceState.STOPPING, service.state)
        bridge.emit(VoiceEvent.Complete)
        assertEquals(VoiceState.IDLE, service.state)
        assertTrue(bridge.commands.contains(VoiceCommand.Stop))
    }

    @Test
    fun `取消后本轮最终结果不投递给监听者`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)

        service.cancel()
        bridge.emit(VoiceEvent.Final("不该出现的字"))
        bridge.emit(VoiceEvent.Complete)

        assertTrue(sink.finals.isEmpty())
        assertTrue(bridge.commands.contains(VoiceCommand.Cancel))
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `进程中途退出时进入错误状态并允许再次开始`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        val sink = RecordingSink().also { service.addSink(it) }
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        bridge.die(1)

        assertEquals(VoiceState.ERROR, service.state)
        assertTrue(sink.errors.isNotEmpty())

        // 再开始：新的一轮能重新启动
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        assertEquals(VoiceState.RECORDING, service.state)
    }

    @Test
    fun `找不到 node 时返回带原因的不可用结果`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge, node = null)
        val r = service.toggle()
        assertTrue(r is VoiceToggleResult.Unavailable)
        assertTrue((r as VoiceToggleResult.Unavailable).reason.contains("node", ignoreCase = true))
        assertEquals(VoiceState.UNAVAILABLE, service.state)
        assertTrue(bridge.startedConfigs.isEmpty())
    }

    @Test
    fun `未装搜狗时返回带原因的不可用结果`() = runBlocking {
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
    fun `搜狗版本与上次可用版本不同时给出非阻断提示但仍启动`() = runBlocking {
        val bridge = FakeBridge()
        val settings = VoiceSettings().apply { update { it.copy(lastWorkingVersion = "1.0.10") } }
        val service =
            newService(
                bridge,
                result = DetectionResult.Found(
                    SogouInstallation("/Applications/sogou.app", "1.0.99", "/arch"),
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
    fun `启动桥时把节点脚本搜狗路径和产品参数都传到位`() = runBlocking {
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
        assertTrue(bridge.commands.contains(VoiceCommand.Start))
    }

    @Test
    fun `关闭设置立即停止录音并拒绝迟到结果`() = runBlocking {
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
    fun `就绪前停止不会被迟到的就绪事件重新开启`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        bridge.emit(VoiceEvent.Started)
        assertTrue(bridge.exited)
        assertTrue(bridge.commands.none { it == VoiceCommand.Start })
        assertEquals(VoiceState.IDLE, service.state)
    }

    @Test
    fun `正常完成后关闭本轮桥进程`() = runBlocking {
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
    fun `关闭服务后迟到的最终结果不再投递`() = runBlocking {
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
    fun `关闭服务时桥进程被停止`() = runBlocking {
        val bridge = FakeBridge()
        val service = newService(bridge)
        service.toggle()
        bridge.emit(VoiceEvent.Ready)
        service.shutdown()
        assertTrue(bridge.exited)
    }
}
