package com.github.izerui.imux.terminal

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.JProgressBar
import javax.swing.Timer

private const val LINE_ANIMATION_MILLIS = 600L
private const val LINE_FRAME_MILLIS = 16

/** 进度线从 [from] 过渡到 [to] 时第 [elapsedMillis] 毫秒所在的位置：先快后慢（ease-out cubic），超出两端时夹住。 */
internal fun progressLineFraction(from: Double, to: Double, elapsedMillis: Long, durationMillis: Long = LINE_ANIMATION_MILLIS): Double {
    val t = (elapsedMillis.toDouble() / durationMillis).coerceIn(0.0, 1.0)
    val eased = 1 - (1 - t) * (1 - t) * (1 - t)
    return from + (to - from) * eased
}

/** 进度提示条的外壳：底色、边框、图标都交给里面那条平台通知条（与「已连接手机」同一种绿色提示条），
 * 这里只在最上层、底部画一条进度细线，颜色与手机提示条的倒数线相同。
 * The native progress painter does not support a content-bearing banner with this layout.
 * 未知进度不画线，活动状态由提示条自己的转圈图标表示。
 *
 * 新上报的百分比变大时，细线在约 600 ms 内从旧位置滑到新位置，避免「5% 一下跳到 80%」的突兀感；
 * 变小（新一轮）或组件不在屏幕上时直接到位。
 * 动画用 Swing Timer 而不是平台的 `JBAnimator`：后者在 262 上标着 `@ApiStatus.Experimental`，
 * 直接引用会被插件验证器报出。计时器只在动画期间运行，走完或组件移出界面（removeNotify）即停。
 */
internal fun sessionProgressBar(): JProgressBar = object : JProgressBar(0, 100) {
    private var shown: Double? = null
    private var animation: Timer? = null

    init {
        addChangeListener { retarget() }
    }

    private fun retarget() {
        val target = percentComplete
        val from = shown
        animation?.stop()
        animation = null
        if (from == null || isIndeterminate || !isShowing || target <= from) {
            shown = target
            repaint()
            return
        }
        val startedAt = System.currentTimeMillis()
        animation = Timer(LINE_FRAME_MILLIS) { event ->
            val elapsed = System.currentTimeMillis() - startedAt
            shown = progressLineFraction(from, target, elapsed)
            repaint()
            if (elapsed >= LINE_ANIMATION_MILLIS) (event.source as Timer).stop()
        }.apply { start() }
    }

    override fun removeNotify() {
        animation?.stop()
        animation = null
        shown = percentComplete
        super.removeNotify()
    }

    override fun getPreferredSize(): Dimension = layout?.preferredLayoutSize(this) ?: super.getPreferredSize()

    override fun paintComponent(g: Graphics) = Unit

    override fun paintChildren(g: Graphics) {
        super.paintChildren(g)
        if (isIndeterminate) return
        val thickness = JBUI.scale(2).coerceAtMost(height)
        g.color = BannerColors.ONLINE
        g.fillRect(0, height - thickness, (width * (shown ?: percentComplete)).toInt(), thickness)
    }
}.apply {
    layout = BorderLayout()
    border = JBUI.Borders.empty()
    isOpaque = false
}
