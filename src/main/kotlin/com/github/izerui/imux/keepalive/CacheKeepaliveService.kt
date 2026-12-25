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
    /** 这家智能体的这个会话此刻是否回答已打完、后台任务还在跑（见 [KeepaliveFormat.awaitingBackground]）。 */
    private val awaitingBackground: (AgentType, String) -> Boolean = { _, _ -> false },
    /** 设置里开了「保温到期前压缩对话」（见 [KeepaliveEnv.compactAtEnd]，还要这家做得到）。 */
    private val compactAtEnd: () -> Boolean = { false },
    private val autoDuration: () -> Duration?,
) {
    /** 平台创建服务时用这个：自动保温时长、起步上下文取自设置，后台任务状态取自这个工程的会话监控。 */
    @Suppress("unused")
    constructor(project: Project) : this(
        { keepaliveMinTokens() },
        { agent, sessionId -> KeepaliveFormat.forAgent(agent)?.awaitingBackground(project, sessionId) == true },
        { keepaliveCompactAtEnd() },
        { keepaliveAutoDuration() },
    )

    private val tabs = HashMap<String, KeepaliveTab>()

    /** 每个标签是哪家智能体：空闲压缩按家记，判断时按标签所属的那家取。 */
    private val agents = HashMap<String, AgentType>()

    /** 各家的空闲自动压缩开没开，按工程、按家记；续问器报到和每轮结束时读（见 [keepaliveModReply]）。没读到时按开着算。 */
    private val idleCompaction = HashMap<AgentType, Boolean>()
    private val changed = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val changes: SharedFlow<String> = changed

    /** 判断用的外部条件；后台任务按判断时这个标签的会话现查（终端没在运行时不算）。 */
    private fun env(tabId: String, running: Boolean): KeepaliveEnv {
        val agent = agents[tabId]
        return KeepaliveEnv(
            running, agent?.let { idleCompaction[it] } ?: true, autoDuration(), minTokens(),
            background = { sessionId -> running && agent != null && awaitingBackground(agent, sessionId) },
            compactAtEnd = agent?.let { KeepaliveFormat.forAgent(it)?.compactsAtEnd } == true && compactAtEnd(),
        )
    }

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
        update(tabId, running = true, now) { tab, _ -> tab.disabled(now) }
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

    /** 续问器报来的状态；回它几点再来问、现在续不续。续问器能报告，说明终端在运行。 */
    @Synchronized
    fun onMod(tabId: String, report: KeepaliveReport, now: Instant = Instant.now()): KeepaliveReply {
        val tab = update(tabId, running = true, now) { tab, env -> tab.onReport(report, env, now) } ?: return KeepaliveReply(null, false)
        return keepaliveReply(tab, report, env(tabId, running = true), now)
    }

    /** 这份报告来时要不要重读一次这家的空闲压缩设置：续问器刚报到（新实例）或这期间结束了一轮。 */
    @Synchronized
    fun needsCompactionCheck(tabId: String, instance: String?, turnEndAt: Instant?): Boolean =
        tabs[tabId].let { it == null || it.instance != instance || it.turnEndAt != turnEndAt }

    companion object {
        fun getInstance(project: Project): CacheKeepaliveService = project.getService(CacheKeepaliveService::class.java)
    }
}

/**
 * 续问器的报告（正文 `imux_keepalive` 的值）：它眼下的完整状态，字段含义见 [KeepaliveReport]。
 *
 * ```
 * {"instance": "…", "seq": 17, "kind": "state" | "ask", "sessionId": "…" | null, "warmable": true,
 *  "inTurn": true, "askingAt": 毫秒 | null, "turnEndAt": 毫秒 | null, "epoch": 1, "epochReason": "compact" | "endCompact" | "model" | null, "epochAt": 毫秒 | null,
 *  "sessionAt": 毫秒 | null,
 *  "last": {"at": 毫秒, "promptTokens": 123456} | null, "busyAt": 毫秒 | null,
 *  "warm": {"at": 毫秒, "outcome": "warmed" | "lost" | "failed", "lostStreak": 0} | null}
 * ```
 * 认不出（没有编号、种类不对）的返回 null；续的结果缺项、不认识时按没续过算。[tier] 是 imux 为这个会话读到的档位。
 */
internal fun parseKeepaliveReport(json: JsonObject, tier: KeepaliveTier?): KeepaliveReport? {
    fun prim(key: String, from: JsonObject = json) = from.get(key)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
    fun text(key: String, from: JsonObject = json) = prim(key, from)?.asString?.takeIf(String::isNotBlank)
    fun number(key: String, from: JsonObject = json) = prim(key, from)?.takeIf { it.isNumber }?.asLong
    fun time(key: String, from: JsonObject = json) = number(key, from)?.let(Instant::ofEpochMilli)
    fun flag(key: String) = prim(key)?.takeIf { it.isBoolean }?.asBoolean
    fun obj(key: String) = json.get(key)?.takeIf { it.isJsonObject }?.asJsonObject
    val seq = number("seq") ?: return null
    val kind = when (text("kind")) {
        "state" -> KeepaliveReport.Kind.STATE
        "ask" -> KeepaliveReport.Kind.ASK
        else -> return null
    }
    val last = obj("last")
    val warm = obj("warm")?.let { w ->
        val at = time("at", w)
        val outcome = text("outcome", w)?.takeIf { it in setOf("warmed", "lost", "failed") }
        if (at == null || outcome == null) null else KeepaliveWarm(at, outcome, number("lostStreak", w)?.toInt() ?: 0)
    }
    return KeepaliveReport(
        instance = text("instance"),
        seq = seq,
        kind = kind,
        sessionId = text("sessionId"),
        // 只有 freehand 的续问器报；没有或不是布尔值按续得了算（Claude 的 mod 不报）
        warmable = flag("warmable") ?: true,
        inTurn = flag("inTurn") ?: false,
        askingAt = time("askingAt"),
        turnEndAt = time("turnEndAt"),
        epoch = number("epoch")?.toInt() ?: 0,
        epochReason = text("epochReason"),
        epochAt = time("epochAt"),
        sessionAt = time("sessionAt"),
        lastAt = last?.let { time("at", it) },
        prompt = last?.let { number("promptTokens", it) }?.takeIf { it > 0 },
        busyAt = time("busyAt"),
        warm = warm,
        tier = tier,
    )
}

/**
 * 回续问器的正文：`{"seq": 对应那份报告的编号, "wakeAt": 毫秒数或 null, "warm": 续不续, "compact": 用压缩代替这次续}`。
 * 续问器只认对它最后发出的那份报告的回复（编号对得上），晚到的旧回复不覆盖新的安排。
 */
internal fun KeepaliveReply.toJson(seq: Long?): JsonObject = JsonObject().apply {
    if (seq == null) add("seq", JsonNull.INSTANCE) else addProperty("seq", seq)
    if (wakeAt == null) add("wakeAt", JsonNull.INSTANCE) else addProperty("wakeAt", wakeAt.toEpochMilli())
    addProperty("warm", warm)
    addProperty("compact", compact)
}

/** 不用再问、也不续（IDE 侧出了意外、报告认不出时用）。 */
internal fun idleKeepaliveReply(seq: Long? = null): JsonObject = KeepaliveReply(null, false).toJson(seq)

/**
 * imux 会话入口收到续问器的报告（[tabId] 是令牌对应的标签，[agentType] 是标签里的智能体）。报到和每轮结束时在后台线程读一次
 * 这家的空闲压缩设置；会话换了或还没读到档位时，按「工程目录 + 会话 id」直接读这家的会话记录，找不到再查会话列表。
 * 状态都在内存里，不上界面线程。各家的读法见 [KeepaliveFormat]；不支持保温的智能体直接回「不用再问」。
 */
internal suspend fun keepaliveModReply(project: Project, tabId: String, agentType: AgentType, json: JsonObject): JsonObject {
    val seq = json.get("seq")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
    val format = KeepaliveFormat.forAgent(agentType) ?: return idleKeepaliveReply(seq)
    val service = CacheKeepaliveService.getInstance(project)
    // 先按不带档位解析一遍，认不出就不用读任何东西。
    val bare = parseKeepaliveReport(json, null) ?: return idleKeepaliveReply(seq)
    if (service.needsCompactionCheck(tabId, bare.instance, bare.turnEndAt)) {
        val compaction = withContext(Dispatchers.IO) {
            format.idleCompaction(com.github.izerui.imux.session.AgentHomes.current(), project.basePath)
        }
        service.setIdleCompaction(agentType, compaction)
    }
    val sessionId = bare.sessionId
    val tier = if (sessionId != null && bare.lastAt != null && service.needsTier(tabId, sessionId)) {
        withContext(Dispatchers.IO) {
            // 先按位置算这家的记录；还没写出来就查会话列表，只认同一家的会话，读法与文件格式始终对得上。
            val transcript = format.transcriptOf(com.github.izerui.imux.session.AgentHomes.current(), project.basePath, sessionId)
                ?: com.github.izerui.imux.monitor.SessionMonitor.getInstance(project).model.sessionOf(sessionId)
                    ?.takeIf { it.agentType == agentType }?.filePath
            transcript?.let { keepaliveTierOf(com.github.izerui.imux.session.readPromptCacheEstimate(agentType, it)) }
        }
    } else null
    return service.onMod(tabId, bare.copy(tier = tier)).toJson(bare.seq)
}
