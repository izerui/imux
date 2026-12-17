package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.icons.AllIcons
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.RowIcon
import com.intellij.util.IconUtil
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/**
 * 转一圈分几帧。
 *
 * 帧太少会看出是在跳格而不是在转，而转得越慢每帧停留越久，跳格也越明显——
 * 24 帧每帧只跨 15°，慢到 2 秒一圈也还是连续的。
 */
private const val SPIN_FRAMES = 24

/** 每帧停留毫秒。24 帧 × 85ms ≈ 2 秒一圈，比平台自带的转菊花慢一半，不抢注意力。 */
private const val SPIN_FRAME_MS = 85

/**
 * 编辑器标签通过 [javax.swing.CellRendererPane] 绘制图标，但其 owner 没有设置
 * [AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED]。默认实现因此不会安排下一帧重绘；
 * 标签创建和标题变化带来的偶发重绘会让动画短暂移动，随后便停住。
 *
 * 这个动画只用于编辑器标签，直接返回 renderer owner，让平台自带的帧调度器重绘它。
 */
internal class EditorTabAnimatedIcon(
    delay: Int,
    vararg frames: Icon,
) : AnimatedIcon(delay, *frames) {
    public override fun getRendererOwner(component: Component?): Component? = component
}

/**
 * `AllIcons` 没有 OpenAI / Claude / pi 的品牌标志，无法用语义匹配的平台图标替代；
 * 资源仍交给 [IconLoader] 选择主题与 HiDPI 变体。
 *
 * 忙碌是让品牌图标**自己**转起来，而不是换成平台的转菊花——换掉的话标签页一忙起来
 * 就只剩一个菊花，既认不出是哪个 agent 的会话，也认不出它和旁边普通编辑器标签的区别。
 * 未读则在品牌图标与标题之间另加一格，见 [forTab]。
 */
internal object AgentIcons {
    private val claude = IconLoader.getIcon("/icons/claude.png", javaClass)
    private val codex = IconLoader.getIcon("/icons/codex.png", javaClass)
    private val pi = IconLoader.getIcon("/icons/pi.png", javaClass)
    // 取自 freehand 随包的 favicon.svg（MIT，见 THIRD_PARTY_NOTICES.md），矢量图，明暗主题共用
    private val freehand = IconLoader.getIcon("/icons/freehand.svg", javaClass)

    /** 会话连着手机。见 [forTab]。 */
    val phone: Icon = IconLoader.getIcon("/icons/phone.svg", javaClass)

    /** 结对编程、审查一次、先聊再做：都以终端框为母题，分别加第二个终端、放大镜、问号。 */
    val pair: Icon = IconLoader.getIcon("/icons/pair.svg", javaClass)
    val review: Icon = IconLoader.getIcon("/icons/review.svg", javaClass)
    val talk: Icon = IconLoader.getIcon("/icons/talk.svg", javaClass)

    /** 会话轨迹：终端框里一条时间线。 */
    val trail: Icon = IconLoader.getIcon("/icons/trail.svg", javaClass)

    /**
     * 朗读：喇叭。AllIcons（262）里没有扬声器或音量图标（只有麦克风、摄像头和播放控制），
     * 播放三角会被误认成「运行」，所以自绘，线宽与配色沿用本目录其它图标。
     */
    val speaker: Icon = IconLoader.getIcon("/icons/speaker.svg", javaClass)

    /**
     * 开着时的样子：同一个图标整个染成红色（录音、出声中）。麦克风与喇叭都用这一种表示，
     * 两个同时开着也各自认得出来；不用停止方块，否则两者长得一样。
     * 用平台的 [IconUtil.colorize] 上色，红色随明暗主题切换，不另画 SVG。
     */
    val micActive: Icon by lazy { IconUtil.colorize(AllIcons.CodeWithMe.CwmMicOn, ACTIVE_RED) }
    val speakerActive: Icon by lazy { IconUtil.colorize(speaker, ACTIVE_RED) }

    /**
     * 正在出声：红色喇叭的声波一格一格跳（无波 → 一道 → 两道）。开着但没出声时用静止的 [speakerActive]，
     * 一眼分清「开着在等」和「正在念」。三帧同为 16×16，满足 [AnimatedIcon] 各帧同尺寸的要求。
     */
    val speakerSpeaking: Icon by lazy {
        AnimatedIcon(
            SPEAK_FRAME_MS,
            IconUtil.colorize(IconLoader.getIcon("/icons/speaker_wave0.svg", javaClass), ACTIVE_RED),
            IconUtil.colorize(IconLoader.getIcon("/icons/speaker_wave1.svg", javaClass), ACTIVE_RED),
            speakerActive,
        )
    }

    /**
     * 右上角图标组的统一颜色语言：图标本身按状态上色，与按钮底色同源——
     * 绿 = 开着，蓝 = 进行中，黄 = 有问题；红只留给正在录音、出声的麦克风与喇叭。
     * 同一个图标、同一种颜色只建一次：图标组每次刷新都会来取，每次新建会让悬停、动画抖动。
     */
    fun tinted(
        base: Icon,
        tone: NoticeTone,
    ): Icon = tintedCache.computeIfAbsent(base to tone) { (icon, t) -> IconUtil.colorize(icon, toneColor(t)) }

    private val tintedCache = ConcurrentHashMap<Pair<Icon, NoticeTone>, Icon>()

    /**
     * 进行中不再换成通用的转圈，而是让各自的图标动起来（蓝色），几个功能同时在忙也认得出是谁：
     * 结对审查中伙伴的终端一闪一现，轨迹生成中时间线上的点依次亮起，手机连接中信号一格一格跳。
     */
    val pairBusy: Icon by lazy { busy("pair_busy0", "pair_busy1") }
    val trailBusy: Icon by lazy { busy("trail_busy0", "trail_busy1", "trail_busy2") }
    val phoneBusy: Icon by lazy { busy("phone_busy0", "phone_busy1", "phone_busy2") }

    private fun busy(vararg frames: String): Icon =
        AnimatedIcon(
            BUSY_FRAME_MS,
            *frames.map { IconUtil.colorize(IconLoader.getIcon("/icons/$it.svg", javaClass), toneColor(NoticeTone.INFO)) }
                .toTypedArray(),
        )

    // 动画帧只建一次：标签页会反复来取图标，每次新建不只是浪费，
    // 还会让动画每次都从第一帧重来，看着像卡住。
    private val claudeBusy by lazy { spinning(claude) }
    private val codexBusy by lazy { spinning(codex) }
    private val piBusy by lazy { spinning(pi) }
    private val freehandBusy by lazy { spinning(freehand) }

    // 四种组合各缓存一份，理由同上：动画那一格必须是同一个实例。
    private val tabIcons = ConcurrentHashMap<TabIconKey, Icon>()

    private data class TabIconKey(
        val agentType: AgentType,
        val running: Boolean,
        val unread: Boolean,
        val phoneConnected: Boolean,
    )

    fun forAgent(agentType: AgentType): Icon =
        when (agentType) {
            AgentType.CLAUDE -> claude
            AgentType.CODEX -> codex
            AgentType.PI -> pi
            AgentType.FREEHAND -> freehand
        }

    /** 品牌图标原地转圈，表示这个会话正在跑。 */
    fun busy(agentType: AgentType): Icon =
        when (agentType) {
            AgentType.CLAUDE -> claudeBusy
            AgentType.CODEX -> codexBusy
            AgentType.PI -> piBusy
            AgentType.FREEHAND -> freehandBusy
        }

    /**
     * 标签页图标：未读标记在最左边，品牌图标跟在它和标题之间。
     *
     * 标记放最左而不是夹在品牌图标与标题中间——一排标签扫过去时，所有未读标记对齐在
     * 各自标签的同一侧，一眼就数得出哪几个有新结果；夹在中间则被品牌图标顶得参差。
     *
     * 未读用的就是会话列表里那一个 [AllIcons.General.Modified]，同一个常量，
     * 样式自然一致——标题前放个字符做不到这点，字符颜色只能跟着标题走。
     *
     * 没有未读时不留空位，图标就是品牌图标本身。代价是标记出现与消失时后面整块会横移一格；
     * 留空位能免掉这一下，但换来每个标签常年空着半截，权衡后选了前者。
     *
     * 连着手机时在品牌图标之后再加一格手机标记，图标由会话装饰扩展提供的状态决定，
     * 见 `SessionDecorations`。
     */
    fun forTab(
        agentType: AgentType,
        running: Boolean,
        unread: Boolean,
        phoneConnected: Boolean = false,
    ): Icon =
        tabIcons.getOrPut(TabIconKey(agentType, running, unread, phoneConnected)) {
            val brand = if (running) busy(agentType) else forAgent(agentType)
            val parts = listOfNotNull(AllIcons.General.Modified.takeIf { unread }, brand, phone.takeIf { phoneConnected })
            if (parts.size == 1) {
                brand
            } else {
                RowIcon(parts.size).apply { parts.forEachIndexed { index, icon -> setIcon(icon, index) } }
            }
        }

    /**
     * 匀速转一整圈，亮度与尺寸都不动。
     *
     * Claude 是圆形底板与星芒、Codex 是环，绕中心转时外轮廓稳定。pi 是直角阶梯，
     * 转起来会有方形特有的歪斜感，但仍是同一套动效，好过一忙起来就认不出是哪个 agent。
     * 首帧是 0°，即原图本身，所以刚变忙碌时不会跳一下。
     *
     * 图案必须落在声明区域的内切圆里，否则转到 45° 会削角——pi 的图标为此特意
     * 画得比另外两个小一圈，见 IconResourceTest「Pi 图标留出旋转所需的余量」。
     */
    private fun spinning(base: Icon): Icon =
        EditorTabAnimatedIcon(
            SPIN_FRAME_MS,
            *Array<Icon>(SPIN_FRAMES) { frame ->
                if (frame == 0) base else RotatedIcon(base, 2 * Math.PI * frame / SPIN_FRAMES)
            },
        )

    /**
     * 绕中心旋转绘制，对外仍报原来的尺寸。
     *
     * 尺寸必须保持不变：一是 [AnimatedIcon] 要求各帧同尺寸，二是尺寸一变标签里的
     * 标题就会跟着横移。图案本身在内切圆范围内，转到任何角度都不会被声明区域裁掉。
     */
    private class RotatedIcon(
        private val base: Icon,
        private val radians: Double,
    ) : Icon {
        override fun paintIcon(
            c: Component?,
            g: Graphics,
            x: Int,
            y: Int,
        ) {
            val g2 = g.create() as Graphics2D
            try {
                // 旋转会让像素落在半像素上，不开插值的话边缘是硬切的锯齿。
                g2.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR,
                )
                g2.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON,
                )
                g2.rotate(radians, x + base.iconWidth / 2.0, y + base.iconHeight / 2.0)
                base.paintIcon(c, g2, x, y)
            } finally {
                g2.dispose()
            }
        }

        override fun getIconWidth(): Int = base.iconWidth

        override fun getIconHeight(): Int = base.iconHeight
    }
}

/** 开着时的红色：新 UI 的错误红，浅色 / 深色主题各一份。 */
private val ACTIVE_RED = JBColor(0xDB3B4B, 0xDB5C5C)

/** 声波跳动一帧的时长：约每秒三格，像说话的节奏，不晃眼。 */
private const val SPEAK_FRAME_MS = 320

/** 进行中动画一帧的时长：与朗读声波同一节奏。 */
private const val BUSY_FRAME_MS = 320

/** 新 UI 的绿、蓝、黄，浅色 / 深色主题各一份；与按钮底色（Banner 配色）同一色系。 */
private fun toneColor(tone: NoticeTone): JBColor =
    when (tone) {
        NoticeTone.SUCCESS -> JBColor(0x208A3C, 0x57965C)
        NoticeTone.INFO -> JBColor(0x3574F0, 0x548AF7)
        NoticeTone.WARNING -> JBColor(0xC27D04, 0xD6AE58)
        NoticeTone.LIVE -> ACTIVE_RED
    }
