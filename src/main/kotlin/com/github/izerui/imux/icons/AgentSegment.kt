package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.event.FocusListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.KeyStroke

/**
 * 智能体分段切换：一排等宽的「图标 + 名字」，选中的铺品牌色淡底并描边。审查一次小弹层与先聊再做窗口共用。
 *
 * 平台没有可单独使用的分段控件（UI DSL 的 segmentedButton 只能放在 DSL 面板里），所以自己画；
 * 整排是一个可获得焦点的组件：左右键切换（停在两端）、点击切换，读屏念「[label]: Codex」。
 * 选中变化时调 [onSelect]；外部用 [select] 改选中时同样会调。
 */
class AgentSegment(
    private val targets: List<AgentType>,
    initial: AgentType,
    private val label: String,
    private val onSelect: (AgentType) -> Unit,
) : JComponent() {
    var selected: AgentType = initial.takeIf { it in targets } ?: targets.first()
        private set

    init {
        isFocusable = true
        preferredSize = Dimension(JBUI.scale(300), JBUI.scale(34))
        font = JBFont.small().biggerOn(1f)
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
                indexAt(e.x)?.let { select(targets[it]) }
                requestFocusInWindow()
            }
        })
        addFocusListener(object : FocusListener {
            override fun focusGained(e: FocusEvent) = repaint()
            override fun focusLost(e: FocusEvent) = repaint()
        })
        listOf(KeyEvent.VK_LEFT to -1, KeyEvent.VK_RIGHT to 1).forEach { (key, step) ->
            val id = "imux.agentSegment.move$step"
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = move(step)
            })
        }
        refreshAccessibleName()
    }

    fun select(agent: AgentType) {
        if (agent !in targets || agent == selected) return
        selected = agent
        repaint()
        refreshAccessibleName()
        onSelect(agent)
    }

    fun move(step: Int) {
        select(targets[(targets.indexOf(selected) + step).coerceIn(0, targets.lastIndex)])
    }

    private fun cellWidth() = (width - JBUI.scale(6)) / targets.size

    private fun indexAt(x: Int): Int? =
        ((x - JBUI.scale(3)) / cellWidth().coerceAtLeast(1)).takeIf { it in targets.indices }

    private fun refreshAccessibleName() {
        getAccessibleContext().accessibleName = "$label: ${selected.displayName}"
    }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext = object : AccessibleJComponent() {
                override fun getAccessibleRole() = AccessibleRole.COMBO_BOX
            }
        }
        return accessibleContext
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val arc = JBUI.scale(8).toFloat()
            val outer = RoundRectangle2D.Float(0.5f, 0.5f, width - 1f, height - 1f, arc, arc)
            g2.color = UIUtil.getTextFieldBackground()
            g2.fill(outer)
            g2.color = if (isFocusOwner) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
            g2.draw(outer)
            val pad = JBUI.scale(3)
            val w = cellWidth()
            g2.font = font
            val fm = g2.fontMetrics
            targets.forEachIndexed { i, agent ->
                val x = pad + i * w
                if (agent == selected) {
                    val accent = AgentBrand.accent(agent)
                    val cell = RoundRectangle2D.Float(
                        x.toFloat(),
                        pad.toFloat(),
                        w.toFloat(),
                        (height - 2 * pad).toFloat(),
                        arc - 2,
                        arc - 2
                    )
                    g2.color = ColorUtil.withAlpha(accent, 0.22)
                    g2.fill(cell)
                    g2.color = ColorUtil.withAlpha(accent, 0.7)
                    g2.draw(cell)
                }
                val icon = AgentIcons.forAgent(agent)
                val gap = JBUI.scale(6)
                val name = agent.displayName
                val total = icon.iconWidth + gap + fm.stringWidth(name)
                val startX = x + maxOf(0, (w - total) / 2)
                icon.paintIcon(this, g2, startX, (height - icon.iconHeight) / 2)
                g2.color = if (agent == selected) UIUtil.getLabelForeground() else UIUtil.getLabelInfoForeground()
                g2.drawString(name, startX + icon.iconWidth + gap, (height - fm.height) / 2 + fm.ascent)
            }
        } finally {
            g2.dispose()
        }
    }
}
