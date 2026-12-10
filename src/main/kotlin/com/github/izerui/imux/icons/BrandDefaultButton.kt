package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import javax.swing.Action
import javax.swing.JButton

/**
 * 窗口按钮栏里的按钮：当前是默认按钮（回车触发的主操作）时画成品牌色底，其余照平台原样。
 * 平台默认按钮只有一种蓝，画不出各智能体的品牌色（与新建会话、审查一次的主按钮一致），所以只接管默认按钮的绘制；
 * 点击、回车、焦点、读屏都还是平台按钮自己的。
 */
internal class BrandDefaultButton(action: Action, private val agent: () -> AgentType) : JButton(action) {
    override fun paintComponent(g: Graphics) {
        if (!isDefaultButton || !isEnabled) {
            super.paintComponent(g)
            return
        }
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            // 平台按钮四周留了画焦点圈的边，品牌色底画在边里面
            val m = JBUI.scale(2).toFloat()
            val arc = JBUI.scale(8).toFloat()
            val shape = RoundRectangle2D.Float(m, m, width - 2 * m, height - 2 * m, arc, arc)
            val a = agent()
            g2.color = if (model.isRollover) ColorUtil.brighter(AgentBrand.buttonBackground(a), 1) else AgentBrand.buttonBackground(a)
            g2.fill(shape)
            if (isFocusOwner) {
                g2.color = JBUI.CurrentTheme.Focus.focusColor()
                g2.draw(shape)
            }
            g2.font = font.deriveFont(java.awt.Font.BOLD)
            g2.color = AgentBrand.buttonForeground(a)
            val fm = g2.fontMetrics
            g2.drawString(text, (width - fm.stringWidth(text)) / 2, (height - fm.height) / 2 + fm.ascent)
        } finally {
            g2.dispose()
        }
    }
}
