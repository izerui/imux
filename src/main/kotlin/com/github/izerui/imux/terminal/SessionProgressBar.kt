package com.github.izerui.imux.terminal

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.JProgressBar

/** 进度提示条的外壳：底色、边框、图标都交给里面那条平台通知条（与「已连接手机」同一种绿色提示条），
 * 这里只在最上层、底部画一条进度细线，颜色与手机提示条的倒数线相同。
 * The native progress painter does not support a content-bearing banner with this layout.
 * 未知进度不画线，活动状态由提示条自己的转圈图标表示。
 */
internal fun sessionProgressBar(): JProgressBar = object : JProgressBar(0, 100) {
    override fun getPreferredSize(): Dimension = layout?.preferredLayoutSize(this) ?: super.getPreferredSize()

    override fun paintComponent(g: Graphics) = Unit

    override fun paintChildren(g: Graphics) {
        super.paintChildren(g)
        if (isIndeterminate) return
        val thickness = JBUI.scale(2).coerceAtMost(height)
        g.color = BannerColors.ONLINE
        g.fillRect(0, height - thickness, (width * percentComplete).toInt(), thickness)
    }
}.apply {
    layout = BorderLayout()
    border = JBUI.Borders.empty()
    isOpaque = false
}
