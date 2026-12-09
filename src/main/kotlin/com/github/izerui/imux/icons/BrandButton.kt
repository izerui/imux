package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.ui.ColorUtil
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.BorderFactory
import javax.swing.SwingConstants

/**
 * 主按钮：品牌色底 + 回车键帽 + 文字；点了等同按回车。新建会话启动器与「审查一次」弹层共用。
 *
 * 平台按钮只有默认蓝与普通两种底色，画不出各智能体的品牌色，所以自己画底；不拿焦点，键盘上由所在弹窗的回车触发。
 * [agent] 与 [text] 可改：审查弹层里换审查者、勾结对时按钮跟着变。
 * [showKey] 为 false 时不画回车键帽：所在界面没有绑定回车（例如叠在终端上的会话轨迹卡片），画了会误导。
 * [compact] 是横幅里用的小号：上下内边距收窄。
 */
internal class BrandButton(
    agent: AgentType,
    text: String,
    showKey: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit,
) : JBPanel<BrandButton>(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), 0)) {
    private var hovered = false
    private val badge = keyBadge("↵", AgentBrand.buttonForeground(agent))
    private val label = JBLabel(text).apply { foreground = AgentBrand.buttonForeground(agent) }

    var agent: AgentType = agent
        set(value) {
            field = value
            val fg = AgentBrand.buttonForeground(value)
            label.foreground = fg
            badge.foreground = fg
            badge.border = keyBadgeBorder(fg)
            repaint()
        }

    var text: String
        get() = label.text
        set(value) {
            label.text = value
            revalidate()
            repaint()
        }

    init {
        isOpaque = false
        border = if (compact) JBUI.Borders.empty(2, 10) else JBUI.Borders.empty(6, 12)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        if (showKey) add(badge)
        add(label)
        addMouseListener(
            object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.button == MouseEvent.BUTTON1) onClick()
                }

                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }
            },
        )
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val base = AgentBrand.buttonBackground(agent)
            // 悬停时朝前景色方向提亮一档：深底按钮变亮、Pi 的浅底按钮变深，两种都看得出来
            g2.color = if (hovered) ColorUtil.mix(base, AgentBrand.buttonForeground(agent), 0.14) else base
            val arc = JBUI.scale(8).toFloat()
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), arc, arc))
        } finally {
            g2.dispose()
        }
        super.paintComponent(g)
    }
}

/** 键帽：小号字加一圈半透明描边，例如回车「↵」、数字编号。 */
internal fun keyBadge(
    text: String,
    color: Color,
): JBLabel =
    JBLabel(text, SwingConstants.CENTER).apply {
        font = JBFont.small()
        foreground = color
        border = keyBadgeBorder(color)
    }

private fun keyBadgeBorder(color: Color) =
    BorderFactory.createCompoundBorder(
        JBUI.Borders.customLine(ColorUtil.withAlpha(color, 0.6), 1),
        JBUI.Borders.empty(0, 5),
    )

