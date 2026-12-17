package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant

/**
 * 会话保温的状态，每个支持保温的标签一份，按标签 id 记；规则全在 KeepaliveRules.kt，各家不同的接法在 [KeepaliveFormat]。
 * 不存档：IDE 重启时智能体也重启。
 *
 * 入口：启动智能体（[launched]）、终端结束或关标签（[closed]）、按钮（[enable] / [disable] / [view]）、
 * 续问器（Claude 是 mod）经 imux 会话入口发来的报告（[keepaliveModReply] → [onMod]）。所有读写排队（`@Synchronized`）：界面线程上的点开、点关
 * 和后台线程上 mod 的报告不会交错。状态变了就在 [changes] 里发出标签 id，按钮据此刷新。
 */
@Service(Service.Level.PROJECT)
internal class CacheKeepaliveService(
    /** 设置里的起步上下文（见 [KeepaliveEnv.minTokens]）；放在前面，测试里 `CacheKeepaliveService { null }` 的尾随 lambda 仍是自动时长。 */
    private val minTokens: () -> Long = { 0 },
    private val autoDuration: () -> Duration?,
) {
    /** 平台创建服务时用这个：自动保温时长、起步上下文取自设置。 */
    @Suppress("unused")
    constructor() : this({ keepaliveMinTokens() }, { keepaliveAutoDuration() })

    private val tabs = HashMap<String, KeepaliveTab>()

    /** 每个标签是哪家智能体：空闲压缩按家记，判断时按标签所属的那家取。 */
    private val agents = HashMap<String, AgentType>()

    /** 各家的空闲自动压缩开没开，按工程、按家记；续问器报到和每轮结束时读（见 [keepaliveModReply]）。没读到时按开着算。 */
    private val idleCompaction = HashMap<AgentType, Boolean>()
    private val changed = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val changes: SharedFlow<String> = changed

    private fun env(tabId: String, running: Boolean) =
        KeepaliveEnv(running, agents[tabId]?.let { idleCompaction[it] } ?: true, autoDuration(), minTokens())

    /** 只改启动时登记过的标签：关标签之后的刷新和迟到的报告不会把状态重建出来。没登记过的返回 null。 */
    private fun update(tabId: String, running: Boolean, now: Instant, change: (KeepaliveTab, KeepaliveEnv) -> KeepaliveTab): KeepaliveTab? {
        val env = env(tabId, running)
        val before = tabs[tabId] ?: return null
        val after = keepaliveSettle(change(keepaliveSettle(before, env, now), env), env, now)
        tabs[tabId] = after
        if (after != before) changed.tryEmit(tabId)
        return after
    }

    /** imux 启动这个标签的智能体 [agentType]；[warmer] 是这次检测到的别的保温插件（这时没带续问器）。 */
    @Synchronized
    fun launched(tabId: String, agentType: AgentType, warmer: String?, now: Instant = Instant.now()) {
        agents[tabId] = agentType
        tabs[tabId] = keepaliveLaunched(warmer, now)
        changed.tryEmit(tabId)
    }

    /** 终端结束或关标签（启动时那份贡献释放时调用）：这个标签的状态整个删掉。 */
    @Synchronized
    fun closed(tabId: String) {
        agents.remove(tabId)
        if (tabs.remove(tabId) != null) changed.tryEmit(tabId)
    }

    @Synchronized
    fun enable(tabId: String, duration: Duration, running: Boolean, now: Instant = Instant.now()) {
        update(tabId, running, now) { tab, env -> tab.enabled(duration, env, now) }
    }

    @Synchronized
    fun disable(tabId: String, now: Instant = Instant.now()) {
        update(tabId, running = true, now) { tab, _ -> tab.disabled() }
    }

    /** 屏幕上的标签每秒刷新时从会话记录读到的档位和最后一次请求；[sessionId] 是读的那份会话记录的会话 id。 */
    @Synchronized
    fun setTier(tabId: String, tier: KeepaliveTier?, lastRequest: Instant?, sessionId: String? = null, now: Instant = Instant.now()) {
        if (tier == null) return
        update(tabId, running = true, now) { tab, _ -> tab.withTier(tier, lastRequest, sessionId) }
    }

    /** 这个会话还要不要读一次档位（会话换了，或还没读到）。 */
    @Synchronized
    fun needsTier(tabId: String, sessionId: String): Boolean = tabs[tabId].let { it == null || it.sessionId != sessionId || it.tier == null }

    @Synchronized
    fun setIdleCompaction(agentType: AgentType, enabled: Boolean) {
        idleCompaction[agentType] = enabled
    }

    @Synchronized
    fun tier(tabId: String): KeepaliveTier? = tabs[tabId]?.tier

    /** 缓存最后被用到的时刻（小表倒计时用）。 */
    @Synchronized
    fun last(tabId: String): Instant? = tabs[tabId]?.last

    /** 按钮看到的状态。 */
    @Synchronized
    fun view(tabId: String, running: Boolean, now: Instant = Instant.now()): KeepaliveView {
        val tab = update(tabId, running, now) { tab, _ -> tab } ?: KeepaliveTab()
        return keepaliveView(tab, env(tabId, running), now)
    }

    /** mod 报来的事；回它几点再来问、现在续不续。mod 能报告，说明终端在运行。 */
    @Synchronized
    fun onMod(tabId: String, event: KeepaliveEvent, now: Instant = Instant.now()): KeepaliveReply {
        val tab = update(tabId, running = true, now) { tab, env -> tab.onEvent(event, env, now) } ?: return KeepaliveReply(null, false)
        // 只有 mod 定时来问、且模型没在生成时才可能回「现在续」。
        return keepaliveReply(tab, env(tabId, running = true), now, asking = event is KeepaliveEvent.Ask && !event.busy)
    }

    companion object {
        fun getInstance(project: Project): CacheKeepaliveService = project.getService(CacheKeepaliveService::class.java)
    }
}

/**
 * mod 的报告（正文 `imux_keepalive` 的值，见方案第 4.6 节）。认不出的返回 null。[tier] 是 imux 为这个会话读到的档位。
 * 一轮结束和来问带的 `promptTokens` 是这次请求的整个上下文，用来判断够不够起步值（见 [KeepaliveBlock.Small]）。
 */
internal fun parseKeepaliveEvent(json: JsonObject, tier: KeepaliveTier?): KeepaliveEvent? {
    fun text(key: String) = json.get(key)?.takeIf { it.isJsonPrimitive }?.asString
    fun time(key: String) = json.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.let(Instant::ofEpochMilli)
    val prompt = json.get("promptTokens")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.takeIf { it > 0 }
    val sessionId = text("sessionId")?.takeIf(String::isNotBlank)
    return when (text("event")) {
        // warmable 只有 freehand 的续问器报；没有或不是布尔值按续得了算（Claude 的 mod 不报）
        "hello" -> KeepaliveEvent.Hello(sessionId, warmable = json.get("warmable")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: true)
        "turn" -> time("at")?.let { KeepaliveEvent.Turn(sessionId, it, tier, prompt) }
        "ask" -> KeepaliveEvent.Ask(
            sessionId, time("at"), tier, busy = json.get("busy")?.takeIf { it.isJsonPrimitive }?.asBoolean == true, prompt = prompt,
        )
        "result" -> {
            val outcome = text("outcome")?.takeIf { it in setOf("warmed", "lost", "failed") } ?: return null
            KeepaliveEvent.Result(sessionId, outcome, time("at") ?: return null)
        }
        "ended" -> text("reason")?.takeIf { it in setOf("clear", "resume", "exit", "compact", "model") }?.let { KeepaliveEvent.Ended(sessionId, it) }
        else -> null
    }
}

/** 回 mod 的正文：`{"wakeAt": 毫秒数或 null, "warm": 续不续}`。 */
internal fun KeepaliveReply.toJson(): JsonObject = JsonObject().apply {
    if (wakeAt == null) add("wakeAt", JsonNull.INSTANCE) else addProperty("wakeAt", wakeAt.toEpochMilli())
    addProperty("warm", warm)
}

/** 不用再问、也不续（IDE 侧出了意外时用）。 */
internal fun idleKeepaliveReply(): JsonObject = KeepaliveReply(null, false).toJson()

/**
 * imux 会话入口收到续问器的报告（[tabId] 是令牌对应的标签，[agentType] 是标签里的智能体）。报到和每轮结束时在后台线程读一次
 * 这家的空闲压缩设置；会话换了或还没读到档位时，按「工程目录 + 会话 id」直接读这家的会话记录，找不到再查会话列表。
 * 状态都在内存里，不上界面线程。各家的读法见 [KeepaliveFormat]；不支持保温的智能体直接回「不用再问」。
 */
internal suspend fun keepaliveModReply(project: Project, tabId: String, agentType: AgentType, json: JsonObject): JsonObject {
    val format = KeepaliveFormat.forAgent(agentType) ?: return idleKeepaliveReply()
    val service = CacheKeepaliveService.getInstance(project)
    val type = json.get("event")?.takeIf { it.isJsonPrimitive }?.asString
    val sessionId = json.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString
    if (type == "hello" || type == "turn") {
        val compaction = withContext(Dispatchers.IO) {
            format.idleCompaction(com.github.izerui.imux.session.AgentHomes.current(), project.basePath)
        }
        service.setIdleCompaction(agentType, compaction)
    }
    val tier = if (sessionId != null && (type == "turn" || type == "ask") && service.needsTier(tabId, sessionId)) {
        withContext(Dispatchers.IO) {
            // 先按位置算这家的记录；还没写出来就查会话列表，只认同一家的会话，读法与文件格式始终对得上。
            val transcript = format.transcriptOf(com.github.izerui.imux.session.AgentHomes.current(), project.basePath, sessionId)
                ?: com.github.izerui.imux.monitor.SessionMonitor.getInstance(project).model.sessionOf(sessionId)
                    ?.takeIf { it.agentType == agentType }?.filePath
            transcript?.let { keepaliveTierOf(com.github.izerui.imux.session.readPromptCacheEstimate(agentType, it)) }
        }
    } else null
    val event = parseKeepaliveEvent(json, tier) ?: return idleKeepaliveReply()
    return service.onMod(tabId, event).toJson()
}
