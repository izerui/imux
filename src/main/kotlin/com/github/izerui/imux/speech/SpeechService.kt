package com.github.izerui.imux.speech

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.terminal.SessionDecorations
import com.github.izerui.imux.terminal.TerminalHost
import com.github.izerui.imux.turn.TurnEventsListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** 朗读开在哪个会话上：用标签的固有 id 认，会话 id 会随 /clear、/new 变化。 */
data class SpeechTarget(
    val project: Project,
    val tabId: String,
    val agentType: AgentType,
)

/** 朗读当前的样子，给按钮、提示条和 MCP 用。 */
data class SpeechSnapshot(
    val target: SpeechTarget?,
    val speaking: Boolean,
    /** 最近一次没念出来的原因；用户重试、关掉朗读或下一段念成功后清除。 */
    val error: String?,
    /** 用户说了停止口令：这一轮后面的话都不念，等用户的话发出去（或新一轮开始）再念新的回复。 */
    val heldForUser: Boolean = false,
)

/** 朗读状态变化。在 EDT 上回调。 */
fun interface SpeechStateListener {
    fun changed(snapshot: SpeechSnapshot)
}

/**
 * 把一个会话里 AI 写下的话念出来。同一时刻只念一个会话：在别的会话打开，原来的那个自动停下。
 *
 * 文字来源是会话记录（与手机桥接用同一套解码器，三个 CLI 都支持），每 [POLL_MS] 毫秒读一次新增内容，
 * 所以是「写下一段念一段」，不是逐字。只读、旁路，不碰桥接、轮次监控的读取位置。
 *
 * 有进就有出：
 * - 开：会话右上角喇叭、终端右键菜单、会话面板右键、MCP 工具；同一个入口再按一次就关。
 * - 关：上述入口；会话标签关闭、工程关闭、设置里关掉总开关时自动关闭。
 * - 和语音听写同时开：念的时候归朗读（[isReadingAloud]），听写只听停止口令（「暂停」「停下」……），识别的字不显示、不发送；
 *   用户说了口令就停声（[stopForUser]），这一轮后面的都不念，接下来是用户说话的时间；
 *   用户的话发出去（[userSent]）或新一轮开始后，才念新的回复。
 * - 失败：如实显示原因，提示条上可以重试这一段或关闭朗读。
 */
@Service(Service.Level.APP)
class SpeechService(
    private val scope: CoroutineScope,
) : Disposable,
    SpeechControl {
    private val settings get() = SpeechSettings.getInstance()
    private val listeners = CopyOnWriteArrayList<SpeechStateListener>()

    @Volatile
    override var snapshot = SpeechSnapshot(null, speaking = false, error = null)
        private set

    override val featureEnabled: Boolean get() = settings.state.enabled

    private var reader: Job? = null

    /**
     * 读取代次：每次开始、停止读取都加一。读取协程是协作式取消，停止的一刻它可能正处在一次读取中途，
     * 带着自己的代次去入队、改状态，过期的就作废，免得关掉之后还念出一段、换会话时先念出原会话的话。
     */
    @Volatile
    private var readerToken = 0L
    private var readerDisposable: Disposable? = null
    private var failedText: String? = null
    private val turnCompleted = AtomicBoolean(false)

    /** 正在读的会话 id，供「本轮完成」信号比对；只由读取协程写。 */
    @Volatile
    private var readingSessionId: String? = null

    private val player =
        SpeechPlayer(
            scope,
            OpenAiSpeechSynthesizer({
                val state = settings.state
                SpeechRequest(state.endpoint, SpeechKeyStore.effective(state.endpoint), state.voice, state.speed)
            }),
            Mp3AudioOut(),
            object : SpeechPlayerListener {
                override fun speaking(
                    active: Boolean,
                    generation: Long,
                ) = onEdt {
                    // 已被清空（跳过、换会话、关闭）的那一批晚到的回调不再改状态
                    if (!playerIsCurrent(generation)) return@onEdt
                    if (active) failedText = null
                    publish(snapshot.copy(speaking = active, error = if (active) null else snapshot.error))
                }

                override fun failed(
                    text: String,
                    failure: SpeechFailure,
                    generation: Long,
                ) = onEdt {
                    LOG.info("朗读失败：${failure.message}", failure.cause)
                    if (!playerIsCurrent(generation) || snapshot.target == null) return@onEdt
                    failedText = text
                    publish(snapshot.copy(speaking = false, error = failure.message))
                }
            },
        )

    private fun playerIsCurrent(generation: Long): Boolean = player.isCurrent(generation)

    /**
     * 朗读这一阵是否还在「归朗读」的时段：正在念，或刚念完 [SpeechPlayer.ECHO_TAIL_MS] 内（识别比出声慢，
     * 这时收到的多半还是喇叭声）。这段时间里语音听写只听停止口令，识别出的文字一律不显示、不发送。
     * 用户已经喊停（[heldForUser]）后不算：接下来是用户说话的时间。可在任意线程调用。
     */
    fun isReadingAloud(): Boolean = !heldForUser && player.echoReference() != null

    /** 正在念、刚念过的原文：喇叭里本来就有的词不能当成用户的停止口令。 */
    fun spokenText(): List<String> = player.echoReference().orEmpty()

    /**
     * 用户说了停止口令：立刻停声，这一轮后面的都不念，等用户的话发出去（[userSent]）或新一轮开始再念新的回复。
     * 可在任意线程调用。
     */
    fun stopForUser() {
        // 先置位再清：清空后读取协程再入队的，会在锁里看到这个标记而被丢掉
        heldForUser = true
        player.clear()
        onEdt { if (snapshot.target != null) publish(snapshot.copy(heldForUser = true)) }
    }

    /**
     * 用户的话发出去了，或者不发了（取消、什么也没说）：不再等，之后 AI 写下的照常念。
     * 喊停期间 AI 写下的已经丢掉，不补念。可在任意线程调用。
     */
    fun userSent() {
        if (!heldForUser) return
        heldForUser = false
        onEdt { if (snapshot.target != null) publish(snapshot.copy(heldForUser = false)) }
    }

    /**
     * 用户喊停了，还没把话发出去：AI 这期间写下的都不念。入队在播放器的锁里核对它，
     * 与 [stopForUser] 先置位再清队列配合，不会漏过一段。
     */
    @Volatile
    private var heldForUser = false

    @Volatile
    private var featureWasEnabled = SpeechSettings.getInstance().state.enabled

    private val settingsListener: (SpeechSettingsState) -> Unit = { state ->
        if (state.enabled != featureWasEnabled) {
            featureWasEnabled = state.enabled
            onEdt {
                if (!state.enabled) disable()
                // 总开关决定喇叭显不显示：没在朗读时 disable() 什么都不发布，这里要主动让所有会话的图标组刷新，
                // 否则取消勾选后喇叭还留着、重新勾选后也不出现，要等下一次别的刷新
                SessionDecorations.changed()
            }
        }
    }

    init {
        settings.addListener(settingsListener)
    }

    fun addListener(
        parent: Disposable,
        listener: SpeechStateListener,
    ) {
        listeners.add(listener)
        Disposer.register(parent) { listeners.remove(listener) }
    }

    fun isTarget(
        project: Project,
        tabId: String,
    ): Boolean = snapshot.target?.let { it.project == project && it.tabId == tabId } == true

    override fun isTarget(target: SpeechTarget): Boolean = isTarget(target.project, target.tabId)

    /** 会话上的开关：开在这个会话上就关，否则转到这个会话。须在 EDT 调用。 */
    fun toggle(target: SpeechTarget) {
        if (isTarget(target.project, target.tabId)) disable() else enable(target)
    }

    /** 在 [target] 上开始朗读；开在别的会话上的先停下。须在 EDT 调用。返回是否真的改变了状态。 */
    override fun enable(target: SpeechTarget): Boolean {
        if (isTarget(target.project, target.tabId)) return false
        if (!settings.state.enabled) return false
        stopReading()
        startReading(target)
        publish(SpeechSnapshot(target, speaking = false, error = null))
        return true
    }

    /** 关掉朗读，立即停声。须在 EDT 调用。返回之前是否开着。 */
    override fun disable(): Boolean {
        if (snapshot.target == null) return false
        stopReading()
        publish(SpeechSnapshot(null, speaking = false, error = null))
        return true
    }

    /** 提示条上的「重试」：重新念没念出来的那一段。 */
    fun retry() {
        val text = failedText ?: return
        failedText = null
        publish(snapshot.copy(error = null))
        player.enqueue(listOf(text))
    }

    /** 会话标签的界面被释放：会话真的关了才关朗读（拖动标签会先拆后建，那时会话还在）。 */
    fun tabReleased(
        project: Project,
        tabId: String,
    ) = onEdt {
        if (!isTarget(project, tabId)) return@onEdt
        val open = !project.isDisposed && project.serviceIfCreated<TerminalHost>()?.openTabsByTabId()
            ?.containsKey(tabId) == true
        if (!open) disable()
    }

    private fun startReading(target: SpeechTarget) {
        val disposable = Disposer.newDisposable("imux speech reader")
        readerDisposable = disposable
        if (!target.project.isDisposed) {
            target.project.messageBus.connect(disposable).subscribe(
                TurnEventsListener.TOPIC,
                object : TurnEventsListener {
                    override fun turnCompleted(sessionId: String) {
                        // 同一工程里别的会话完成不算
                        if (sessionId == readingSessionId) turnCompleted.set(true)
                    }

                    override fun turnWaiting(
                        sessionId: String,
                        reason: String?,
                    ) = Unit
                },
            )
        }
        val enabledAt = Instant.now()
        readingSessionId = null
        turnCompleted.set(false)
        val token = ++readerToken
        reader = scope.launch(Dispatchers.IO) { read(target, enabledAt, token) }
    }

    private fun stopReading() {
        // 先作废代次，再清队列：还在读的旧协程之后的入队都会被 enqueue 的锁内检查挡掉
        readerToken++
        heldForUser = false
        reader?.cancel()
        reader = null
        readerDisposable?.let {
            readerDisposable = null
            // 先置空再释放：释放回调里的 disable() 看到的已是新状态
            Disposer.dispose(it)
        }
        failedText = null
        // 朗读关掉或换会话：不再算朗读时段，用户马上说的话照常听写
        player.clear(forget = true)
    }

    private suspend fun read(
        target: SpeechTarget,
        enabledAt: Instant,
        token: Long,
    ) = kotlinx.coroutines.coroutineScope {
        val feed = SpeechFeed { settings.state.finalOnly }
        val transcripts = ApplicationManager.getApplication().getService(SpeechTranscripts::class.java)
        var tail: SpeechTranscriptCursor? = null
        var sessionId: String? = null
        var sawSession = false
        while (isActive) {
            // 单次读取出错（会话列表正在刷新、文件被替换的瞬间……）只记日志、下一拍再读，
            // 不能让读取悄悄停掉而按钮还显示开着
            val step =
                runCatching {
                    val project = target.project
                    val key =
                        if (project.isDisposed) null else project.serviceIfCreated<TerminalHost>()?.openTabsByTabId()
                            ?.get(target.tabId)
                    if (key == null) {
                        // 标签已关闭或工程已关闭：朗读随之关闭
                        onEdt { if (snapshot.target == target) disable() }
                        return@runCatching false
                    }
                    if (key != sessionId) {
                        val file = project.serviceIfCreated<SessionMonitor>()?.model?.sessionOf(key)
                        if (file != null) {
                            // 开启之后才出现的会话（新建、/clear、/new）从头读；其余从末尾读，不念历史
                            val fromStart = file.createdAt.isAfter(enabledAt) || (sawSession && isFreshSession(
                                file.createdAt,
                                Instant.now()
                            ))
                            val next = transcripts.open(file.filePath, target.agentType, file.createdAt, fromStart)
                            if (sawSession) player.clear()
                            feed.reset()
                            tail = next
                            sessionId = key
                            if (token == readerToken) readingSessionId = key
                            sawSession = true
                        }
                    }
                    tail?.let { current ->
                        val commands = feed.accept(current.poll()).toMutableList()
                        if (turnCompleted.getAndSet(false)) feed.turnCompleted()?.let { commands += it }
                        commands.forEach { run(it, token) }
                    }
                    true
                }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LOG.warn("朗读读取会话记录出错，下一拍重试", e)
                    true
                }
            if (!step) break
            delay(POLL_MS)
        }
    }

    private fun run(
        command: SpeechCommand,
        token: Long,
    ) {
        if (token != readerToken) return
        when (command) {
            SpeechCommand.Clear -> {
                player.clear()
                // 新的一轮开始（多半就是用户刚发出的话）：不再等
                userSent()
            }

            is SpeechCommand.Speak -> {
                val clean = SpeechTextCleaner.clean(command.text, placeholders())
                // 代次与「等用户说完」都在队列锁里再核对一次，见 SpeechPlayer.enqueue
                player.enqueue(SpeechChunker.split(clean)) { token == readerToken && !heldForUser }
            }
        }
    }

    private fun placeholders() =
        SpeechPlaceholders(
            code = ImuxBundle.message("speech.placeholder.code"),
            table = ImuxBundle.message("speech.placeholder.table"),
            link = ImuxBundle.message("speech.placeholder.link"),
        )

    private fun publish(next: SpeechSnapshot) {
        if (next == snapshot) return
        snapshot = next
        listeners.forEach { it.changed(next) }
        SessionDecorations.changed()
    }

    private fun onEdt(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) action() else app.invokeLater({ action() }, ModalityState.any())
    }

    override fun dispose() {
        // 读取的订阅（挂在工程消息总线上）一并释放，插件卸载时不留监听
        settings.removeListener(settingsListener)
        stopReading()
    }

    companion object {
        private const val POLL_MS = 400L

        /** 会话迁移（/clear、/new）到的是刚建的会话：从头念它的首轮；回到旧会话则从末尾开始。 */
        internal fun isFreshSession(
            createdAt: Instant,
            now: Instant,
        ): Boolean = !createdAt.isBefore(now.minusSeconds(60))

        private val LOG = logger<SpeechService>()

        fun getInstance(): SpeechService = ApplicationManager.getApplication().getService(SpeechService::class.java)
    }
}
