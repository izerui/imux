package com.github.izerui.imux.keepalive

import java.time.Duration
import java.time.Instant

/*
 * 会话保温的全部规则（docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md 第四节），纯函数，不碰平台。
 * imux 是唯一做判断的地方：每个 Claude 标签一份 [KeepaliveTab]，所有变化都经这里的函数；mod 只报告发生的事、按回复来问、
 * 回复说续才续。
 */

/** 一个 Claude 标签的保温状态。跟着这个标签里的 Claude Code 进程走，不存档。 */
internal data class KeepaliveTab(
    /** 这次启动时检测到的别的保温插件（这时 imux 没带上 mod）。 */
    val warmer: String? = null,
    /** 这次启动的 mod 报到过。 */
    val modLoaded: Boolean = false,
    /** 当前会话 id（mod 报来的）；`/clear`、`/resume` 后换新。 */
    val sessionId: String? = null,
    /** 缓存档位（从会话记录读）。 */
    val tier: KeepaliveTier? = null,
    /** 缓存最后被用到的时刻：主对话请求或保温请求发出的时刻，取最晚。 */
    val last: Instant? = null,
    /** 保温到几点；null 是关着。 */
    val until: Instant? = null,
    /** 这次保温是每轮结束自动开的。 */
    val auto: Boolean = false,
    /** 这个会话里用户手动关过：不再自动开，直到手动再开。 */
    val closedByUser: Boolean = false,
    /** 上次停止的原因（expired、failed、relay、compact、model）；下一轮结束或再次打开时清掉。 */
    val stopReason: String? = null,
    /** 连续几次续时缓存已丢失（中转站没保留）。 */
    val lostStreak: Int = 0,
    /** 这次启动的时刻。 */
    val launchedAt: Instant? = null,
    /** 这次启动后会话发过消息（每秒刷新读到的最后一次请求晚于启动）。 */
    val sawRequest: Boolean = false,
)

/** 判断时要用到的外部条件。 */
internal data class KeepaliveEnv(
    /** 标签里的终端在运行。 */
    val running: Boolean,
    /** Claude Code 的空闲自动压缩开着（按工程）。 */
    val idleCompaction: Boolean,
    /** 设置里自动保温的时长；关着为 null。 */
    val auto: Duration?,
)

/** 不能开的原因，按判断先后排列。 */
internal sealed interface KeepaliveBlock {
    data object NotRunning : KeepaliveBlock
    data class OtherWarmer(val name: String) : KeepaliveBlock
    /** 这次启动的 mod 没报到，而会话已经发过消息：Claude Code 低于 2.1.287，或在升级 imux 前启动。 */
    data object NotLoaded : KeepaliveBlock
    data object IdleCompaction : KeepaliveBlock
    /** 没有可续的缓存：还没发过消息、已过期、刚压缩或换了模型。 */
    data object NoCache : KeepaliveBlock
}

/** mod 报来的事。一轮结束和问询里的 `tier` 是 imux 为这个会话读到的档位（读不到为 null）。 */
internal sealed interface KeepaliveEvent {
    val sessionId: String?

    data class Hello(override val sessionId: String?) : KeepaliveEvent
    data class Turn(override val sessionId: String?, val at: Instant, val tier: KeepaliveTier?) : KeepaliveEvent
    /** [busy]：模型正在生成，mod 只是告诉进行中请求的发出时刻，不会续。 */
    data class Ask(override val sessionId: String?, val at: Instant?, val tier: KeepaliveTier?, val busy: Boolean = false) : KeepaliveEvent
    /** [outcome]：warmed、lost（读到的缓存不足一半，已重新写入）、failed。 */
    data class Result(override val sessionId: String?, val outcome: String, val at: Instant) : KeepaliveEvent
    /** [reason]：clear、resume、exit、compact、model。 */
    data class Ended(override val sessionId: String?, val reason: String) : KeepaliveEvent
}

/** 回给 mod 的：几点再来问（null 是不用再问，等下一轮结束的报告），以及现在续不续。 */
internal data class KeepaliveReply(val wakeAt: Instant?, val warm: Boolean)

/** 按钮看到的状态。 */
internal sealed interface KeepaliveView {
    data class On(val until: Instant, val auto: Boolean) : KeepaliveView
    data class Off(val stopReason: String?, val closedByUser: Boolean) : KeepaliveView
    data class Blocked(val block: KeepaliveBlock, val stopReason: String?) : KeepaliveView
}

/** 判为已过期的宽限：离到期不到 5 秒就算过期。 */
private val EXPIRY_MARGIN: Duration = Duration.ofSeconds(5)

/** 该续的时刻离 [KeepaliveTab.last] 多久：档位的 90%，至少提前 10 秒（5 分钟档 4 分 30 秒，1 小时档 54 分钟）。 */
internal fun KeepaliveTier.warmDelay(): Duration = minOf(ttl.multipliedBy(9).dividedBy(10), ttl.minusSeconds(10))

/** 缓存从几点起算已过期；没有请求时为 null。档位不知道时按 5 分钟算。 */
private fun KeepaliveTab.expiresAt(): Instant? = last?.plus((tier ?: KeepaliveTier.FIVE_MINUTES).ttl)?.minus(EXPIRY_MARGIN)

private fun KeepaliveTab.touched(at: Instant?): KeepaliveTab = if (at == null || last?.isAfter(at) == true) this else copy(last = at)

private fun KeepaliveTab.off(reason: String?): KeepaliveTab = copy(until = null, auto = false, stopReason = reason ?: stopReason)

/** 换会话（`/clear`、`/resume`、退出）：只留这次启动的信息。 */
private fun KeepaliveTab.sessionReset(): KeepaliveTab = KeepaliveTab(warmer = warmer, modLoaded = modLoaded, launchedAt = launchedAt, sawRequest = sawRequest)

/** 报来的会话 id 和记着的不一样：先清掉旧会话的状态。 */
private fun KeepaliveTab.forSession(id: String?): KeepaliveTab = when {
    id == null || id == sessionId -> this
    sessionId == null -> copy(sessionId = id)
    else -> sessionReset().copy(sessionId = id)
}

/** 不能开的原因；能开时为 null。 */
internal fun keepaliveBlock(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveBlock? = when {
    !env.running -> KeepaliveBlock.NotRunning
    tab.warmer != null -> KeepaliveBlock.OtherWarmer(tab.warmer)
    // mod 还没报到：这次启动后发过消息才说没加载（恢复的标签刚启动、插件还没来得及报到时，只说先发消息）。
    !tab.modLoaded -> if (tab.sawRequest) KeepaliveBlock.NotLoaded else KeepaliveBlock.NoCache
    tab.tier == KeepaliveTier.ONE_HOUR && env.idleCompaction -> KeepaliveBlock.IdleCompaction
    tab.tier == null || tab.last == null || !now.isBefore(tab.expiresAt()) -> KeepaliveBlock.NoCache
    else -> null
}

/** 持久的原因：mod 不用再来问。 */
private fun KeepaliveBlock.persistent(): Boolean =
    this is KeepaliveBlock.OtherWarmer || this == KeepaliveBlock.NotLoaded || this == KeepaliveBlock.IdleCompaction

/** 按时间和条件收尾：到截止、缓存过期、自动保温被设置关掉、变得不能开，都关掉。每次读写状态前先调用。 */
internal fun keepaliveSettle(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val until = tab.until ?: return tab
    val block = keepaliveBlock(tab, env, now)
    return when {
        !now.isBefore(until) -> tab.off(null)
        tab.auto && env.auto == null -> tab.off(null)
        block == KeepaliveBlock.NoCache && tab.last != null -> tab.off("expired")
        block != null -> tab.off(null)
        else -> tab
    }
}

/** 启动 Claude Code：状态全部重置。 */
internal fun keepaliveLaunched(warmer: String?, now: Instant): KeepaliveTab = KeepaliveTab(warmer = warmer, launchedAt = now)

/** 每秒刷新从会话记录读到的档位和最后一次请求的时刻；请求晚于这次启动，记为这次启动后发过消息。 */
internal fun KeepaliveTab.withTier(tier: KeepaliveTier, lastRequest: Instant?): KeepaliveTab =
    copy(tier = tier, sawRequest = sawRequest || (lastRequest != null && launchedAt != null && lastRequest.isAfter(launchedAt)))

/** 用户点开，选了 [duration]。不能开时不变。 */
internal fun KeepaliveTab.enabled(duration: Duration, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val tab = keepaliveSettle(this, env, now)
    if (keepaliveBlock(tab, env, now) != null) return tab
    return tab.copy(until = now.plus(duration), auto = false, closedByUser = false, stopReason = null)
}

/** 用户点关：这个会话里不再自动开。 */
internal fun KeepaliveTab.disabled(): KeepaliveTab = copy(until = null, auto = false, closedByUser = true, stopReason = null)

/** mod 报来的事。 */
internal fun KeepaliveTab.onEvent(event: KeepaliveEvent, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val tab = when (event) {
        is KeepaliveEvent.Hello -> forSession(event.sessionId).copy(modLoaded = true)
        is KeepaliveEvent.Turn -> {
            var t = forSession(event.sessionId).copy(modLoaded = true).let { if (event.tier != null) it.copy(tier = event.tier) else it }
                .touched(event.at).copy(stopReason = null)
            t = keepaliveSettle(t, env, now)
            val auto = env.auto
            // 自动保温只对 5 分钟档；只顺延、不缩短手动选的更长时长。手动开的被顺延后仍算手动（设置里关掉自动保温时不受影响）。
            if (auto != null && t.tier == KeepaliveTier.FIVE_MINUTES && !t.closedByUser && keepaliveBlock(t, env, now) == null) {
                val next = now.plus(auto)
                if (t.until?.isBefore(next) != false) t = t.copy(until = next, auto = t.until == null || t.auto)
            }
            t
        }
        is KeepaliveEvent.Ask -> forSession(event.sessionId).copy(modLoaded = true)
            .let { if (event.tier != null) it.copy(tier = event.tier) else it }.touched(event.at)
        // 续的结果只认当前会话、当前前缀的：续的过程中清空、切换了会话，或压缩、换了模型（last 已清掉），那次续的是旧前缀；
        // 续的请求早于缓存最后被用到的时刻（之后又有请求，例如压缩后又过了一轮），它的结果也不再说明什么。
        is KeepaliveEvent.Result -> if (sessionId == null || event.sessionId != sessionId || last == null || event.at.isBefore(last)) this else {
            val t = this
            // 已经关着（例如续的过程中用户点了关）：不再写停止原因，悬停仍按关着前的样子说。
            fun KeepaliveTab.stop(reason: String) = if (until != null) off(reason) else this
            when (event.outcome) {
                "warmed" -> t.touched(event.at).copy(lostStreak = 0)
                "lost" -> t.touched(event.at).copy(lostStreak = t.lostStreak + 1).let { if (it.lostStreak >= 2) it.stop("relay").copy(lostStreak = 0) else it }
                else -> t.stop("failed")
            }
        }
        is KeepaliveEvent.Ended -> when (event.reason) {
            "compact", "model" -> off(event.reason).copy(last = null, lostStreak = 0)
            else -> sessionReset()
        }
    }
    return keepaliveSettle(tab, env, now)
}

/** 回给 mod 的话。[asking] 为 true 是 mod 定时来问（只有这时可能回「现在续」）。 */
internal fun keepaliveReply(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant, asking: Boolean): KeepaliveReply {
    val block = keepaliveBlock(tab, env, now)
    val tier = tab.tier
    val last = tab.last
    if (tab.until != null && block == null && tier != null && last != null) {
        val warmAt = last.plus(tier.warmDelay())
        return if (asking && !now.isBefore(warmAt)) KeepaliveReply(null, warm = true) else KeepaliveReply(warmAt, warm = false)
    }
    if (block != null && (block.persistent() || block == KeepaliveBlock.NotRunning)) return KeepaliveReply(null, false)
    // 档位暂时读不到时按 1 小时为限接着问：读到是 1 小时档时，用户点开还来得及被 mod 问到。
    val expires = (if (tier == null) last?.plus(KeepaliveTier.ONE_HOUR.ttl)?.minus(EXPIRY_MARGIN) else tab.expiresAt()) ?: return KeepaliveReply(null, false)
    val next = now.plus((tier ?: KeepaliveTier.FIVE_MINUTES).poll)
    return KeepaliveReply(next.takeIf { it.isBefore(expires) }, false)
}

/** 按钮看到的状态（[tab] 已收尾）。 */
internal fun keepaliveView(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveView {
    tab.until?.let { return KeepaliveView.On(it, tab.auto) }
    keepaliveBlock(tab, env, now)?.let { return KeepaliveView.Blocked(it, tab.stopReason) }
    return KeepaliveView.Off(tab.stopReason, tab.closedByUser)
}
