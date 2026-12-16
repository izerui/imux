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
 * 会话保温的状态，每个 Claude 标签一份，按标签 id 记；规则全在 KeepaliveRules.kt。不存档：IDE 重启时 Claude Code 也重启。
 *
 * 入口：启动 Claude Code（[launched]）、终端结束或关标签（[closed]）、按钮（[enable] / [disable] / [view]）、
 * mod 经 imux 会话入口发来的报告（[keepaliveModReply] → [onMod]）。所有读写排队（`@Synchronized`）：界面线程上的点开、点关
 * 和后台线程上 mod 的报告不会交错。状态变了就在 [changes] 里发出标签 id，按钮据此刷新。
 */
@Service(Service.Level.PROJECT)
internal class CacheKeepaliveService(private val autoDuration: () -> Duration?) {
    /** 平台创建服务时用这个：自动保温时长取自设置。 */
    @Suppress("unused")
    constructor() : this({ keepaliveAutoDuration() })

    private val tabs = HashMap<String, KeepaliveTab>()

    /** Claude Code 的空闲自动压缩开没开，按工程记；mod 报到和每轮结束时读（见 [keepaliveModReply]）。没读到时按开着算。 */
    private var idleCompaction = true
    private val changed = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val changes: SharedFlow<String> = changed

    private fun env(running: Boolean) = KeepaliveEnv(running, idleCompaction, autoDuration())

    /** 只改启动时登记过的标签：关标签之后的刷新和迟到的报告不会把状态重建出来。没登记过的返回 null。 */
    private fun update(tabId: String, running: Boolean, now: Instant, change: (KeepaliveTab, KeepaliveEnv) -> KeepaliveTab): KeepaliveTab? {
        val env = env(running)
        val before = tabs[tabId] ?: return null
        val after = keepaliveSettle(change(keepaliveSettle(before, env, now), env), env, now)
        tabs[tabId] = after
        if (after != before) changed.tryEmit(tabId)
        return after
    }

    /** imux 启动这个标签的 Claude Code；[warmer] 是这次检测到的别的保温插件（这时没带 mod）。 */
    @Synchronized
    fun launched(tabId: String, warmer: String?, now: Instant = Instant.now()) {
        tabs[tabId] = keepaliveLaunched(warmer, now)
        changed.tryEmit(tabId)
    }

    /** 终端结束或关标签（启动时那份贡献释放时调用）：这个标签的状态整个删掉。 */
    @Synchronized
    fun closed(tabId: String) {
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
    fun setIdleCompaction(enabled: Boolean) {
        idleCompaction = enabled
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
        return keepaliveView(tab, env(running), now)
    }

    /** mod 报来的事；回它几点再来问、现在续不续。mod 能报告，说明终端在运行。 */
    @Synchronized
    fun onMod(tabId: String, event: KeepaliveEvent, now: Instant = Instant.now()): KeepaliveReply {
        val tab = update(tabId, running = true, now) { tab, env -> tab.onEvent(event, env, now) } ?: return KeepaliveReply(null, false)
        // 只有 mod 定时来问、且模型没在生成时才可能回「现在续」。
        return keepaliveReply(tab, env(running = true), now, asking = event is KeepaliveEvent.Ask && !event.busy)
    }

    companion object {
        fun getInstance(project: Project): CacheKeepaliveService = project.getService(CacheKeepaliveService::class.java)
    }
}

/**
 * mod 的报告（正文 `imux_keepalive` 的值，见方案第 4.6 节）。认不出的返回 null。[tier] 是 imux 为这个会话读到的档位。
 */
internal fun parseKeepaliveEvent(json: JsonObject, tier: KeepaliveTier?): KeepaliveEvent? {
    fun text(key: String) = json.get(key)?.takeIf { it.isJsonPrimitive }?.asString
    fun time(key: String) = json.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.let(Instant::ofEpochMilli)
    val sessionId = text("sessionId")?.takeIf(String::isNotBlank)
    return when (text("event")) {
        "hello" -> KeepaliveEvent.Hello(sessionId)
        "turn" -> time("at")?.let { KeepaliveEvent.Turn(sessionId, it, tier) }
        "ask" -> KeepaliveEvent.Ask(sessionId, time("at"), tier, busy = json.get("busy")?.takeIf { it.isJsonPrimitive }?.asBoolean == true)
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
 * imux 会话入口收到 mod 的报告（[tabId] 是令牌对应的标签）。报到和每轮结束时在后台线程读一次空闲压缩设置；
 * 会话换了或还没读到档位时，按「工程目录 + 会话 id」直接读会话记录，找不到再查会话列表。状态都在内存里，不上界面线程。
 *
 * 这条通道只接 Claude Code 里的保温 mod（`--plugin-dir` 加载，见 [CacheKeepaliveLaunchContributor]）：会话 id 是它报的，
 * 记录目录、空闲压缩设置都是 Claude 的。`supportsCacheKeepalive` 只决定哪家有保温按钮、启动时带不带 mod；别家要保温得另做
 * 报告通道并在这里按家分派，不是打开开关就能走这条路。会话列表里查到的记录按它自己那家的格式读，读法与文件格式始终对得上。
 */
internal suspend fun keepaliveModReply(project: Project, tabId: String, json: JsonObject): JsonObject {
    val service = CacheKeepaliveService.getInstance(project)
    val type = json.get("event")?.takeIf { it.isJsonPrimitive }?.asString
    val sessionId = json.get("sessionId")?.takeIf { it.isJsonPrimitive }?.asString
    if (type == "hello" || type == "turn") {
        val compaction = withContext(Dispatchers.IO) {
            idleCompactionEnabled(com.github.izerui.imux.session.AgentHomes.current().claude, project.basePath)
        }
        service.setIdleCompaction(compaction)
    }
    val tier = if (sessionId != null && (type == "turn" || type == "ask") && service.needsTier(tabId, sessionId)) {
        withContext(Dispatchers.IO) {
            // 记录连同它的格式一起取：Claude 目录里直接找到的按 Claude 读，会话列表里查到的按那份记录所属的那家读。
            val record = claudeTranscriptOf(com.github.izerui.imux.session.AgentHomes.current().claude, project.basePath, sessionId)
                ?.let { AgentType.CLAUDE to it }
                ?: com.github.izerui.imux.monitor.SessionMonitor.getInstance(project).model.sessionOf(sessionId)
                    ?.takeIf { it.agentType.supportsCacheKeepalive }?.let { it.agentType to it.filePath }
            record?.let { (agent, path) -> keepaliveTierOf(com.github.izerui.imux.session.readPromptCacheEstimate(agent, path)) }
        }
    } else null
    val event = parseKeepaliveEvent(json, tier) ?: return idleKeepaliveReply()
    return service.onMod(tabId, event).toJson()
}
