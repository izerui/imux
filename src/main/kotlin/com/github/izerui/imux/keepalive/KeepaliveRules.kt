package com.github.izerui.imux.keepalive

import java.time.Duration
import java.time.Instant

/*
 * 会话保温的全部规则（docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md 第四节），纯函数，不碰平台。
 * imux 是唯一做判断的地方：每个支持保温的标签（Claude、Freehand）一份 [KeepaliveTab]，所有变化都经这里的函数；续问器（Claude 的 mod、
 * Freehand 的 imux_keepalive.py）每次都报自己眼下的完整状态（[KeepaliveReport]），按回复来问，回复说续才续。
 *
 * 两条设计约束，新增规则时照着守：
 * - 报的是状态、不是事件。报告会乱序、会丢：每份带续问器的编号，只认更新的；丢了的由下一份补上。「发生过什么」（换了会话、缓存作废、
 *   续过一次）都以状态里的字段表达（会话 id、作废次数、最近一次续的结果），不靠哪一份报告送到。
 * - 续不续由当下的状态算出来，不靠「某件事发生的那一刻」去设：一轮进行中、或一轮结束但后台任务还在跑（人还在楼里）一直保温，按钮照样按缓存最后被用到的时刻倒数；
 *   一轮结束、停下来等人确认或用户选时长后倒计时，截止 = 那一刻 + 保温时长（[keepaliveSettle]）；现在续不续 = 人在楼里或截止之前、没停、能续（[keepaliveOn]）。条件晚一步满足（档位读到、上下文长到起步值）也照样生效。
 */

/** 一个标签的保温状态。跟着这个标签里的智能体进程走，不存档。 */
internal data class KeepaliveTab(
    /** 这次启动时检测到的别的保温插件（这时 imux 没带上 mod）。 */
    val warmer: String? = null,
    /** 这次启动的续问器报到过。 */
    val modLoaded: Boolean = false,
    /**
     * 续问器说这个会话现在的接口续不了（freehand 走 anthropic 以外的接口）。
     * 跟着续问器最近一份报告走；Claude 的 mod 不报这一项，始终为 false。
     */
    val unwarmable: Boolean = false,
    /** 当前会话 id（续问器报来的）；`/clear`、`/resume` 后换新，刚结束、新的还没出现时为 null。 */
    val sessionId: String? = null,
    /** 缓存档位（从会话记录读）。 */
    val tier: KeepaliveTier? = null,
    /** 缓存最后被用到的时刻：主对话请求、生成中的请求或续的请求发出的时刻，取最晚。 */
    val last: Instant? = null,
    /** 倒计时的截止：倒计时起点（见 [activity]）加当时的保温时长（见 [keepaliveSettle]），人还在楼里时只用来显示、到了也不停；可能已经过去。null 是还没有起点或没有时长。 */
    val until: Instant? = null,
    /** 这个会话里选的保温时长；没选过为 null，用设置里的默认值（见 [keepaliveSpan]）。 */
    val chosen: Duration? = null,
    /** 这个会话里用户点了关：没有保温时长，直到再选一个。 */
    val closedByUser: Boolean = false,
    /**
     * 因为发生了什么而停下（failed、relay、compact、model）和停在哪一刻；停下之后有新的动静就解除（见 [keepaliveSettle]）。
     * 缓存在截止前过期不记在这里：它由当下的状态算出（见 [shownStop]）。
     */
    val stopReason: String? = null,
    val stoppedAt: Instant? = null,
    /** 这次启动的时刻。 */
    val launchedAt: Instant? = null,
    /** 这次启动后会话发过消息（每秒刷新读到的最后一次请求晚于启动）。 */
    val sawRequest: Boolean = false,
    /** 当前这份缓存的前缀 Token（最后做完的那次请求的整个上下文）；没报过为 null，按够大算。 */
    val prompt: Long? = null,
    /**
     * 会话记录里这次启动之前的最后一次请求（重启前那个进程留下的缓存）。这次进程还没发过请求时续不了它：
     * 续是重放这次进程里主对话的最后一次请求，在那之前 Claude Code 的 `$.model.fork` 只回 `nothing-to-fork`。只用来如实显示。
     */
    val carried: Instant? = null,
    /**
     * 续问器这次运行的实例标识，和它最近一份被采用的报告的编号（见 [KeepaliveReport.seq]）：同一实例里编号不大于它的报告是过时的，
     * 整份不理。实例变了（标签里的智能体重新启动）从头认。
     */
    val instance: String? = null,
    val seq: Long = 0,
    /** 主对话有一轮正在进行（续问器报的；含等工具、等子代理）：人还在楼里，一直保温（见 [covers]）。 */
    val inTurn: Boolean = false,
    /**
     * 有子代理在跑（续问器报的）：子代理放到后台时主对话这一轮先结束，它跑完会自动开始新的一轮，所以也算人还在楼里（见 [working]）。
     * 不能靠 [KeepaliveEnv.background]：后台子代理在跑时 Claude Code 的运行状态仍写 `busy`，和一轮进行中分不开。
     */
    val agentsRunning: Boolean = false,
    /** 这一轮停在确认、提问、计划确认上等人作答，从几点起（续问器报的）；没在等为 null。等人算人离开了：从这一刻起倒计时。 */
    val askingAt: Instant? = null,
    /** 续问器这次运行里缓存作废了几次（压缩、换模型）：下一份报告里变大了，就是这期间作废了。 */
    val epoch: Int = 0,
    /** 当前这份缓存里最后做完的那次主对话请求的发出时刻、最近一轮结束的时刻（续问器报的）；没有为 null。 */
    val requestAt: Instant? = null,
    val turnEndAt: Instant? = null,
    /** 用户在按钮上选时长的时刻（也算一次活动：从这一刻起保温）。 */
    val pickedAt: Instant? = null,
    /** 用户最近一次在按钮上选时长或点关的时刻：换会话、换模型清掉会话里的选择时，在那之后做的选择留着（见 [onReport]）。 */
    val choiceAt: Instant? = null,
    /** 已经按它算过截止的那个起点（一轮结束、选时长）；更晚的起点来了才重算（见 [keepaliveSettle]）。 */
    val activityAt: Instant? = null,
    /** 已经记进来的最近一次续的发出时刻（续的结果每份报告都带，只记一次）。 */
    val warmAt: Instant? = null,
)

/** 判断时要用到的外部条件。 */
internal data class KeepaliveEnv(
    /** 标签里的终端在运行。 */
    val running: Boolean,
    /** 设置里 5 分钟档的默认保温时长（会话里没选过时用它；档位还没读到时也按它）；设置里关着为 null。 */
    val auto: Duration?,
    /** 设置里的起步上下文：上下文少于这么多 Token 不续（见 [KeepaliveBlock.Small]）；0 为不限。 */
    val minTokens: Long = 0,
    /** 设置里 1 小时档的默认保温时长（会话里没选过、档位是 1 小时时用它，见 [defaultSpan]）；设置里关着为 null。 */
    val autoHour: Duration? = null,
    /**
     * 会话此刻回答已打完、但后台任务还在跑，跑完会自动开始新的一轮（智能体自己的运行状态，和标签图标转圈同一个来源，
     * 见 [KeepaliveFormat.awaitingBackground]）：和一轮进行中一样，人还在楼里，一直保温（见 [working]）。
     * 是外部条件、不存进标签状态：每次判断都按当时的会话现查，状态清掉重来、换会话都不会漏看。
     */
    val background: (sessionId: String) -> Boolean = { false },
    /**
     * 保温到期那一刻压缩对话：设置里开着、且这家的续问器做得到（[KeepaliveFormat.compactsAtEnd]）。到期前照常保温，
     * 缓存撑得到到期就不再续（见 [keepaliveReply]）。压缩会丢细节，默认关；开着时回来只需重建一份摘要，不用重建整段长对话。
     */
    val compactAtEnd: Boolean = false,
)

/** 不能开的原因，按判断先后排列。 */
internal sealed interface KeepaliveBlock {
    data object NotRunning : KeepaliveBlock
    data class OtherWarmer(val name: String) : KeepaliveBlock
    /** 这次启动的续问器没报到，而会话已经发过消息：Claude Code 低于 2.1.326、Freehand 的写法变了，或在升级 imux 前启动。 */
    data object NotLoaded : KeepaliveBlock
    /** 续问器说当前接口续不了（见 [KeepaliveTab.unwarmable]）。 */
    data object Unsupported : KeepaliveBlock
    /** 没有可续的缓存：还没发过消息、已过期、刚压缩或换了模型。 */
    data object NoCache : KeepaliveBlock
    /**
     * 上下文还小（不到设置里的起步值 [KeepaliveEnv.minTokens]），不值得续：缓存丢了回来重建也就这点，一次次续反倒白花。
     * 聊多了，下一次请求做完后按选的时长开始。
     */
    data object Small : KeepaliveBlock
}

/** 暂时的原因：不妨碍选时长，选了先记下，等条件满足时开始。 */
internal fun KeepaliveBlock.transient(): Boolean = this == KeepaliveBlock.NoCache || this == KeepaliveBlock.Small

/** 最近一次续的结果（续问器报的，压缩、换模型、换会话后清空）：续的请求发出时刻、结果、连续几次读到的缓存不足一半。 */
internal data class KeepaliveWarm(val at: Instant, val outcome: String, val lostStreak: Int)

/**
 * 续问器的一份报告：它眼下的完整状态（报告格式见 [parseKeepaliveReport]）。
 *
 * - [instance]、[seq]：续问器这次运行的标识，和它给每份报告的编号（取状态的那一刻编，只增不减）。
 * - [kind]：报状态、来问（到了 imux 上次说的时刻）。
 * - [sessionId]：当前会话；刚清空、切换或退出、新会话还没出现时为 null。
 * - [warmable]：当前接口续得了（Claude 的 mod 不报，按续得了算）。
 * - [inTurn]、[turnEndAt]：主对话有一轮正在进行；这个会话最近一轮结束（含被打断）的时刻。
 * - [agentsRunning]：有子代理在跑，前台、后台都算（Freehand 没有子代理，不报）。
 * - [askingAt]：停在确认、提问上等人作答，从几点起；没在等为 null（Freehand 一轮中途不问人，不报）。
 * - [epoch]、[epochReason]、[epochAt]：这次运行里缓存作废了几次，最近一次因为什么（compact、model）、在什么时刻。
 * - [sessionAt]：换到当前会话（或会话结束）的时刻。
 * - [lastAt]、[prompt]：当前这份缓存里最后做完的那次主对话请求的发出时刻和前缀 Token；没有为 null。
 * - [busyAt]：主对话有请求正在进行（模型在生成）时，它的发出时刻；没有为 null。
 * - [warm]：当前这份缓存最近一次续的结果；没续过为 null。
 * - [tier]：imux 为这个会话读到的缓存档位（不是续问器报的），读不到为 null。
 */
internal data class KeepaliveReport(
    val instance: String?,
    val seq: Long,
    val kind: Kind,
    val sessionId: String?,
    val warmable: Boolean = true,
    val inTurn: Boolean = false,
    val agentsRunning: Boolean = false,
    val askingAt: Instant? = null,
    val turnEndAt: Instant? = null,
    val epoch: Int = 0,
    val epochReason: String? = null,
    val epochAt: Instant? = null,
    val sessionAt: Instant? = null,
    val lastAt: Instant? = null,
    val prompt: Long? = null,
    val busyAt: Instant? = null,
    val warm: KeepaliveWarm? = null,
    val tier: KeepaliveTier? = null,
) {
    enum class Kind { STATE, ASK }
}

/**
 * 回给续问器的：几点再来问（null 是不用再问，等下一份报告），以及现在续不续；[compact] 只在 [warm] 为真时为真：
 * 保温到期了，现在不续、压缩对话（续问器压缩不成就算了，不再续）。[agents]：在跑的子代理现在可以续（见 [keepaliveAgents]）。
 */
internal data class KeepaliveReply(val wakeAt: Instant?, val warm: Boolean, val compact: Boolean = false, val agents: Boolean = false)

/** 按钮看到的状态。 */
internal sealed interface KeepaliveView {
    /**
     * 保温中：到 [until]（运行中为缓存最后被用到的时刻加 [span]，每续一次往后挪），每轮结束后保温 [span]；
     * [span] 为 null 时只在一轮或后台任务进行中续（1 小时档没选比档位更长的时长），[until] 是缓存约几点过期，一轮结束后不再续；
     * [compactAtEnd]：到期时压缩对话（见 [KeepaliveEnv.compactAtEnd]）；[lastWarm]：最近一次续的发出时刻，这份缓存还没续过为 null。
     */
    data class On(val until: Instant, val span: Duration?, val compactAtEnd: Boolean = false, val lastWarm: Instant? = null) : KeepaliveView
    /**
     * 关着（含暂时没有可续的缓存）。[resumeSpan]：这个会话的保温时长，条件满足后按它开始或恢复（还没开始过、闲置到点暂停、
     * 因故停止的都一样）；没有时长时为 null。[smallBelow]：上下文还不到这个起步值，不值得续（见 [KeepaliveBlock.Small]）；够大时为 null。
     * [carriedUntil]：重启后这次进程还没发过消息，重启前的缓存还活着、却续不了，它约几点过期（见 [KeepaliveTab.carried]）。
     * [lastWarm]：这份缓存最近一次续的发出时刻（停下之后也看得到最后一次是几点）；没续过、缓存已作废为 null。
     * [noCache]：眼下没有可续的缓存（新会话还没发过消息、已过期、刚压缩或换了模型），按钮不写时长（见 [KeepaliveBlock.NoCache]）。
     */
    data class Off(
        val stopReason: String?, val closedByUser: Boolean, val resumeSpan: Duration? = null, val smallBelow: Long? = null,
        val carriedUntil: Instant? = null, val lastWarm: Instant? = null, val noCache: Boolean = false,
    ) : KeepaliveView
    data class Blocked(val block: KeepaliveBlock, val stopReason: String?) : KeepaliveView
}

/** 判为已过期的宽限：离到期不到 5 秒就算过期。 */
private val EXPIRY_MARGIN: Duration = Duration.ofSeconds(5)

/** 关着时最后一次来问离判为过期还有多久：来问、说续、续的请求发出都在这段里完成。 */
private val LAST_ASK_MARGIN: Duration = Duration.ofSeconds(5)

/** 该续的时刻离 [KeepaliveTab.last] 多久：档位的 90%，至少提前 10 秒（5 分钟档 4 分 30 秒，1 小时档 54 分钟）。 */
internal fun KeepaliveTier.warmDelay(): Duration = minOf(ttl.multipliedBy(9).dividedBy(10), ttl.minusSeconds(10))

/** 缓存从几点起算已过期；没有请求时为 null。档位不知道时按 5 分钟算。 */
private fun KeepaliveTab.expiresAt(): Instant? = last?.plus((tier ?: KeepaliveTier.FIVE_MINUTES).ttl)?.minus(EXPIRY_MARGIN)

private fun KeepaliveTab.touched(at: Instant?): KeepaliveTab = if (at == null || last?.isAfter(at) == true) this else copy(last = at)

/**
 * 倒计时从哪一刻起：最近一轮结束（人出了大门）、开始等人确认（也算人离开了）、用户选时长，以及人还在楼里（[working]）时缓存
 * 最后被用到的时刻（一次请求、一次续），取最晚。所以运行中按钮也在倒数：每续一次（或发一次请求）回到满格，再往下走；
 * 运行中到了截止也不停（见 [covers]）。一轮结束从结束那一刻重新算；后台任务停下、没开始新的一轮时，接着最后一次续的时刻往下倒。
 */
private fun KeepaliveTab.activity(env: KeepaliveEnv): Instant? =
    listOfNotNull(turnEndAt, askingAt, pickedAt, last?.takeIf { working(env) }).maxOrNull()

/** 最近一次有动静：倒计时的起点，或主对话的一次请求做完（停下之后有了它就解除，见 [keepaliveSettle]）。 */
private fun KeepaliveTab.lastUsed(): Instant? = listOfNotNull(turnEndAt, pickedAt, requestAt).maxOrNull()

/**
 * 这个会话的保温时长：会话里选过的，没选过用设置里的默认值；点了关、或时长不比缓存档位更长（例如 5 分钟档上选了 30 分钟，后来换成了 1 小时档）时为 null；
 * 超过当下这一档划算上限的按上限算（见 [keepaliveEffectiveSpan]）。每轮结束、选时长后按它算截止。
 */
internal fun keepaliveSpan(tab: KeepaliveTab, env: KeepaliveEnv): Duration? =
    if (tab.closedByUser) null else (tab.chosen ?: tab.defaultSpan(env))?.let { keepaliveEffectiveSpan(it, tab.tier) }

/** 设置里这一档的默认保温时长：1 小时档用 [KeepaliveEnv.autoHour]，5 分钟档和还没读到档位的用 [KeepaliveEnv.auto]。 */
private fun KeepaliveTab.defaultSpan(env: KeepaliveEnv): Duration? = if (tier == KeepaliveTier.ONE_HOUR) env.autoHour else env.auto

/** 换会话（`/clear`、`/resume`、退出）、换模型：会话里的保温状态全部清掉，只留这次启动的信息和续问器的报告进度。 */
private fun KeepaliveTab.sessionReset(): KeepaliveTab =
    KeepaliveTab(
        warmer = warmer, modLoaded = modLoaded, unwarmable = unwarmable, launchedAt = launchedAt, sawRequest = sawRequest,
        instance = instance, seq = seq, epoch = epoch,
    )

/** 不能开的原因；能开时为 null。 */
internal fun keepaliveBlock(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveBlock? = when {
    !env.running -> KeepaliveBlock.NotRunning
    tab.warmer != null -> KeepaliveBlock.OtherWarmer(tab.warmer)
    // mod 还没报到：这次启动后发过消息才说没加载（恢复的标签刚启动、插件还没来得及报到时，只说先发消息）。
    !tab.modLoaded -> if (tab.sawRequest) KeepaliveBlock.NotLoaded else KeepaliveBlock.NoCache
    tab.unwarmable -> KeepaliveBlock.Unsupported
    // 上下文不够排在「缓存过期」前：不够就不续，缓存必然随后过期；排在后面的话过期一到就被盖住，按钮退回写所选时长，看着像保温失效。
    // 没发过消息时 prompt 为 null（见 [onReport]），仍归没有缓存。
    tab.prompt != null && tab.prompt < env.minTokens -> KeepaliveBlock.Small
    tab.tier == null || tab.last == null || !now.isBefore(tab.expiresAt()) -> KeepaliveBlock.NoCache
    else -> null
}

/**
 * 持久的原因：续问器不用再来问。上下文不够（[KeepaliveBlock.Small]）不算：用户可能随时在设置里调低起步值、再在按钮上选时长，
 * 这时要靠续问器照常来问才续得上，所以和没有缓存一样，缓存没过期就隔一会儿来问。
 */
private fun KeepaliveBlock.persistent(): Boolean =
    this is KeepaliveBlock.OtherWarmer || this == KeepaliveBlock.NotLoaded || this == KeepaliveBlock.Unsupported

/** 人还在楼里：一轮正在进行、或回答打完了但后台任务或子代理还在跑，且没停在确认、提问上等人。 */
private fun KeepaliveTab.working(env: KeepaliveEnv): Boolean =
    (inTurn || agentsRunning || sessionId?.let(env.background) == true) && askingAt == null

/**
 * 想要保温：没手动关，会话里选过时长或设置里有这一档的默认时长。人还在楼里时只看这个、不看时长比不比档位长：
 * 1 小时档上会话选的时长不比档位长时（例如 5 分钟档上选了 30 分钟后换成 1 小时档）人走后不保温（[keepaliveSpan] 为 null），但一轮或后台任务跑过 1 小时、中间没有请求时缓存照样会过期，照常续。
 */
private fun KeepaliveTab.wanted(env: KeepaliveEnv): Boolean = !closedByUser && (chosen ?: defaultSpan(env)) != null

/**
 * [at] 这一刻该保温：想要保温且人还在楼里（[working]，多久都一直续），或有保温时长、人走了（一轮结束、等人确认）之后的倒计时还没到。
 */
private fun KeepaliveTab.covers(at: Instant, env: KeepaliveEnv): Boolean =
    (working(env) && wanted(env)) || (keepaliveSpan(this, env) != null && until != null && at.isBefore(until))

/** 现在在保温：该保温、没停下、能续。 */
internal fun keepaliveOn(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): Boolean =
    tab.covers(now, env) && tab.stopReason == null && keepaliveBlock(tab, env, now) == null

/**
 * 按当下的状态收尾，每次读写状态前后都调用：
 * - 一轮结束或用户选时长，倒计时的截止重算为那一刻加当时的保温时长；人不在楼里时没有新的起点不改截止，
 *   所以改了设置里的默认时长，从下一次起点才按新的算（人在楼里时截止随时按当下的时长算）。人还在楼里时到了截止也不停（见 [covers]）。
 * - 停下之后有了新的动静（一次请求做完、一轮结束、选时长）就解除；中转站不留缓存而停的，要等一轮结束（或用户重新选时长）：一轮里再续还是白续。
 * 缓存过期不在这里记：过期了就没有可续的缓存（[KeepaliveBlock.NoCache]），显示的原因由 [shownStop] 按状态算。
 */
internal fun keepaliveSettle(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    var t = tab
    val span = keepaliveSpan(t, env)
    val activity = t.activity(env)
    if (activity != null && (t.activityAt == null || activity.isAfter(t.activityAt))) {
        t = t.copy(activityAt = activity, until = span?.let { activity.plus(it) })
    }
    if (t.working(env)) {
        // 人还在楼里时截止只用来显示：缓存最后被用到（或用户选时长）那一刻加当下的时长，每续一次往后挪，运行中改了默认时长也立刻反映出来。
        // 后台任务停下、没开始新的一轮时，接着这个截止往下倒。
        val anchor = listOfNotNull(t.last, t.pickedAt).maxOrNull()
        if (anchor != null) t = t.copy(until = span?.let { anchor.plus(it) })
    }
    val stoppedAt = t.stoppedAt
    if (t.stopReason != null && stoppedAt != null) {
        val since = if (t.stopReason == "relay") listOfNotNull(t.turnEndAt, t.pickedAt).maxOrNull() else t.lastUsed()
        val lift = since?.isAfter(stoppedAt) == true
        if (lift) t = t.copy(stopReason = null, stoppedAt = null)
    }
    return t
}

/**
 * 显示给用户的停止原因：因为发生了什么而停下的（[KeepaliveTab.stopReason]），否则看缓存是不是在该保温的时候（一轮进行中或截止之前）就过期了（例如电脑睡眠错过了续的时间），
 * 是就写缓存已过期。后者按状态算、不另记：后来才知道缓存在那之前又被用过（报得晚的请求、晚到的续的结果），自然就不算过期；
 * 正常保温到截止，缓存比截止活得久，不会算成过期。
 */
private fun KeepaliveTab.shownStop(env: KeepaliveEnv, now: Instant): String? {
    stopReason?.let { return it }
    // 上下文不够本就不续，过期是意料之中，不说成「保温停了：缓存已过期」；按钮和悬停说明只讲还不够。
    if (prompt != null && prompt < env.minTokens) return null
    val expires = expiresAt() ?: return null
    return "expired".takeIf { tier != null && !now.isBefore(expires) && covers(expires, env) }
}

/** 启动智能体：状态全部重置。 */
internal fun keepaliveLaunched(warmer: String?, now: Instant): KeepaliveTab = KeepaliveTab(warmer = warmer, launchedAt = now)

/**
 * 每秒刷新从会话记录读到的档位和最后一次请求的时刻；请求晚于这次启动，记为这次启动后发过消息。
 * 读的是当前会话（[transcriptSession] 与续问器报来的会话 id 相同）时，用最后一次请求把缓存最后被用到的时刻往后刷新。
 * 只刷新续问器报过的时刻，不从空补上：续是重放这次进程里主对话的最后一次请求，续问器还没报过（重启后恢复的会话还没发消息）
 * 就没有可重放的，补上了按钮会显示倒计时、实际却续不了；压缩、换模型后续问器报的是没有请求（旧缓存作废），也要等它报来新的。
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
 * 用户选了保温时长 [duration]：成为这个会话的时长（可长可短，选哪个就是哪个），从现在起保温这么久，清掉停止原因。随时能选，
 * 一轮还没结束、暂时没有可续的缓存时也行，条件满足后就在保温（截止照这一刻算）。
 * 持久不能开（终端没运行、别的保温插件、插件没加载）时不变。
 * 没另选过、选的又正是设置里的默认值（例如点了打勾的那项，只为从现在起重新计时）时不记为会话自己选的，以后仍跟着设置里的默认值走。
 */
internal fun KeepaliveTab.enabled(duration: Duration, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    val tab = keepaliveSettle(this, env, now)
    val block = keepaliveBlock(tab, env, now)
    if (block != null && !block.transient()) return tab
    val pinned = duration.takeUnless { tab.chosen == null && it == tab.defaultSpan(env) }
    // 选时长是倒计时的一个起点：截止交给收尾按「起点 + 保温时长」重算（和一轮结束同一个算法，超过这一档上限的同样按上限）。
    return keepaliveSettle(
        tab.copy(
            chosen = pinned, closedByUser = false, stopReason = null, stoppedAt = null,
            pickedAt = now, choiceAt = now, activityAt = null, until = null,
        ),
        env, now,
    )
}

/** 用户点关：这个会话没有保温时长了，之后也不再开，直到再选一个。 */
internal fun KeepaliveTab.disabled(now: Instant? = null): KeepaliveTab =
    copy(until = null, chosen = null, closedByUser = true, stopReason = null, stoppedAt = null, choiceAt = now)

/** 用户在 [at] 那一刻及之后（换会话、换模型之后）在按钮上做的选择，从清掉之前的 [before] 里接着用（同一毫秒的也只可能在换了之后点的）。 */
private fun KeepaliveTab.keepChoicesAfter(before: KeepaliveTab, at: Instant): KeepaliveTab =
    if (before.choiceAt?.isBefore(at) == false) {
        copy(chosen = before.chosen, closedByUser = before.closedByUser, pickedAt = before.pickedAt, choiceAt = before.choiceAt)
    } else this

/** 这份报告过时了：同一个续问器实例里，编号不比已采用的新。 */
internal fun KeepaliveTab.isStale(report: KeepaliveReport): Boolean = report.instance != null && report.instance == instance && report.seq <= seq

/**
 * 续问器报来的状态。过时的（[isStale]）整份不理；新的按它更新，和记着的比出这期间发生了什么：换了会话、缓存作废（压缩、换模型）、
 * 续过一次。截止和停不停由 [keepaliveSettle] 按更新后的状态算。
 */
internal fun KeepaliveTab.onReport(report: KeepaliveReport, env: KeepaliveEnv, now: Instant): KeepaliveTab {
    if (isStale(report)) return this
    // 同一个续问器接着报，拿作废次数和记着的比；标签刚启动、还没收到过报告时从 0 比（续问器的计数也从 0 起，头一份丢了也不漏）。
    // 实例变了（智能体重新启动而标签没重新登记）状态清掉重来，从这一份起算。
    val continued = instance == null || report.instance == instance
    var t = if (!continued) sessionReset() else this
    // 会话：新会话出现时，接着用会话还空着时在按钮上做的选择（清空后还没发消息就点了关，发了消息也仍关着）；从一个会话换到另一个、
    // 或会话结束了，状态清掉重来——但换会话之后才做的选择留着（这份报告晚到时，用户可能已经在新会话里点过了）。
    t = when {
        report.sessionId == t.sessionId -> t
        t.sessionId == null -> t.copy(sessionId = report.sessionId)
        else -> t.sessionReset().copy(sessionId = report.sessionId).keepChoicesAfter(t, report.sessionAt ?: now)
    }
    // 缓存作废：换模型从头来（新模型的缓存档位可能不同，旧时长不带过去；之后跟设置里的默认值走，或由用户重新选，换模型之后才做的选择留着）；
    // 压缩不换模型，时长与档位都留着，停下等新的请求把缓存写好。
    if (continued && report.sessionId == sessionId && report.epoch > epoch) {
        val at = report.epochAt ?: now
        t = if (report.epochReason == "model") {
            t.sessionReset().copy(sessionId = t.sessionId, stopReason = "model", stoppedAt = at).keepChoicesAfter(t, at)
        } else t.copy(stopReason = report.epochReason.takeIf { it == "endCompact" } ?: "compact", stoppedAt = at, last = null, carried = null, warmAt = null)
    }
    t = t.copy(
        instance = report.instance, seq = report.seq, modLoaded = true, unwarmable = !report.warmable,
        inTurn = report.inTurn, agentsRunning = report.agentsRunning, askingAt = report.askingAt, epoch = report.epoch, turnEndAt = report.turnEndAt,
        requestAt = report.lastAt, prompt = report.prompt?.takeIf { it > 0 && report.lastAt != null },
    ).let { if (report.tier != null) it.copy(tier = report.tier) else it }
    // 当前这份缓存：续问器报的最后一次请求；没有就是没有可续的。模型正在生成时，缓存从那次请求发出时起重新计时（生成中不续）。
    t = if (report.lastAt == null) t.copy(last = null, warmAt = null) else t.copy(carried = null).touched(report.lastAt).touched(report.busyAt)
    // 续的结果：续上了（或缓存已丢失、这次重新写入）都把缓存时刻往后挪；续失败、中转站不留缓存在收尾之后按是否在保温决定停不停。
    val warm = report.warm?.takeIf { t.isNewWarm(it) }
    if (warm != null) t = t.copy(warmAt = warm.at).let { if (warm.outcome == "failed") it else it.touched(warm.at) }
    t = keepaliveSettle(t, env, now)
    if (warm != null && t.covers(now, env)) {
        // 已经不在保温（例如续的过程中用户点了关）时不写停止原因。
        if (warm.outcome == "failed") t = t.copy(stopReason = "failed", stoppedAt = warm.at)
        if (warm.outcome == "lost" && warm.lostStreak >= 2) t = t.copy(stopReason = "relay", stoppedAt = warm.at)
    }
    return t
}

/**
 * 这次续的结果还没记过：续问器每份报告都带最近一次续的结果，同一次只记一次；早于当前这份缓存最后一次请求的不再说明什么。
 * 续上了、缓存已丢失都把缓存时刻往后挪；连续两次读到的缓存不足一半（中转站不保留缓存）、续失败都停下。
 */
private fun KeepaliveTab.isNewWarm(warm: KeepaliveWarm): Boolean {
    val request = requestAt ?: return false
    return last != null && !warm.at.isBefore(request) && (warmAt == null || warm.at.isAfter(warmAt)) &&
        warm.outcome in setOf("warmed", "lost", "failed")
}

/**
 * 回给续问器的话。[report] 是它这次报的，过时的回「不续、不用再问」（续问器只认对最新那份报告的回复，这份回复它本来也不会用）。
 * 只有来问、且模型没在生成时才可能回「现在续」。
 */
internal fun keepaliveReply(tab: KeepaliveTab, report: KeepaliveReport, env: KeepaliveEnv, now: Instant): KeepaliveReply =
    if (report.instance != tab.instance || report.seq != tab.seq) KeepaliveReply(null, false)
    else keepaliveReply(tab, env, now, asking = report.kind == KeepaliveReport.Kind.ASK && report.busyAt == null)
        .copy(agents = keepaliveAgents(tab, env, now))

/**
 * 在跑的子代理现在可不可以续它自己的缓存：跟着它所属的这个会话走（用户定，2026-12-28）——会话在保温（按钮是绿的）才续；会话关了保温、
 * 到点停了、上下文不够没保温，子代理也不续。几点续、续哪个由续问器按每个子代理自己的请求算（各有各的缓存和时长），跑完就不续。
 */
internal fun keepaliveAgents(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): Boolean = tab.agentsRunning && keepaliveOn(tab, env, now)

/** 回给续问器的话。[asking] 为 true 是续问器到点来问、模型没在生成（只有这时可能回「现在续」）。 */
internal fun keepaliveReply(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant, asking: Boolean): KeepaliveReply {
    val block = keepaliveBlock(tab, env, now)
    val tier = tab.tier
    val last = tab.last
    if (keepaliveOn(tab, env, now) && tier != null && last != null) {
        // 到期要压缩、而眼下的缓存撑得到到期：不再续，到期那一刻来问（这时回压缩，见下面）。
        val compactAt = tab.compactAt(env)
        if (compactAt != null && !compactAt.isAfter(tab.expiresAt()!!.minus(LAST_ASK_MARGIN))) return KeepaliveReply(compactAt, warm = false)
        val warmAt = last.plus(tier.warmDelay())
        return if (asking && !now.isBefore(warmAt)) KeepaliveReply(null, warm = true) else KeepaliveReply(warmAt, warm = false)
    }
    if (tab.compactDue(env, now)) return if (asking) KeepaliveReply(null, warm = true, compact = true) else KeepaliveReply(now, warm = false)
    if (block != null && (block.persistent() || block == KeepaliveBlock.NotRunning)) return KeepaliveReply(null, false)
    // 档位暂时读不到时按 1 小时为限接着问：读到是 1 小时档时，用户点开还来得及被问到。
    val expires = (if (tier == null) last?.plus(KeepaliveTier.ONE_HOUR.ttl)?.minus(EXPIRY_MARGIN) else tab.expiresAt()) ?: return KeepaliveReply(null, false)
    // 关着时隔一个询问间隔来问；下一次赶不上就把最后一次排在过期前一刻：快过期时用户才选时长，也还来得及续上。
    val next = minOf(now.plus((tier ?: KeepaliveTier.FIVE_MINUTES).poll), expires.minus(LAST_ASK_MARGIN))
    return KeepaliveReply(next.takeIf { it.isAfter(now) }, false)
}

/**
 * 到期要压缩时，压缩的时刻（就是截止）；不压缩为 null。只在人已离开时压缩：一轮已结束、没有后台任务和子代理。
 * 停在确认上等人时一轮还在进行，Claude Code 不让压缩，照常保温到期。
 */
private fun KeepaliveTab.compactAt(env: KeepaliveEnv): Instant? =
    until?.takeIf { env.compactAtEnd && !inTurn && !agentsRunning && !working(env) }

/**
 * 现在该压缩了：保温到了截止（之前一直在保温：有时长、没停），缓存还活着、能续（压缩读它），人仍不在。
 * 压缩之后续问器报缓存作废（没有可续的缓存），这里自然不再成立，不会压第二次。
 */
private fun KeepaliveTab.compactDue(env: KeepaliveEnv, now: Instant): Boolean {
    val at = compactAt(env) ?: return false
    return !now.isBefore(at) && keepaliveSpan(this, env) != null && stopReason == null && keepaliveBlock(this, env, now) == null
}

/** 按钮看到的状态（[tab] 已收尾）。 */
internal fun keepaliveView(tab: KeepaliveTab, env: KeepaliveEnv, now: Instant): KeepaliveView {
    val span = keepaliveSpan(tab, env)
    // 运行中也倒数：截止随每次请求、每次续往后挪（见 [activity]），看得到离缓存失效还有多久、保温确实在续。
    val until = tab.until
    if (keepaliveOn(tab, env, now)) {
        if (span != null && until != null) return KeepaliveView.On(until, span, env.compactAtEnd, tab.warmAt)
        // 没有人走后的时长、只在人还在楼里时续（1 小时档没选更长的时长）：倒数到缓存过期，每续一次回到满格；人走后不压缩。
        tab.expiresAt()?.let { return KeepaliveView.On(it, null, false, tab.warmAt) }
    }
    // 暂时的原因（没有可续的缓存、内容还少）不妨碍选时长，按关着显示；只有持久的原因和终端没运行才不能选。
    val block = keepaliveBlock(tab, env, now)
    val stop = tab.shownStop(env, now)
    block?.takeIf { !it.transient() }?.let { return KeepaliveView.Blocked(it, stop) }
    // 重启前的缓存：这次进程还没发过请求（没有 last）、按档位算还没过期时才说。
    val carriedUntil = tab.carried?.takeIf { tab.last == null }?.plus((tab.tier ?: KeepaliveTier.FIVE_MINUTES).ttl)?.takeIf { now.isBefore(it) }
    return KeepaliveView.Off(
        stop, tab.closedByUser, resumeSpan = span, smallBelow = env.minTokens.takeIf { block == KeepaliveBlock.Small }, carriedUntil = carriedUntil,
        lastWarm = tab.warmAt, noCache = block == KeepaliveBlock.NoCache,
    )
}
