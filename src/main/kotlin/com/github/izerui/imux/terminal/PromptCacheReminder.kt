package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.PromptCacheEstimate
import com.github.izerui.imux.session.readContextFraction
import com.github.izerui.imux.session.readPromptCacheEstimate
import com.github.izerui.imux.settings.ImuxSettings
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.project.Project
import com.intellij.terminal.frontend.view.TerminalViewSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import kotlin.math.roundToLong
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 剩余时长写成 `m:ss`，满一小时写成 `h:mm:ss`；已过期按 0 算。 */
internal fun formatCacheRemaining(left: Duration): String {
    val seconds = left.seconds.coerceAtLeast(0)
    val h = seconds / 3600
    val m = seconds % 3600 / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** 会话信息弹窗双轨表下面的灰字：未到期写「缓存估计 17:18 左右到期 · 最后一次请求 + 5 分钟」，到期后写「按估算 17:18 左右到期，缓存可能已失效」。 */
internal fun promptCacheStatus(estimate: PromptCacheEstimate, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
    val clock = estimate.expiresAt.atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
    return if (estimate.remaining(now).isPositive) ImuxBundle.message("session.info.cache.until", clock, estimate.ttl.toMinutes())
    else ImuxBundle.message("session.info.cache.expired", clock)
}

/** 悬停说明：按哪一档估的、为什么只是估算。 */
internal fun promptCacheTooltip(estimate: PromptCacheEstimate): String =
    ImuxBundle.message("session.info.cache.tip", estimate.ttl.toMinutes())

/**
 * 快失效时终端顶部的常驻提示；还没到提醒时段或已过期时返回 null。
 * key 带上最后一次请求的时刻：用户按 × 收起的只是这一次，下一轮结束后的提醒照常出现。
 */
internal fun promptCacheNotice(sessionKey: String, estimate: PromptCacheEstimate, now: Instant): Notice? {
    val left = estimate.remaining(now)
    if (left.isNegative || left.isZero || left > estimate.reminderLead) return null
    return Notice(
        key = "cache:$sessionKey:${estimate.lastRequest.toEpochMilli()}",
        tone = NoticeTone.INFO,
        text = ImuxBundle.message("cache.notice.expiring", formatCacheRemaining(left)),
        icon = AllIcons.Vcs.History,
        countdown = (left.toMillis().toFloat() / estimate.reminderLead.toMillis()).coerceIn(0f, 1f),
    )
}

/** 缓存倒计时的颜色档：绿（充裕）→ 橙（快到提醒时段）→ 红（提醒时段内）→ 灰（估算已到期）。 */
internal enum class CacheLevel { FRESH, SOON, EXPIRING, EXPIRED }

/**
 * 缓存倒计时的一帧：[remaining] 是剩余比例（1 刚请求完 → 0 估算到期），线从满格往左缩短；
 * [text] 是时钟旁的读数（「4:12」或「已到期」），[widest] 是这一档倒数时最宽的读数（只含数字），用来固定宽度、倒数时不让图标组跟着跳。
 */
internal data class CacheBar(
    val remaining: Double,
    val level: CacheLevel,
    val text: String,
    val tooltip: String,
    val widest: String,
)

/**
 * 图标组双轨小表（[StripMeter]）的一帧：[context] 是上下文占比（0～1，拿不到为 null），[cache] 是缓存倒计时（读不到为 null）。
 */
internal data class SessionMeter(val context: Double?, val cache: CacheBar?)

/** 图标组里上下文读数的文字和悬停说明。 */
internal fun contextReadout(fraction: Double): Pair<String, String> {
    val percent = "${Math.round(fraction * 100)}%"
    val tip = ImuxBundle.message(if (fraction >= COMPACT_NEAR_LIMIT) "meter.context.tip.near" else "meter.context.tip", percent)
    return percent to tip
}

/**
 * 按剩余时间定长度和颜色。红色与顶部倒数提示同一时刻出现（剩 [PromptCacheEstimate.reminderLead]），
 * 橙色再提前一个同样长的时段。长度按 0.5% 取整，避免每秒都因为极小的差别重画。
 */
internal fun promptCacheBar(estimate: PromptCacheEstimate, now: Instant, zone: ZoneId = ZoneId.systemDefault()): CacheBar {
    val left = estimate.remaining(now)
    val clock = estimate.expiresAt.atZone(zone).format(DateTimeFormatter.ofPattern("HH:mm"))
    val expiredText = ImuxBundle.message("cache.timer.expired")
    // 只按数字留宽：倒数期间读数宽度不变；到期换成「已到期」时宽度可能变一次，再重新排一次即可。
    val widest = formatCacheRemaining(estimate.ttl).replace(Regex("\\d"), "0")
    if (!left.isPositive) {
        return CacheBar(0.0, CacheLevel.EXPIRED, expiredText, ImuxBundle.message("cache.timer.expired.tip", clock), widest)
    }
    val lead = estimate.reminderLead
    val level = when {
        left <= lead -> CacheLevel.EXPIRING
        left <= lead.multipliedBy(2) -> CacheLevel.SOON
        else -> CacheLevel.FRESH
    }
    val fraction = (left.toMillis().toDouble() / estimate.ttl.toMillis()).coerceIn(0.0, 1.0)
    val text = formatCacheRemaining(left)
    return CacheBar(
        (fraction * 200).roundToLong() / 200.0, level, text,
        ImuxBundle.message("cache.timer.tip", text, clock, estimate.ttl.toMinutes()), widest,
    )
}

/** 倒计时的颜色。横幅边框色在浅色主题下太淡，用文字级的成功／警告／错误色，主题没定义时用同色系兜底；到期用次要文字灰。 */
internal fun cacheLevelColor(level: CacheLevel): java.awt.Color = when (level) {
    CacheLevel.FRESH -> com.intellij.ui.JBColor.namedColor("Label.successForeground", com.intellij.ui.JBColor(0x208A3C, 0x57965C))
    CacheLevel.SOON -> com.intellij.ui.JBColor.namedColor("Label.warningForeground", com.intellij.ui.JBColor(0xC27D04, 0xD6AE58))
    CacheLevel.EXPIRING -> com.intellij.ui.JBColor.namedColor("Label.errorForeground", com.intellij.ui.JBColor(0xDB3B4B, 0xE55765))
    CacheLevel.EXPIRED -> com.intellij.util.ui.UIUtil.getContextHelpForeground()
}

/** 两行共用的分割线位置：50% 是参考线（灰），80% 是建议压缩的门槛（橙）。 */
internal val SHARED_GRID = listOf(0.5, COMPACT_NEAR_LIMIT)

/** 分割线的颜色：80% 门槛橙色，其余灰色。弹窗框顶的百分比小旗用同一颜色。 */
internal fun sharedGridColor(at: Double): java.awt.Color =
    if (at == COMPACT_NEAR_LIMIT) cacheLevelColor(CacheLevel.SOON) else com.intellij.util.ui.UIUtil.getContextHelpForeground()

/**
 * 两行共用的分割线：50% 和 80% 各一条，从上一行画到下一行，两行用同一把尺子，
 * 上下文用到几成、缓存还剩几成可以直接对着看。会话信息弹窗和图标组小表共用。
 */
internal fun paintSharedGrid(g: java.awt.Graphics2D, railX: Int, railW: Int, top: Int, bottom: Int) {
    if (railW <= 0 || bottom <= top) return
    fun s(v: Float) = com.intellij.ui.scale.JBUIScale.scale(v)
    val dash = java.awt.BasicStroke(s(1f), java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10f, floatArrayOf(s(2f), s(2f)), 0f)
    val old = g.stroke
    g.stroke = dash
    SHARED_GRID.forEach { at ->
        g.color = sharedGridColor(at)
        val x = railX + (railW * at).toInt()
        g.drawLine(x, top, x, bottom)
    }
    g.stroke = old
}

/** 画一条往左缩短的倒计时线：底色是整条轨道，彩色部分是剩余比例；到期只剩轨道。 */
internal fun paintCacheCountdown(g: java.awt.Graphics2D, bar: CacheBar, x: Int, y: Int, width: Int, height: Int) {
    if (width <= 0) return
    g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = com.intellij.util.ui.JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground()
    g.fillRoundRect(x, y, width, height, height, height)
    val filled = (width * bar.remaining).toInt()
    if (filled <= 0) return
    g.color = cacheLevelColor(bar.level)
    g.fillRoundRect(x, y, filled.coerceAtLeast(height), height, height, height)
}

/**
 * 终端右上角图标组里的双轨小表（排在审查结果之后、功能按钮之前）：会话信息弹窗「双轨同框」的紧凑版（图标组只有一行高，放不下名字）。
 * 一个小框里上下两行「读数 + 轨道」：上面「9%」配粗轨（品牌色，过 80% 变橙），下面「4:12」配细轨（缓存倒计时，
 * 绿→橙→红，往左缩；估算到期后轨道清空、读数变灰「已到期」）。两行共用 50%（灰）、80%（橙）两条分割虚线。
 * 只有一项时框里只画那一行。悬停哪一行就说明哪一行，读屏念两行读数。
 */
internal class StripMeter(private val agentType: com.github.izerui.imux.model.AgentType?) : javax.swing.JComponent() {
    private var meter: SessionMeter? = null

    init {
        toolTipText = ""
        isOpaque = false
    }

    private fun font() = com.intellij.util.ui.JBUI.Fonts.miniFont()
    private fun scale(v: Int) = com.intellij.util.ui.JBUI.scale(v)
    private fun rows(m: SessionMeter? = meter) = listOfNotNull(m?.context?.let { 0 }, m?.cache?.let { 1 })

    /** 读数栏宽度：按「100%」、这一档最宽的倒数数字、「已到期」三者最宽的留，倒数和到期前后都不挪动轨道。 */
    private fun valueWidth(m: SessionMeter?): Int {
        val fm = getFontMetrics(font())
        val cache = m?.cache?.let { maxOf(fm.stringWidth(it.widest), fm.stringWidth(ImuxBundle.message("cache.timer.expired"))) } ?: 0
        val context = if (m?.context != null) fm.stringWidth("100%") else 0
        return maxOf(cache, context)
    }

    /** 换内容；返回尺寸是否变了（行数或读数栏宽度），需要重新布局。 */
    fun show(next: SessionMeter?): Boolean {
        val before = rows() to valueWidth(meter)
        meter = next
        repaint()
        return before != (rows() to valueWidth(meter))
    }

    override fun getPreferredSize(): java.awt.Dimension =
        java.awt.Dimension(scale(6) + valueWidth(meter) + scale(6) + scale(RAIL) + scale(7), scale(24))

    override fun getMaximumSize(): java.awt.Dimension = preferredSize
    override fun getMinimumSize(): java.awt.Dimension = preferredSize

    /** 每一行的中线；两行时上下分开，一行时居中。 */
    private fun centers(count: Int): List<Int> =
        if (count <= 1) listOf(height / 2) else listOf(height / 2 - scale(5), height / 2 + scale(5))

    override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
        val m = meter ?: return null
        val lines = rows(m)
        val index = if (lines.size > 1 && event.y > height / 2) 1 else 0
        return when (lines.getOrNull(index)) {
            0 -> m.context?.let { contextReadout(it).second }
            1 -> m.cache?.tooltip
            else -> null
        }
    }

    override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleName() = meter?.let { m ->
                listOfNotNull(
                    m.context?.let { ImuxBundle.message("session.info.meter.context") + " " + contextReadout(it).first },
                    m.cache?.let { ImuxBundle.message("session.info.cache") + " " + it.text },
                ).joinToString(", ")
            }
            override fun getAccessibleRole() = javax.accessibility.AccessibleRole.LABEL
        }
        return accessibleContext
    }

    override fun paintComponent(g: java.awt.Graphics) {
        val m = meter ?: return
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            com.intellij.ide.ui.UISettings.setupAntialiasing(g2)
            val arc = scale(6)
            g2.color = STRIP_METER_FILL
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = STRIP_METER_BORDER
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.font = font()
            val fm = g2.fontMetrics
            val valueRight = scale(6) + valueWidth(m)
            val railX = valueRight + scale(6)
            val railW = scale(RAIL)
            val lines = rows(m)
            val centers = centers(lines.size)
            lines.forEachIndexed { i, kind ->
                val c = centers[i]
                fun value(text: String, color: java.awt.Color) {
                    g2.color = color
                    g2.drawString(text, valueRight - fm.stringWidth(text), c - fm.height / 2 + fm.ascent)
                }
                when (kind) {
                    0 -> {
                        val f = m.context ?: return@forEachIndexed
                        val near = f >= COMPACT_NEAR_LIMIT
                        val color = when {
                            near -> cacheLevelColor(CacheLevel.SOON)
                            agentType != null -> com.github.izerui.imux.icons.AgentBrand.accent(agentType)
                            else -> com.intellij.util.ui.UIUtil.getContextHelpForeground()
                        }
                        value(contextReadout(f).first, color)
                        val h = scale(4)
                        g2.color = STRIP_METER_TRACK
                        g2.fillRoundRect(railX, c - h / 2, railW, h, h, h)
                        val w = (railW * f.coerceIn(0.0, 1.0)).toInt()
                        if (w > 0) {
                            g2.paint = if (near || agentType == null) color
                            else com.github.izerui.imux.icons.AgentBrand.gradient(agentType).let { (from, to) ->
                                java.awt.GradientPaint(railX.toFloat(), 0f, from, (railX + railW).toFloat(), 0f, to)
                            }
                            g2.fillRoundRect(railX, c - h / 2, w.coerceAtLeast(h), h, h, h)
                        }
                    }
                    1 -> {
                        val bar = m.cache ?: return@forEachIndexed
                        value(bar.text, cacheLevelColor(bar.level))
                        val h = scale(2)
                        g2.color = STRIP_METER_TRACK
                        g2.fillRoundRect(railX, c - h / 2, railW, h, h, h)
                        if (bar.level != CacheLevel.EXPIRED) paintCacheCountdown(g2, bar, railX, c - h / 2, railW, h)
                    }
                }
            }
            // 两行共用的分割线：50%（灰）和 80%（橙，门槛），从第一行上方画到最后一行下方。
            paintSharedGrid(g2, railX, railW, centers.first() - scale(5), centers.last() + scale(4))
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val RAIL = 48
        val STRIP_METER_FILL = com.intellij.ui.JBColor(0xF5F6F8, 0x1E1F22)
        val STRIP_METER_BORDER = com.intellij.ui.JBColor.namedColor("Component.borderColor", com.intellij.ui.JBColor(0xD3D5DB, 0x43454A))
        val STRIP_METER_TRACK = com.intellij.ui.JBColor.namedColor("ProgressBar.trackColor", com.intellij.ui.JBColor(0xE4E6EB, 0x393B40))
    }
}


/** 刚失效时的一次性提示。 */
internal fun promptCacheExpiredNotice(sessionKey: String, estimate: PromptCacheEstimate) = Notice(
    key = "cache-expired:$sessionKey:${estimate.lastRequest.toEpochMilli()}",
    tone = NoticeTone.INFO,
    text = ImuxBundle.message("cache.notice.expired"),
    icon = AllIcons.Vcs.History,
)

/**
 * 在图标组的双轨小表里显示上下文占比和缓存剩余时间：会话执行中也一直显示、跟着每次请求更新
 * （执行中缓存不断被刷新，倒计时会一直接近满格，这正是真实情况）；停下后倒数，缓存快到期时在终端顶部倒数，
 * 到点闪一条「按估算已到期，可能已失效」。顶部倒数和到期提示只在停下后出现，执行中不打扰。
 *
 * 会话记录有新内容时插件收不到通知（判断轮次开始、结束的 TurnWatcher 也是按秒查文件大小），这里同样每秒看一眼
 * 文件大小，变了才重新读文件尾部；读不到请求记录时 5 秒后再试（防止一次读失败就一直空着）。Claude 的上下文占比
 * 来自 claude-hud 另写的小快照，每秒重读。小表看不见时（设置关掉、终端已退出）不读任何文件。
 * 会话换 key（/clear、/new）时改看新会话。打开标签时缓存早已到期的，直接显示「已到期」，但不补到期提示；
 * 到期那一刻提示不该出现（设置关着、终端没在运行、会话在执行）的，之后也不补。
 * 顶部倒数只在内容变化时提交：编辑器重建（拖动、移动标签）时不先清空，用户按 × 收起的记录就不会被冲掉。
 */
internal fun CoroutineScope.watchPromptCache(
    project: Project,
    file: AgentTerminalVirtualFile,
    keys: StateFlow<String>,
    sink: NoticeSink,
    meter: (SessionMeter?) -> Unit,
): Job = launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
    val monitor = SessionMonitor.getInstance(project)
    fun visible() = !project.isDisposed && ImuxSettings.getInstance().state.promptCacheReminderEnabled &&
        file.terminalView.sessionState.value is TerminalViewSessionState.Running
    // 上一次提交的顶部倒数；只有从「有」变「无」时才提交 null（提交 null 会清掉收起记录）。
    var posted: Notice? = null
    fun post(notice: Notice?) {
        if (notice == null && posted == null) return
        posted = notice
        sink.persistent(notice)
    }
    keys.collectLatest { key ->
        post(null)
        meter(null)
        var readSize = -1L
        var readPath: java.nio.file.Path? = null
        var retryAt = Instant.MIN
        var estimate: PromptCacheEstimate? = null
        var context: Double? = null
        // 读到时就已经到期的估算不补到期提示；同一次请求只处理一次到期（提示过或不该提示都算）。
        var expiredWhenRead = true
        var expiryHandled: Instant? = null
        while (true) {
            val shown = visible()
            val transcript = monitor.model.sessionOf(key)?.takeIf { it.agentType == file.agentType }?.filePath
            if (shown && transcript != null) {
                val size = withContext(Dispatchers.IO) { runCatching { java.nio.file.Files.size(transcript) }.getOrDefault(-1L) }
                if ((size != readSize || transcript != readPath) && !Instant.now().isBefore(retryAt)) {
                    readSize = size
                    readPath = transcript
                    val (nextEstimate, nextContext) = withContext(Dispatchers.IO) {
                        readPromptCacheEstimate(file.agentType, transcript) to
                            readContextFraction(file.agentType, transcript).takeIf { file.agentType != com.github.izerui.imux.model.AgentType.CLAUDE }
                    }
                    if (nextEstimate == null) {
                        // 读失败和「确实还没有请求」分不清：隔 5 秒再读一次，既不一直空着，也不每秒重读大文件。
                        readSize = -1L
                        retryAt = Instant.now().plusSeconds(RETRY_SECONDS)
                    }
                    if (nextEstimate?.lastRequest != estimate?.lastRequest) {
                        expiredWhenRead = nextEstimate?.remaining(Instant.now())?.isPositive != true
                    }
                    estimate = nextEstimate
                    if (file.agentType != com.github.izerui.imux.model.AgentType.CLAUDE) context = nextContext
                }
                // Claude 的占比来自 claude-hud 状态栏另写的快照，可能比会话记录晚一步写入：每秒重读这个小文件。
                if (file.agentType == com.github.izerui.imux.model.AgentType.CLAUDE) {
                    context = withContext(Dispatchers.IO) { readContextFraction(file.agentType, transcript) }
                }
            }
            // Pi 的占比来自扩展上报，不在会话文件里，每秒取最新的一次。
            val fraction = context ?: file.piCapabilitiesFor(key)?.contextPercent?.takeIf { it in 0..100 }?.let { it / 100.0 }
            val now = Instant.now()
            val running = key in monitor.runningFlow.value
            val current = estimate
            meter(if (shown && (current != null || fraction != null)) SessionMeter(fraction, current?.let { promptCacheBar(it, now) }) else null)
            val left = current?.remaining(now)
            post(if (shown && !running && current != null) promptCacheNotice(key, current, now) else null)
            if (current != null && left != null && !left.isPositive && expiryHandled != current.lastRequest) {
                if (shown && !running && !expiredWhenRead) sink.flash(promptCacheExpiredNotice(key, current))
                expiryHandled = current.lastRequest
            }
            // 对齐到整秒跳动，倒数读数不会忽快忽慢。
            delay(left?.takeIf { it.isPositive }?.let { (it.toMillis() % 1000).takeIf { ms -> ms > 0 } } ?: 1000)
        }
    }
}

private const val RETRY_SECONDS = 5L

