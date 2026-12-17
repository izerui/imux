package com.github.izerui.imux.keepalive

import java.time.Duration
import java.time.Instant

/*
 * 会话保温的全部规则（docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md 第四节），纯函数，不碰平台。
 * imux 是唯一做判断的地方：每个支持保温的标签（Claude、Freehand）一份 [KeepaliveTab]，所有变化都经这里的函数；续问器（Claude 的 mod、
 * Freehand 的 imux_keepalive.py）只报告发生的事、按回复来问、
 * 回复说续才续。
 */

/** 一个标签的保温状态。跟着这个标签里的智能体进程走，不存档。 */
internal data class KeepaliveTab(
    /** 这次启动时检测到的别的保温插件（这时 imux 没带上 mod）。 */
    val warmer: String? = null,
    /** 这次启动的 mod 报到过。 */
    val modLoaded: Boolean = false,
    /**
     * 续问器报到时说这个会话现在的接口续不了（freehand 走 anthropic 以外的接口）。
     * 跟着续问器最近一次报到走；Claude 的 mod 不报这一项，始终为 false。
     */
    val unwarmable: Boolean = false,
    /** 当前会话 id（mod 报来的）；`/clear`、`/resume` 后换新。 */
    val sessionId: String? = null,
    /** 缓存档位（从会话记录读）。 */
    val tier: KeepaliveTier? = null,
    /** 缓存最后被用到的时刻：主对话请求或保温请求发出的时刻，取最晚。 */
    val last: Instant? = null,
    /** 保温到几点；null 是关着。 */
    val until: Instant? = null,
    /** 这个会话里选的保温时长；没选过为 null，用设置里的默认值（见 [keepaliveSpan]）。 */
    val chosen: Duration? = null,
    /** 这个会话里用户点了关：没有保温时长，直到再选一个。 */
    val closedByUser: Boolean = false,
    /** 上次停止的原因（expired、failed、relay、compact、model）；下一轮结束或再次打开时清掉。 */
    val stopReason: String? = null,
    /** 连续几次续时缓存已丢失（中转站没保留）。 */
    val lostStreak: Int = 0,
    /** 这次启动的时刻。 */
    val launchedAt: Instant? = null,
    /** 这次启动后会话发过消息（每秒刷新读到的最后一次请求晚于启动）。 */
    val sawRequest: Boolean = false,
    /** 续问器最近报来的前缀 Token（这次请求的整个上下文：一轮结束、来问时带上）；没报过为 null，按够大算。 */
    val prompt: Long? = null,
    /**
     * 会话记录里这次启动之前的最后一次请求（重启前那个进程留下的缓存）。这次进程还没发过请求时续不了它：
     * 续是重放这次进程里主对话的最后一次请求，在那之前 Claude Code 的 `$.model.fork` 只回 `nothing-to-fork`。只用来如实显示。
     */
    val carried: Instant? = null,
)

/** 判断时要用到的外部条件。 */
internal data class KeepaliveEnv(
    /** 标签里的终端在运行。 */
    val running: Boolean,
    /** 这家的空闲自动压缩开着（按工程；只有 Claude Code 有，见 [KeepaliveFormat.idleCompaction]）。 */
    val idleCompaction: Boolean,
    /** 设置里的默认保温时长（会话里没选过时用它）；设置里关着为 null。 */
    val auto: Duration?,
    /** 设置里的起步上下文：上下文少于这么多 Token 不续（见 [KeepaliveBlock.Small]）；0 为不限。 */
    val minTokens: Long = 0,
)

/** 不能开的原因，按判断先后排列。 */
internal sealed interface KeepaliveBlock {
    data object NotRunning : KeepaliveBlock
    data class OtherWarmer(val name: String) : KeepaliveBlock
    /** 这次启动的续问器没报到，而会话已经发过消息：Claude Code 低于 2.1.287、Freehand 的写法变了，或在升级 imux 前启动。 */
    data object NotLoaded : KeepaliveBlock
    /** 续问器报到时说当前接口续不了（见 [KeepaliveTab.unwarmable]）。 */
    data object Unsupported : KeepaliveBlock
    data object IdleCompaction : KeepaliveBlock
    /** 没有可续的缓存：还没发过消息、已过期、刚压缩或换了模型。 */
    data object NoCache : KeepaliveBlock
    /**
     * 上下文还小（不到设置里的起步值 [KeepaliveEnv.minTokens]），不值得续：缓存丢了回来重建也就这点，一次次续反倒白花。
     * 聊多了，那一轮结束时按选的时长开始。
     */
    data object Small : KeepaliveBlock
}

/** 暂时的原因：不妨碍选时长，选了先记下，等条件满足的那一轮结束时开始。 */
internal fun KeepaliveBlock.transient(): Boolean = this == KeepaliveBlock.NoCache || this == KeepaliveBlock.Small

/** mod 报来的事。一轮结束和问询里的 `tier` 是 imux 为这个会话读到的档位（读不到为 null）。 */
internal sealed interface KeepaliveEvent {
    val sessionId: String?

    /** [warmable]：当前接口续得了；Claude 的 mod 不报这一项，按续得了算。 */
    data class Hello(override val sessionId: String?, val warmable: Boolean = true) : KeepaliveEvent
    /** [prompt]：这次请求的前缀 Token（整个上下文），续问器没报为 null。 */
    data class Turn(override val sessionId: String?, val at: Instant, val tier: KeepaliveTier?, val prompt: Long? = null) : KeepaliveEvent
    /** [busy]：模型正在生成，mod 只是告诉进行中请求的发出时刻，不会续。 */
    data class Ask(
        override val sessionId: String?, val at: Instant?, val tier: KeepaliveTier?, val busy: Boolean = false,
        val prompt: Long? = null,
    ) : KeepaliveEvent
    /** [outcome]：warmed、lost（读到的缓存不足一半，已重新写入）、failed。 */
    data class Result(override val sessionId: String?, val outcome: String, val at: Instant) : KeepaliveEvent
    /** [reason]：clear、resume、exit、compact、model。 */
    data class Ended(override val sessionId: String?, val reason: String) : KeepaliveEvent
}

/** 回给 mod 的：几点再来问（null 是不用再问，等下一轮结束的报告），以及现在续不续。 */
internal data class KeepaliveReply(val wakeAt: Instant?, val warm: Boolean)

/** 按钮看到的状态。 */
internal sealed interface KeepaliveView {
    /** 保温中：到 [until]，每轮结束后保温 [span]。 */
    data class On(val until: Instant, val span: Duration) : KeepaliveView
    /**
     * 关着（含暂时没有可续的缓存）。[resumeSpan]：这个会话的保温时长，下一轮结束后按它开始或恢复（还没开始过、闲置到点暂停、
     * 因故停止的都一样）；没有时长时为 null。[smallBelow]：上下文还不到这个起步值，不值得续（见 [KeepaliveBlock.Small]）；够大时为 null。
     * [carriedUntil]：重启后这次进程还没发过消息，重启前的缓存还活着、却续不了，它约几点过期（见 [KeepaliveTab.carried]）。
     */
    data class Off(
        val stopReason: String?, val closedByUser: Boolean, val resumeSpan: Duration? = null, val smallBelow: Long? = null,
        val carriedUntil: Instant? = null,
    ) : KeepaliveView
    data class Blocked(val block: KeepaliveBlock, val stopReason: String?) : KeepaliveView
}

/** 判为已过期的宽限：离到期不到 5 秒就算过期。 */
private val EXPIRY_MARGIN: Duration = Duration.ofSeconds(5)

/** 该续的时刻离 [KeepaliveTab.last] 多久：档位的 90%，至少提前 10 秒（5 分钟档 4 分 30 秒，1 小时档 54 分钟）。 */
internal fun KeepaliveTier.warmDelay(): Duration = minOf(ttl.multipliedBy(9).dividedBy(10), ttl.minusSeconds(10))

/** 缓存从几点起算已过期；没有请求时为 null。档位不知道时按 5 分钟算。 */
private fun KeepaliveTab.expiresAt(): Instant? = last?.plus((tier ?: KeepaliveTier.FIVE_MINUTES).ttl)?.minus(EXPIRY_MARGIN)

private fun KeepaliveTab.touched(at: Instant?): KeepaliveTab = if (at == null || last?.isAfter(at) == true) this else copy(last = at)

/** 记下报来的前缀；没报的保留原值。 */
private fun KeepaliveTab.measured(prompt: Long?): KeepaliveTab = copy(prompt = prompt?.takeIf { it > 0 } ?: this.prompt)

/** 关掉这次保温；会话的保温时长保留，下一轮结束时照常顺延。 */
private fun KeepaliveTab.off(reason: String?): KeepaliveTab = copy(until = null, stopReason = reason ?: stopReason)

/**
 * 这个会话的保温时长：会话里选过的，没选过用设置里的默认值；点了关、或时长不比缓存档位更长（例如默认 30 分钟遇上 1 小时档）时为 null；
 * 超过当下这一档划算上限的按上限算（见 [keepaliveEffectiveSpan]）。每轮结束、到点暂停后的恢复都只看它。
 */
internal fun keepaliveSpan(tab: KeepaliveTab, env: KeepaliveEnv): Duration? =
    if (tab.closedByUser) null else (tab.chosen ?: env.auto)?.let { keepaliveEffectiveSpan(it, tab.tier) }

/** 换会话（`/clear`、`/resume`、退出）：只留这次启动的信息。 */
private fun KeepaliveTab.sessionReset(): KeepaliveTab =
    KeepaliveTab(warmer = warmer, modLoaded = modLoaded, unwarmable = unwarmable, launchedAt = launchedAt, sawRequest = sawRequest)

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
    tab.unwarmable -> KeepaliveBlock.Unsupported
    tab.tier == KeepaliveTier.ONE_HOUR && env.idleCompaction -> KeepaliveBlock.IdleCompaction
    tab.tier == null || tab.last == null || !now.isBefore(tab.expiresAt()) -> KeepaliveBlock.NoCache
    tab.prompt != null && tab.prompt < env.minTokens -> KeepaliveBlock.Small
    else -> null
}

/**
 * 持久的原因：mod 不用再来问。上下文不够（[KeepaliveBlock.Small]）不算：用户可能随时在设置里调低起步值、再在按钮上选时长，
 * 这时要靠 mod 照常来问才续得上，所以和没有缓存一样，缓存没过期就隔一会儿来问。
 */
private fun KeepaliveBlock.persistent(): Boolean =
    this is KeepaliveBlock.OtherWarmer || this == KeepaliveBlock.NotLoaded || this == KeepaliveBlock.Unsupported ||
        this == KeepaliveBlock.IdleCompaction

/**
 * 按时间和条件收尾：到截止（闲置太久，暂停到下一轮）、没有保温时长了（设置里关掉了默认值而会话没选过，或档位变得比时长还长）、
 * 缓存过期、变得不能开，都关掉。正在倒计时的截止时间不在这里改：时长变了（改设置里的默认值、档位变了）从下一轮结束起按新的算。
 * 每次读写状态前先调用。
 */
internal fun keepaliveSettle(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val until = tab.until ?: return tab
    val block = keepaliveBlock(tab, env, now)
    return when {
        !now.isBefore(until) -> tab.off(null)
        keepaliveSpan(tab, env) == null -> tab.off(null)
        block == KeepaliveBlock.NoCache && tab.last != null -> tab.off("expired")
        block != null -> tab.off(null)
        else -> tab
    }
}

/** 启动智能体：状态全部重置。 */
internal fun keepaliveLaunched(warmer: String?, now: Instant): KeepaliveTab = KeepaliveTab(warmer = warmer, launchedAt = now)

/**
 * 每秒刷新从会话记录读到的档位和最后一次请求的时刻；请求晚于这次启动，记为这次启动后发过消息。
 * 读的是当前会话（[transcriptSession] 与 mod 报来的会话 id 相同）时，用最后一次请求把缓存最后被用到的时刻往后刷新：
 * mod 只在每轮结束时报，一轮跑得久（连续调工具十几分钟）时只靠它会把还活着的缓存当成过期，选时长就不会开始倒计时。
 * 只刷新 mod 报过的时刻，不从空补上：mod 续缓存是重放这次进程里主对话的最后一次请求，它还没报过（重启后恢复的会话还没发消息）
 * 就没有可重放的，补上了按钮会显示倒计时、实际却续不了；压缩、换模型后规则特意清空（旧缓存作废），也要等下一轮结束由 mod 报来。
 * 会话对不上（清空、切换后还没报到）时不刷新，免得拿旧会话的时刻续新会话。
 */
internal fun KeepaliveTab.withTier(tier: KeepaliveTier, lastRequest: Instant?, transcriptSession: String? = null): KeepaliveTab {
    val before = lastRequest != null && launchedAt != null && !lastRequest.isAfter(launchedAt)
    val tab = copy(
        tier = tier,
        sawRequest = sawRequest || (lastRequest != null && launchedAt != null && lastRequest.isAfter(launchedAt)),
        carried = if (before && transcriptSession != null && transcriptSession == sessionId) lastRequest else carried,
    )
    return if (last != null && transcriptSession != null && transcriptSession == sessionId) tab.touched(lastRequest) else tab
}

/**
 * 用户选了保温时长 [duration]：成为这个会话的时长（可长可短，选哪个就是哪个）。随时能选，一轮还没结束也行：
 * 现在就能续时从现在起保温这么久；暂时没有可续的缓存（例如第一轮还没结束）时只记下时长，这一轮结束后按它开始。
 * 持久不能开（终端没运行、别的保温插件、插件没加载、空闲压缩）时不变。
 * 没另选过、选的又正是设置里的默认值（例如点了打勾的那项，只为从现在起重新计时）时不记为会话自己选的，以后仍跟着设置里的默认值走。
 */
internal fun KeepaliveTab.enabled(duration: Duration, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val tab = keepaliveSettle(this, env, now)
    val block = keepaliveBlock(tab, env, now)
    if (block != null && !block.transient()) return tab
    val pinned = duration.takeUnless { tab.chosen == null && it == env.auto }
    val chosen = tab.copy(chosen = pinned, closedByUser = false, stopReason = null)
    return if (block == null) chosen.copy(until = now.plus(duration)) else chosen
}

/** 用户点关：这个会话没有保温时长了，下一轮也不再开，直到再选一个。 */
internal fun KeepaliveTab.disabled(): KeepaliveTab = copy(until = null, chosen = null, closedByUser = true, stopReason = null)

/** mod 报来的事。 */
internal fun KeepaliveTab.onEvent(event: KeepaliveEvent, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val tab = when (event) {
        is KeepaliveEvent.Hello -> forSession(event.sessionId).copy(modLoaded = true, unwarmable = !event.warmable)
        is KeepaliveEvent.Turn -> {
            var t = forSession(event.sessionId).copy(modLoaded = true).let { if (event.tier != null) it.copy(tier = event.tier) else it }
                .measured(event.prompt).touched(event.at).copy(stopReason = null, carried = null)
            t = keepaliveSettle(t, env, now)
            // 保温时长只有一条规则：每轮结束都从这一刻顺延（原本关着、到点暂停了的也就此恢复）。
            val span = keepaliveSpan(t, env)
            if (span != null && keepaliveBlock(t, env, now) == null) t = t.copy(until = now.plus(span))
            t
        }
        is KeepaliveEvent.Ask -> forSession(event.sessionId).copy(modLoaded = true)
            .let { if (event.tier != null) it.copy(tier = event.tier) else it }.measured(event.prompt).touched(event.at)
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
            // 换模型：这个会话的保温从头来，和新会话一样——选过的时长、手动关过、档位都清掉，只留会话 id、这次启动的信息和停止原因。
            // 新模型的缓存档位可能不同（1 小时档换成 5 分钟档），旧时长不再带过去；之后跟设置里的默认值走，或由用户重新选。
            // 档位下一轮结束重新读（保温服务看到没有档位就去读会话记录）。压缩不换模型，时长与档位都留着。
            "model" -> sessionReset().copy(sessionId = sessionId, stopReason = event.reason)
            "compact" -> off(event.reason).copy(last = null, lostStreak = 0, carried = null)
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
    val span = keepaliveSpan(tab, env)
    tab.until?.let { until -> if (span != null) return KeepaliveView.On(until, span) }
    // 暂时的原因（没有可续的缓存、内容还少）不妨碍选时长，按关着显示；只有持久的原因和终端没运行才不能选。
    val block = keepaliveBlock(tab, env, now)
    block?.takeIf { !it.transient() }?.let { return KeepaliveView.Blocked(it, tab.stopReason) }
    // 重启前的缓存：这次进程还没发过请求（没有 last）、按档位算还没过期时才说。
    val carriedUntil = tab.carried?.takeIf { tab.last == null }?.plus((tab.tier ?: KeepaliveTier.FIVE_MINUTES).ttl)?.takeIf { now.isBefore(it) }
    return KeepaliveView.Off(tab.stopReason, tab.closedByUser, resumeSpan = span, smallBelow = env.minTokens.takeIf { block == KeepaliveBlock.Small }, carriedUntil = carriedUntil)
}
