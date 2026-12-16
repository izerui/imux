package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.PromptCacheEstimate
import com.github.izerui.imux.session.readContextFraction
import com.github.izerui.imux.session.EstimateScan
import com.github.izerui.imux.session.SinceRead
import com.github.izerui.imux.session.readPromptCacheScan
import com.github.izerui.imux.session.readSince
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

private val DIGIT = Regex("\\d")
private val CLOCK_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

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
    val clock = estimate.expiresAt.atZone(zone).format(CLOCK_FORMAT)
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
    val clock = estimate.expiresAt.atZone(zone).format(CLOCK_FORMAT)
    val expiredText = ImuxBundle.message("cache.timer.expired")
    // 只按数字留宽：倒数期间读数宽度不变；到期换成「已到期」时宽度可能变一次，再重新排一次即可。
    val widest = formatCacheRemaining(estimate.ttl).replace(DIGIT, "0")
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

/** 画倒计时线的彩色部分（剩余比例，往左缩）；底轨由调用方先画好，这里不再重画，免得到期前后底轨换色。 */
internal fun paintCacheCountdown(g: java.awt.Graphics2D, bar: CacheBar, x: Int, y: Int, width: Int, height: Int) {
    if (width <= 0) return
    g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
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
 * 每秒一帧的决定：小表显示什么、顶部倒数提交什么、要不要闪「已到期」。不读文件、不碰界面，便于逐支测试。
 *
 * - 小表：开关开着且终端在运行时显示；执行中也显示。
 * - 顶部倒数：只在一轮停下后、提醒时段内出现；只在内容变化时提交（[NoticeUpdate.Change]），从「无」到「无」不提交，
 *   因为提交 null 会清掉用户按 × 收起的记录（编辑器重建时就会被冲掉）。
 * - 到期提示：同一次请求只处理一次。读到时就已到期的（打开早就过期的会话）、到期那一刻看不见标签的、
 *   开关关着或终端没在运行的、会话还在执行的，都只记为处理过、不闪——否则会在之后某个时刻补出一条过时的提示。
 */
internal class PromptCacheWatchState {
    private var posted: Notice? = null
    private var expiredWhenRead = true
    private var expiryHandled: Instant? = null

    /** 读到新估算：换了一次请求时，记下它读到时是否已经到期。 */
    fun onEstimate(previous: PromptCacheEstimate?, next: PromptCacheEstimate?, now: Instant) {
        if (next?.lastRequest != previous?.lastRequest) expiredWhenRead = next?.remaining(now)?.isPositive != true
    }

    /** 换会话：上一个会话的倒数要撤掉（如果挂着）。 */
    fun reset(): NoticeUpdate {
        expiredWhenRead = true
        expiryHandled = null
        return update(null)
    }

    /** 标签不在屏幕上：不刷新显示，只把到期记为处理过（不排队闪现）。 */
    fun offscreen(estimate: PromptCacheEstimate?, now: Instant) {
        if (estimate != null && !estimate.remaining(now).isPositive) expiryHandled = estimate.lastRequest
    }

    fun frame(
        key: String,
        estimate: PromptCacheEstimate?,
        context: Double?,
        now: Instant,
        enabled: Boolean,
        running: Boolean,
    ): Frame {
        val meter = if (enabled && (estimate != null || context != null)) SessionMeter(context, estimate?.let { promptCacheBar(it, now) }) else null
        val notice = update(if (enabled && !running && estimate != null) promptCacheNotice(key, estimate, now) else null)
        var flash: Notice? = null
        if (estimate != null && !estimate.remaining(now).isPositive && expiryHandled != estimate.lastRequest) {
            if (enabled && !running && !expiredWhenRead) flash = promptCacheExpiredNotice(key, estimate)
            expiryHandled = estimate.lastRequest
        }
        return Frame(meter, notice, flash)
    }

    private fun update(notice: Notice?): NoticeUpdate {
        if (notice == null && posted == null) return NoticeUpdate.Keep
        posted = notice
        return NoticeUpdate.Change(notice)
    }

    data class Frame(val meter: SessionMeter?, val notice: NoticeUpdate, val flash: Notice?)
}

/** 顶部倒数这一帧要不要提交：[Keep] 不动，[Change] 提交（null 表示撤掉）。 */
internal sealed interface NoticeUpdate {
    data object Keep : NoticeUpdate
    data class Change(val notice: Notice?) : NoticeUpdate
}

/**
 * 一次读文件的结论：显示什么（[apply] 为 false 时保持上次的样子不动）、要不要隔 5 秒补读、查过的位置推进到哪里（null 不变）。
 */
internal data class ReadDecision(
    val apply: Boolean,
    val estimate: PromptCacheEstimate?,
    val context: Double?,
    val retry: Boolean,
    val checkedTo: Long?,
)

/**
 * 根据这次读到的东西决定显示什么（每秒刷新的循环只负责读文件，决定都在这里，便于逐支测试）：
 * - 尾部看全了（[scan] 完整）：用尾部的结果，查过的位置推进到文件末尾。
 * - 尾部读不到或没看全，就看查证（[since]，新写进来那一段的检查）：
 *   - 查证没做成（读文件出错）：不能单用没看全的尾部结果（末尾只有一次重复上报时会从它的时间重新倒数），保持上次的样子，稍后补读；
 *   - 查到新请求：用它；
 *   - 查过确实没有新请求：接着上次读的（[continuing]）就沿用上次的倒计时，占比按 [mergeRead]（/compact 之后会变）；
 *     第一次读而整个文件都没有请求，就是没有。两种都算查完，不定时补读（文件变了自然会再读），查过的位置推进到读完的地方。
 */
internal fun decideRead(
    scan: EstimateScan?,
    tailContext: Double?,
    since: SinceRead?,
    continuing: Boolean,
    previous: PromptCacheEstimate?,
    previousContext: Double?,
    size: Long,
): ReadDecision {
    if (scan != null && scan.complete) return ReadDecision(true, scan.estimate, tailContext, retry = false, checkedTo = size)
    if (since == null) return ReadDecision(false, previous, previousContext, retry = true, checkedTo = null)
    // 查到新请求就用它。查证结果不确定（Codex 找不到这一轮的模型，先按保守的 5 分钟显示）时稍后补读，并且下次从文件开头查：
    // 这次请求可能已被挤出尾部，而这一轮的换模型记录可能在上次查过的位置之前，从头查才都看得到。
    // 本来就是从开头查的还不确定，说明文件里确实没有模型记录，再查也一样：当作查完，不再定时重扫整个文件。
    since.estimate?.let {
        val settled = since.certain || since.fromStart
        return ReadDecision(true, it, since.context, retry = !settled, checkedTo = if (settled) size else 0L)
    }
    // 查过确实没有新请求就是查完了，不定时补读：文件不变时结论也不变（最后一次用量被挤出尾部时，补读只会每 5 秒白扫两遍）。
    // 末尾那半行写完、或有新内容写进来，文件大小就变了，下一秒自然会再读（见 [shouldRead]）。
    val (estimate, context) = mergeRead(previous, previousContext, null, tailContext, noNewRequest = continuing, contextChanged = since.compacted)
    return ReadDecision(true, estimate, context, retry = false, checkedTo = since.scannedTo)
}

/**
 * 这一秒要不要读会话文件：文件变了（大小变了、换了文件）就马上读；没变时只在上次读失败、补读的时刻（[retryAt]）到了才读。
 * 补读的等待只拦「没变化的文件反复读」，不拦新写进来的内容——否则新请求写进来了，小表还要等几秒才更新，期间按旧请求倒数。
 */
internal fun shouldRead(size: Long, readSize: Long, pathChanged: Boolean, retryAt: Instant?, now: Instant): Boolean =
    size != readSize || pathChanged || (retryAt != null && !now.isBefore(retryAt))

/**
 * 合并这次读到的结果（缓存估算、上下文占比）与上次的。
 *
 * 读到了新请求（[next] 不为空）：完全以这次为准，占比认不出（比如换成了认不出窗口大小的模型）就不显示，不沿用旧模型的数字。
 * 没读到新请求：只有查证过上次之后确实没有新请求（[noNewRequest]，把新写进来的那一段从头查过）才沿用上次的倒计时；
 * 占比则另算——没有新请求不等于占比没变（/compact 压缩上下文后不发请求占比也会变小）：这次算得出（[nextContext]）就用这次的，
 * 算不出时，那一段里做过压缩（[contextChanged]）就不显示，没做过才沿用上次的。
 * 没查证（换了文件、文件变短、查不了）就清空，宁可不显示也不显示过时的读数。
 */
internal fun mergeRead(
    previous: PromptCacheEstimate?,
    previousContext: Double?,
    next: PromptCacheEstimate?,
    nextContext: Double?,
    noNewRequest: Boolean,
    contextChanged: Boolean = false,
): Pair<PromptCacheEstimate?, Double?> = when {
    next != null -> next to nextContext
    noNewRequest -> previous to (nextContext ?: previousContext.takeIf { !contextChanged })
    else -> null to nextContext
}

/**
 * 在图标组的双轨小表里显示上下文占比和缓存剩余时间：会话执行中也一直显示、跟着每次请求更新
 * （执行中缓存不断被刷新，倒计时会一直接近满格，这正是真实情况）；停下后倒数，缓存快到期时在终端顶部倒数，
 * 到点闪一条「按估算已到期，可能已失效」。顶部倒数和到期提示只在停下后出现，执行中不打扰。显示的决定见 [PromptCacheWatchState]。
 *
 * 会话记录有新内容时插件收不到通知（判断轮次开始、结束的 TurnWatcher 也是按秒查文件大小），这里同样每秒看一眼
 * 文件大小，变了才重新读文件尾部（缓存估算和上下文占比都从这里来，不依赖任何插件）；读不到请求记录时 5 秒后再试
 * （防止一次读失败就一直空着）。标签不在屏幕上、开关关着、终端已退出时都不读文件，切回来一秒内补上。
 * 会话换 key（/clear、/new）时改看新会话，小表直接换成新读数，不先清空（免得闪一下）。
 * 某一帧出错只记日志、下一秒照常继续，不让这个标签的小表永久消失。
 */
internal fun CoroutineScope.watchPromptCache(
    project: Project,
    file: AgentTerminalVirtualFile,
    keys: StateFlow<String>,
    sink: NoticeSink,
    onScreen: () -> Boolean,
    meter: (SessionMeter?) -> Unit,
): Job = launch(Dispatchers.EDT + ModalityState.any().asContextElement()) {
    val monitor = SessionMonitor.getInstance(project)
    fun enabled() = !project.isDisposed && ImuxSettings.getInstance().state.promptCacheReminderEnabled &&
        file.terminalView.sessionState.value is TerminalViewSessionState.Running
    val state = PromptCacheWatchState()
    fun apply(update: NoticeUpdate) {
        if (update is NoticeUpdate.Change) sink.persistent(update.notice)
    }
    keys.collectLatest { key ->
        apply(state.reset())
        var readSize = -1L
        var readPath: java.nio.file.Path? = null
        // 已经查过的文件和位置：这个位置之前有没有请求都已知道（上次尾部读到结果时的文件大小，或上次查证读到的位置）。
        // 这次读不到时，只需查这个位置之后新写进来的那一段（见 [mergeRead]）。
        var checkedPath: java.nio.file.Path? = null
        var checkedTo = -1L
        // 上次读失败、文件又没变时，到这个时刻再读一次；null 表示没有要补的重读。
        var retryAt: Instant? = null
        var estimate: PromptCacheEstimate? = null
        var context: Double? = null
        while (true) {
            var wait = 1000L
            try {
                val now = Instant.now()
                if (!onScreen()) {
                    state.offscreen(estimate, now)
                } else {
                    val enabled = enabled()
                    val transcript = monitor.model.sessionOf(key)?.takeIf { it.agentType == file.agentType }?.filePath
                    if (enabled && transcript != null) {
                        val size = withContext(Dispatchers.IO) { runCatching { java.nio.file.Files.size(transcript) }.getOrDefault(-1L) }
                        if (shouldRead(size, readSize, transcript != readPath, retryAt, Instant.now())) {
                            retryAt = null
                            readSize = size
                            readPath = transcript
                            val (scan, tailContext) = withContext(Dispatchers.IO) {
                                readPromptCacheScan(file.agentType, transcript) to readContextFraction(file.agentType, transcript)
                            }
                            // 尾部读不到请求或没看全时，查上次查过的位置之后新写进来的那一段（第一次读、换了文件、文件变短就从头查）。
                            val continuing = transcript == checkedPath && checkedTo in 0..size
                            val since = if (scan != null && scan.complete) null else withContext(Dispatchers.IO) {
                                readSince(file.agentType, transcript, if (continuing) checkedTo else 0L, estimate?.takeIf { continuing })
                            }
                            val decision = decideRead(scan, tailContext, since, continuing, estimate, context, size)
                            if (decision.retry) retryAt = Instant.now().plusSeconds(RETRY_SECONDS)
                            decision.checkedTo?.let {
                                checkedPath = transcript
                                checkedTo = it
                            }
                            if (decision.apply) {
                                state.onEstimate(estimate, decision.estimate, Instant.now())
                                estimate = decision.estimate
                                context = decision.context
                            }
                        }
                    }
                    // Pi 的占比来自扩展上报，不在会话文件里，每秒取最新的一次。
                    val fraction = context ?: file.piCapabilitiesFor(key)?.contextPercent?.takeIf { it in 0..100 }?.let { it / 100.0 }
                    val frameAt = Instant.now()
                    val frame = state.frame(key, estimate, fraction, frameAt, enabled, running = key in monitor.runningFlow.value)
                    meter(frame.meter)
                    apply(frame.notice)
                    frame.flash?.let(sink::flash)
                    // 倒数中对齐到整秒跳动，读数不会忽快忽慢。
                    estimate?.remaining(frameAt)?.takeIf { it.isPositive }?.let { left ->
                        wait = (left.toMillis() % 1000).takeIf { it > 0 } ?: 1000
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                WATCH_LOG.warn("缓存倒计时这一帧出错，已忽略", e)
            }
            delay(wait)
        }
    }
}

private const val RETRY_SECONDS = 5L
private val WATCH_LOG = com.intellij.openapi.diagnostic.logger<PromptCacheWatchState>()

