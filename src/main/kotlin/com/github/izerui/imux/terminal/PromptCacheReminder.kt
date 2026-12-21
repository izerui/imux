package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.NoticeTone
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.PromptCacheEstimate
import com.github.izerui.imux.session.CacheLedgers
import com.github.izerui.imux.session.ContextReading
import com.github.izerui.imux.session.WindowCatalog
import com.github.izerui.imux.session.WindowSource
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
internal data class SessionMeter(
    val context: Double?,
    val cache: CacheBar?,
    /** 整个会话（含子代理）累计的命中拆分：有就把上下文轨分成「命中 / 新算」两段，悬停写出累计数；没有就单色。 */
    val sessionHit: com.github.izerui.imux.session.CacheHit? = null,
    val used: Long? = null,
    val source: WindowSource? = null,
) {
    val estimated = source?.estimated == true
    val label = contextLabel(context, used, estimated)
}

internal fun contextLabel(fraction: Double?, used: Long?, estimated: Boolean): String? =
    if (fraction == null) used?.let(::shortTokens)
    else (if (estimated) "≈" else "") + "${Math.round(fraction * 100)}%"

/** 图标组里上下文读数的文字和悬停说明。 */
internal fun contextReadout(fraction: Double, estimated: Boolean = false): Pair<String, String> {
    val percent = contextLabel(fraction, null, estimated)!!
    val tip = ImuxBundle.message(if (fraction >= COMPACT_NEAR_LIMIT) "meter.context.tip.near" else "meter.context.tip", percent)
    return percent to tip
}

/**
 * 命中率的读数。四舍五入后两头会和旁边的数字打架：99.8% 写成「100%」却还写着「新算 538」，0.3% 写成「0%」却有命中，
 * 所以只要两部分都不为零，就限定在 1%～99%。弹窗图例、小表悬停、读屏都用这一个。
 */
internal fun hitPercentText(ratio: Double): String {
    val percent = Math.round(ratio * 100).toInt()
    val shown = when {
        ratio > 0 && ratio < 1 -> percent.coerceIn(1, 99)
        else -> percent
    }
    return "$shown%"
}

private fun ratioText(ratio: Double): String = hitPercentText(ratio)

/**
 * Token 数的简写：不到一千照写，之后按 K / M / B，保留三位有效数字（12.8M、1.27M、312K）。
 * 会话累计动辄上亿，写全了一行放不下；各语言统一这一种写法，完整数字在悬停说明里。
 */
internal fun shortTokens(n: Long): String {
    val (unit, suffix) = listOf(1_000_000_000L to "B", 1_000_000L to "M", 1_000L to "K").firstOrNull { n >= it.first } ?: return n.toString()
    val x = n.toDouble() / unit
    val text = when {
        x >= 100 -> "%.0f".format(java.util.Locale.ROOT, x)
        x >= 10 -> "%.1f".format(java.util.Locale.ROOT, x)
        else -> "%.2f".format(java.util.Locale.ROOT, x)
    }
    return (if ('.' in text) text.trimEnd('0').trimEnd('.') else text) + suffix
}

/** 「整个会话（含子代理）：命中缓存 12,840,330（91%），新算 1,269,920，输出 312,408」；没有时为 null。 */
internal fun sessionHitLine(sessionHit: com.github.izerui.imux.session.CacheHit?): String? {
    val ratio = sessionHit?.ratio ?: return null
    val number = java.text.NumberFormat.getIntegerInstance()
    return ImuxBundle.message(
        "meter.context.session.tip",
        number.format(sessionHit.read), ratioText(ratio), number.format(sessionHit.fresh), number.format(sessionHit.output),
    )
}

/** 上下文那一行的悬停说明：占比一句，后面接整个会话的累计（有才写）。 */
internal fun contextTooltip(fraction: Double?, sessionHit: com.github.izerui.imux.session.CacheHit?, used: Long? = null, source: WindowSource? = null): String =
    listOfNotNull(
        fraction?.let { contextReadout(it, source?.estimated == true).second },
        source?.let { ImuxBundle.message(it.tip) },
        if (fraction == null && used != null) ImuxBundle.message("session.info.last") + ": $used / ?" else null,
        sessionHitLine(sessionHit),
    ).joinToString("\n")

/** 上下文轨的底色：会话信息弹窗和图标组小表共用，新算那段的浅色也按它调出来。 */
internal val CONTEXT_TRACK: java.awt.Color =
    com.intellij.ui.JBColor.namedColor("ProgressBar.trackColor", com.intellij.ui.JBColor(0xE4E6EB, 0x393B40))

/**
 * 上下文的颜色档，越满越重，和两条分割虚线对应：不到 50% 是智能体品牌色，50%～80% 橙，80%（建议压缩）起红。
 * 轨道、读数、弹窗大字都按它。
 */
internal fun contextLevelColor(agentType: com.github.izerui.imux.model.AgentType?, fraction: Double): java.awt.Color = when {
    fraction >= COMPACT_NEAR_LIMIT -> cacheLevelColor(CacheLevel.EXPIRING)
    fraction >= CONTEXT_HALF -> cacheLevelColor(CacheLevel.SOON)
    agentType != null -> com.github.izerui.imux.icons.AgentBrand.accent(agentType)
    else -> com.intellij.util.ui.UIUtil.getContextHelpForeground()
}

/** 不到这里是品牌色，过了变橙。 */
internal const val CONTEXT_HALF = 0.5

/**
 * 上下文轨两段的颜色：命中缓存是这一档的实色，新算是同色往轨道底色调淡的浅色。颜色档只看占比，
 * 两段只差深浅，越满整条越红；弹窗图例的小色块用同一对颜色。
 */
internal fun contextHitColors(agentType: com.github.izerui.imux.model.AgentType?, fraction: Double): Pair<java.awt.Color, java.awt.Color> {
    val level = contextLevelColor(agentType, fraction)
    return level to com.intellij.ui.ColorUtil.mix(level, CONTEXT_TRACK, FRESH_FADE)
}

/** 新算那段往轨道底色调淡的比例：深色主题下再淡就和空轨道分不清，浅色主题下再浓就和命中段分不清。 */
internal const val FRESH_FADE = 0.45

/**
 * 画上下文轨的填充部分（底轨由调用方先画好）。颜色按占比定档（[contextLevelColor]）；有命中拆分时分两段：
 * 左边命中缓存是实色，右边新算是同色的浅色；没有拆分时整条实色。会话信息弹窗和图标组小表共用。
 */
internal fun paintContextFill(
    g: java.awt.Graphics2D,
    agentType: com.github.izerui.imux.model.AgentType?,
    fraction: Double,
    hit: com.github.izerui.imux.session.CacheHit?,
    x: Int, y: Int, width: Int, height: Int,
) {
    val f = fraction.coerceIn(0.0, 1.0)
    val w = (width * f).toInt()
    if (w <= 0) return
    val total = w.coerceAtLeast(height)
    val ratio = hit?.ratio
    val (hitColor, freshColor) = contextHitColors(agentType, f)
    g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
    if (ratio != null) {
        // 两段都画整条圆角（带抗锯齿），再用矩形各切一半：按圆角形状裁剪不抗锯齿，两端圆头会出锯齿；
        // 矩形裁剪落在整像素上，接缝是一条直边，两段互不叠色。
        val read = (total * ratio).toInt()
        val old = g.clip
        listOf(hitColor to (x until x + read), freshColor to (x + read until x + total)).forEach { (color, span) ->
            if (span.isEmpty()) return@forEach
            g.clip = old
            g.clipRect(span.first, y, span.last - span.first + 1, height)
            g.color = color
            g.fillRoundRect(x, y, total, height, height, height)
        }
        g.clip = old
        return
    }
    g.color = hitColor
    g.fillRoundRect(x, y, total, height, height, height)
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

/** 两行共用的分割线位置：50%（上下文从这里变橙）和 80%（建议压缩，从这里变红）。 */
internal val SHARED_GRID = listOf(CONTEXT_HALF, COMPACT_NEAR_LIMIT)

/** 分割线的颜色就是过了它之后上下文的颜色：50% 橙、80% 红。弹窗框顶的百分比小旗用同一颜色。 */
internal fun sharedGridColor(at: Double): java.awt.Color = contextLevelColor(null, at)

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
    private fun rows(m: SessionMeter? = meter) = listOfNotNull(m?.label?.let { 0 }, m?.cache?.let { 1 })

    /** 读数栏宽度：按「100%」、这一档最宽的倒数数字、「已到期」三者最宽的留，倒数和到期前后都不挪动轨道。 */
    private fun valueWidth(m: SessionMeter?): Int {
        val fm = getFontMetrics(font())
        val cache = m?.cache?.let { maxOf(fm.stringWidth(it.widest), fm.stringWidth(ImuxBundle.message("cache.timer.expired"))) } ?: 0
        val context = m?.label?.let { maxOf(fm.stringWidth(it), fm.stringWidth(if (m.estimated) "≈100%" else "100%")) } ?: 0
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
            0 -> contextTooltip(m.context, m.sessionHit, m.used, m.source)
            1 -> m.cache?.tooltip
            else -> null
        }
    }

    override fun getAccessibleContext(): javax.accessibility.AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleName() = meter?.let { m ->
                listOfNotNull(
                    m.label?.let { ImuxBundle.message("session.info.meter.context") + " " + it },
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
                        val f = m.context
                        val color = contextLevelColor(agentType, f ?: 0.0)
                        value(m.label ?: return@forEachIndexed, color)
                        val h = scale(4)
                        g2.color = CONTEXT_TRACK
                        g2.fillRoundRect(railX, c - h / 2, railW, h, h, h)
                        if (f != null) paintContextFill(g2, agentType, f, m.sessionHit, railX, c - h / 2, railW, h)
                    }
                    1 -> {
                        val bar = m.cache ?: return@forEachIndexed
                        value(bar.text, cacheLevelColor(bar.level))
                        val h = scale(2)
                        g2.color = CONTEXT_TRACK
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
        sessionHit: com.github.izerui.imux.session.CacheHit? = null,
        used: Long? = null,
        source: WindowSource? = null,
    ): Frame {
        val meter = if (enabled && (estimate != null || context != null || used != null)) {
            SessionMeter(context, estimate?.let { promptCacheBar(it, now) }, sessionHit.takeIf { context != null || used != null }, used, source)
        } else null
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
 * 这一秒要不要读会话文件：文件变了（大小变了、换了文件）就马上读；没变时只在上次读失败、补读的时刻（[retryAt]）到了才读。
 * 补读的等待只拦「没变化的文件反复读」，不拦新写进来的内容——否则新请求写进来了，小表还要等几秒才更新，期间按旧请求倒数。
 */
internal fun shouldRead(size: Long, readSize: Long, pathChanged: Boolean, retryAt: Instant?, now: Instant): Boolean =
    size != readSize || pathChanged || (retryAt != null && !now.isBefore(retryAt))

/**
 * 在图标组的双轨小表里显示上下文占比和缓存剩余时间：会话执行中也一直显示、跟着每次请求更新
 * （执行中缓存不断被刷新，倒计时会一直接近满格，这正是真实情况）；停下后倒数，缓存快到期时在终端顶部倒数，
 * 到点闪一条「按估算已到期，可能已失效」。顶部倒数和到期提示只在停下后出现，执行中不打扰。显示的决定见 [PromptCacheWatchState]。
 *
 * 会话记录有新内容时插件收不到通知（判断轮次开始、结束的 TurnWatcher 也是按秒查文件大小），这里同样每秒看一眼
 * 文件大小，变了才读这个会话的账本（[CacheLedgers]：第一次从头读一遍，之后只读新写进来的部分；缓存估算和上下文占比
 * 都从这里来，不依赖任何插件，和会话信息弹窗一致）；读文件出错时保持上次的样子，5 秒后再试。标签不在屏幕上、开关关着、终端已退出时都不读文件，切回来一秒内补上。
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
    fun running() = file.terminalView.sessionState.value is TerminalViewSessionState.Running
    fun enabled() = !project.isDisposed && ImuxSettings.getInstance().state.promptCacheReminderEnabled && running()
    val state = PromptCacheWatchState()
    fun apply(update: NoticeUpdate) {
        if (update is NoticeUpdate.Change) sink.persistent(update.notice)
    }
    val keepalive = if (file.agentType.supportsCacheKeepalive) com.github.izerui.imux.keepalive.CacheKeepaliveService.getInstance(project) else null
    keys.collectLatest { key ->
        apply(state.reset())
        var readSize = -1L
        var readPath: java.nio.file.Path? = null
        // 上次读失败、文件又没变时，到这个时刻再读一次；null 表示没有要补的重读。
        var retryAt: Instant? = null
        var estimate: PromptCacheEstimate? = null
        var context = ContextReading(null, null, null)
        var readBranch: com.github.izerui.imux.session.PiBranch? = null
        var readEnv: Map<String, String>? = null
        val configs = monitor.windowConfigWatch.Subscription()
        kotlinx.coroutines.currentCoroutineContext()[Job]!!.invokeOnCompletion { configs.close() }
        var catalog = WindowCatalog.current
        var sessionHit: com.github.izerui.imux.session.CacheHit? = null
        while (true) {
            var wait = 1000L
            try {
                val now = Instant.now()
                // 开着会话保温时，mod 报来的最后一次续上时刻让倒计时重新开始（会话记录里没有保温的痕迹）。
                val shown = estimate?.withKeepalive(keepaliveWarmedAt(project, file))
                if (!onScreen()) {
                    state.offscreen(shown, now)
                } else {
                    val enabled = enabled()
                    val pi = file.piCapabilitiesFor(key)
                    val modelEnv = file.modelEnvironmentFor(key)
                    val transcript = monitor.model.sessionOf(key)?.takeIf { it.agentType == file.agentType }?.filePath
                    // 关掉缓存提醒时小表不显示，但 Claude 标签的保温按钮仍要会话档位，照样读。
                    val reading = enabled || (keepalive != null && !project.isDisposed && running())
                    if (reading && transcript != null) {
                        val latest = WindowCatalog.current
                        val (size, changed) = withContext(Dispatchers.IO) {
                            runCatching { java.nio.file.Files.size(transcript) }.getOrDefault(-1L) to configs.changed()
                        }
                        val changedInputs = transcript != readPath || latest !== catalog || changed || pi?.branch != readBranch || modelEnv != readEnv
                        if (shouldRead(size, readSize, changedInputs, retryAt, Instant.now())) {
                            catalog = latest
                            retryAt = null
                            readSize = size
                            readPath = transcript
                            val snapshot = withContext(Dispatchers.IO) {
                                configs.beginRead()
                                try {
                                    CacheLedgers.read(file.agentType, transcript, track = configs::track, branch = pi?.branch, modelEnv = modelEnv)
                                } finally {
                                    configs.endRead()
                                }
                            }
                            if (snapshot == null) {
                                retryAt = Instant.now().plusSeconds(RETRY_SECONDS)
                            } else {
                                state.onEstimate(estimate, snapshot.estimate, Instant.now())
                                estimate = snapshot.estimate
                                context = snapshot.reading
                                readBranch = pi?.branch
                                readEnv = modelEnv
                                sessionHit = snapshot.sessionHit
                                // 保温按钮要用的档位在这里（后台读文件时）记下，按钮在界面线程上直接取。
                                keepalive?.setTier(file.tabId, com.github.izerui.imux.keepalive.keepaliveTierOf(snapshot.estimate), snapshot.estimate?.lastRequest, key)
                            }
                        }
                    }
                    // Pi 的占比来自扩展上报，不在会话文件里，每秒取最新的一次。
                    val displayedContext = context.withReport(pi)
                    val frameAt = Instant.now()
                    val current = estimate?.withKeepalive(keepaliveWarmedAt(project, file))
                    val frame = state.frame(key, current, displayedContext.fraction, frameAt, enabled,
                        running = key in monitor.runningFlow.value, sessionHit = sessionHit, used = displayedContext.used, source = displayedContext.source)
                    meter(frame.meter?.withKeepaliveStatus(keepalive?.let { keepaliveStatusLineOf(it, file.tabId, running(), frameAt) }))
                    apply(frame.notice)
                    frame.flash?.let(sink::flash)
                    // 倒数中对齐到整秒跳动，读数不会忽快忽慢。
                    current?.remaining(frameAt)?.takeIf { it.isPositive }?.let { left ->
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

/** 会话保温续上之后，倒计时从续上的时刻重新开始；续上的时刻早于（或等于）最后一次请求时不改。档位不变。 */
internal fun PromptCacheEstimate.withKeepalive(warmedAt: Instant?): PromptCacheEstimate =
    if (warmedAt != null && warmedAt.isAfter(lastRequest)) copy(lastRequest = warmedAt) else this

/** 这个标签的缓存最后被用到的时刻（含保温请求）；只有支持保温的智能体的标签有。 */
internal fun keepaliveWarmedAt(project: Project, file: AgentTerminalVirtualFile): Instant? =
    if (project.isDisposed || !file.agentType.supportsCacheKeepalive) null
    else com.github.izerui.imux.keepalive.CacheKeepaliveService.getInstance(project).last(file.tabId)

/** 小表缓存那一行的悬停说明后面接上会话保温的状态（保温中、已停止及原因）；没有状态时不变。 */
internal fun SessionMeter.withKeepaliveStatus(status: String?): SessionMeter =
    if (status == null || cache == null) this else copy(cache = cache.copy(tooltip = cache.tooltip + "\n" + status))

private fun keepaliveStatusLineOf(service: com.github.izerui.imux.keepalive.CacheKeepaliveService, tabId: String, running: Boolean, now: Instant): String? =
    com.github.izerui.imux.keepalive.keepaliveStatusLine(service.view(tabId, running, now), ZoneId.systemDefault())
