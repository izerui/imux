package com.github.izerui.imux.terminal

import com.github.izerui.imux.icons.NoticeTone
import java.util.EnumMap
import javax.swing.Icon

/** 顶部提示条的来源。每个来源同一时刻最多一条，同等严重程度时按这里的顺序排。 */
enum class NoticeSource { PHONE, DELIVERY, PAIR, TRAIL, TALK, PROGRESS, CACHE, VOICE, SPEECH, INJECTION }


/** 提示条上的链接；[run] 收到被点的链接，需要弹菜单时可以挂在它下面。 */
class NoticeAction(
    val text: String,
    val run: (anchor: javax.swing.JComponent) -> Unit,
)

/** null percent means the task is running without an estimate yet. */
data class NoticeProgress(val percent: Int?)

/**
 * 一条提示。[key] 标识它对应的状态：用户按 × 收起的是这个 key，
 * 状态一变（例如第二次断线）key 不同，就会重新出来。
 */
data class Notice(
    val key: String,
    val tone: NoticeTone,
    val text: String,
    val icon: Icon? = null,
    val actions: List<NoticeAction> = emptyList(),
    val closable: Boolean = true,
    val progress: NoticeProgress? = null,
    /** 底部倒数线剩余的比例（1 满格 → 0 走完）；null 表示不画。一次性提示的倒数线由提示层自己算，不用这一项。 */
    val countdown: Float? = null,
    /** 一行放不下时从**前面**省略、保住末尾（例如听写时最新说的话）；默认从后面省略。 */
    val keepEnd: Boolean = false,
    /**
     * 按 × 时除了收起这条提示还要做的事（例如关闭听写）；null 表示只收起。
     * 只在 [closable] 为 true 时有 ×。
     */
    val onClose: (() -> Unit)? = null,
)

/**
 * 一行放不下时从前面省略：保留能放下的最长末尾，前面补「…」。[fits] 判断一段文字能否放进当前宽度。
 * 整段放得下就原样返回。
 */
internal fun fitTail(
    text: String,
    fits: (String) -> Boolean,
): String {
    if (fits(text)) return text
    var low = 0
    var high = text.length
    while (low < high) {
        val mid = (low + high + 1) / 2
        if (fits(ELLIPSIS + text.takeLast(mid))) low = mid else high = mid - 1
    }
    return ELLIPSIS + text.takeLast(low)
}

private const val ELLIPSIS = "…"

/** 某个来源往顶部发提示的入口。只在 EDT 上调用。 */
interface NoticeSink {
    /** 由状态推出来的常驻提示，状态不变就一直在；传 null 表示没有。 */
    fun persistent(notice: Notice?)

    /** 一次性的结果提示：显示满 8 秒后收起，只在看得见时倒数；只有带链接的那条在鼠标停在它上面时暂停，方便去点。 */
    fun flash(notice: Notice)
}

/** 正在显示的一条。[id] 变了说明是另一条提示，界面要换一行而不是只改字。 */
data class ShownNotice(
    val source: NoticeSource,
    val id: String,
    val notice: Notice,
    val flash: Boolean,
    val remainingFraction: Float,
)

/**
 * 顶部提示条的叠放规则，与界面无关：
 * 常驻提示优先于同来源的一次性提示；被收起的常驻提示在状态变化前不再出现；
 * 一次性提示只在显示时倒数，[tick] 由界面按真实流逝时间推进。
 */
class NoticeStack(private val ttlMillis: Long = DEFAULT_TTL_MILLIS) {
    private class Flash(val id: Long, val notice: Notice, var remaining: Long)

    private val persistent = EnumMap<NoticeSource, Notice>(NoticeSource::class.java)
    private val flashes = EnumMap<NoticeSource, Flash>(NoticeSource::class.java)
    private var dismissed: MutableMap<NoticeSource, String> = EnumMap(NoticeSource::class.java)
    private var sequence = 0L

    /**
     * 收起记录改放在 [store] 里（会话上的那份）：拖动、移动标签会重建编辑器和提示条，
     * 记录只在提示条里的话，用户收起的提示会重新出现。本条已有的记录并入 [store]。
     */
    fun useDismissalStore(store: MutableMap<NoticeSource, String>) {
        dismissed.forEach { (source, key) -> store.putIfAbsent(source, key) }
        dismissed = store
    }

    fun setPersistent(
        source: NoticeSource,
        notice: Notice?,
    ) {
        val previous = persistent[source]
        if (notice == null) {
            persistent.remove(source)
            // 状态离开了：下一次同样的问题（例如重试后又是同一个错误）要重新提示
            dismissed.remove(source)
            return
        }
        persistent[source] = notice
        // 进入新状态：同来源旧的结果提示已经过时
        if (previous?.key != notice.key) flashes.remove(source)
    }

    fun flash(
        source: NoticeSource,
        notice: Notice,
    ) {
        // 不动关闭记录：一次性提示不代表同来源的常驻问题已解决，用户收起的问题不能因此重新冒出来
        flashes[source] = Flash(++sequence, notice, ttlMillis)
    }

    /** 用户按了 ×。 */
    fun dismiss(source: NoticeSource) {
        val shown = shown(source) ?: return
        if (shown.flash) flashes.remove(source) else dismissed[source] = shown.notice.key
    }

    fun visible(): List<ShownNotice> =
        NoticeSource.entries
            .mapNotNull(::shown)
            .sortedWith(compareByDescending<ShownNotice> { it.notice.tone.rank }.thenBy { it.source.ordinal })

    /**
     * 正在显示的一次性提示倒数 [elapsedMillis]；有提示到期收起时返回 true。
     * [held] 是鼠标正停着、要等用户去点链接的那一条，它这一轮不倒数；其它照常倒数。
     */
    fun tick(elapsedMillis: Long, held: NoticeSource? = null): Boolean {
        var expired = false
        for (shown in visible()) {
            if (!shown.flash || shown.source == held) continue
            val flash = flashes[shown.source] ?: continue
            flash.remaining -= elapsedMillis
            if (flash.remaining <= 0) {
                flashes.remove(shown.source)
                expired = true
            }
        }
        return expired
    }

    fun hasCountdown(): Boolean = visible().any { it.flash }

    private fun shown(source: NoticeSource): ShownNotice? {
        val notice = persistent[source]
        if (notice != null && dismissed[source] != notice.key) {
            return ShownNotice(source, notice.key, notice, flash = false, remainingFraction = 1f)
        }
        // 没有常驻提示，或常驻提示已被收起：一次性提示照常显示
        val flash = flashes[source] ?: return null
        return ShownNotice(source, "flash:${flash.id}", flash.notice, flash = true, remainingFraction = flash.remaining.toFloat() / ttlMillis)
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 3_000L
    }
}

/**
 * 浮动图标组里一个按钮此刻的样子。
 *
 * [label] 不为空表示这个功能开着或有事：按钮显示「图标＋短字」并按 [tone] 着色（结对显示伙伴名、手机显示机器人名、
 * 出问题显示黄色）。宽度不够时先收字只留着色的图标，见 [com.github.izerui.imux.terminal.stripFit]。
 * 悬停时显示 [title] 与 [description]。
 */
data class ToolState(
    val icon: Icon,
    val title: String,
    val description: String,
    val label: String? = null,
    val tone: NoticeTone? = null,
    val selected: Boolean = false,
    val enabled: Boolean = true,
)

/** 浮动图标组里的一个功能。只在 EDT 上调用；[state] 要很快，图标组刷新时会逐个询问。 */
interface SessionTool {
    fun state(): ToolState

    /** 点了按钮；[anchor] 是按钮本身，弹菜单时挂在它下面。 */
    fun perform(anchor: javax.swing.JComponent)
}

/**
 * 常用的按钮在终端正文里另放一个大号副本（[HoverShortcutButton]），鼠标在终端里时显示，点它与点图标组里的按钮相同。
 * 默认在底部正中，用户可以拖到别处；位置由功能自己保存（所有终端共用一份）。
 * 一个标签只放一个，取图标组里最前面声明了它的那个。
 */
interface HoverShortcut {
    /** 大按钮要不要显示（例如设置里关掉了）；false 时鼠标进终端也不出来。 */
    fun shortcutEnabled(): Boolean

    /** 鼠标不在终端里也一直显示（例如正在录音，要让人随时点得到「停止」）。 */
    fun shortcutPinned(): Boolean

    /** 用户拖到的位置；null 是默认位置。 */
    fun shortcutPosition(): ShortcutPosition?

    /** 用户拖完松手（[position]）或选了恢复默认位置（null）。 */
    fun moveShortcut(position: ShortcutPosition?)
}

/**
 * 大按钮的位置：按钮中心在可放区域里的横、纵比例（0～1）。存比例不存像素：终端变大变小、分屏、换显示器后仍在大致同一处，
 * 不会跑到看不见的地方。
 */
data class ShortcutPosition(val x: Double, val y: Double)

/** 功能可以让自己在图标组里完全不占位（例如总开关关闭），而不是只显示一个禁用图标。 */
interface ToolVisibility {
    fun visible(): Boolean
}
