package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * 小对话框的品牌头部：左侧斜切品牌色条，上面骑一个智能体图标块，右边是标题和一行副标题。
 * 与会话信息、会话轨迹同一套做法；平台没有现成的「斜切色带头部」，所以自己画。
 * 放在 `DialogStyle.COMPACT` 的对话框顶部，色条才能贴着窗口左上角。
 */
internal class BrandDialogHeader(private val agent: AgentType, title: String, subtitle: String) :
    JPanel(BorderLayout(JBUI.scale(12), 0)) {
    val titleLabel = JBLabel(title).apply { font = JBFont.label().biggerOn(1f).asBold() }

    // 副标题很长时省略显示，悬停看全文
    val subtitleLabel = JBLabel(subtitle).apply {
        foreground = UIUtil.getContextHelpForeground()
        toolTipText = subtitle
    }

    init {
        border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(14, 14, 14, 16))
        add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                // 标题从色带右边开始：图标块宽 36，后面空出到色带右缘再留一点
                border = JBUI.Borders.emptyRight(BAND - 14 - 36 + 14)
                add(AgentTile(AgentIcons.forAgent(agent)), BorderLayout.CENTER)
            },
            BorderLayout.WEST,
        )
        add(
            JPanel(VerticalLayout(JBUI.scale(3))).apply {
                isOpaque = false
                add(titleLabel)
                add(subtitleLabel)
            },
            BorderLayout.CENTER,
        )
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val band = JBUI.scale(BAND)
            val (from, to) = AgentBrand.gradient(agent)
            g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
            g2.fill(Polygon(intArrayOf(0, band, (band * 0.7).toInt(), 0), intArrayOf(0, 0, height, height), 4))
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val BAND = 78
    }
}

/** 骑在色带上的图标块：面板底色的圆角方块，中间是放大的智能体图标。 */
private class AgentTile(icon: Icon) : JComponent() {
    private val scaled = IconUtil.scale(icon, null, 22f / 16f)

    init {
        preferredSize = JBUI.size(36, 36)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(9)
            g2.color = UIUtil.getPanelBackground()
            g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g2.color = JBColor.border()
            g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g2.dispose()
        }
        scaled.paintIcon(this, g, (width - scaled.iconWidth) / 2, (height - scaled.iconHeight) / 2)
    }
}
