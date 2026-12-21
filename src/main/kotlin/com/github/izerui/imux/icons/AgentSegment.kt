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
 * 智能体分段切换：等宽显示图标和名字，窄窗口整排收为图标，悬停看名字。审查一次小弹层与先聊再做窗口共用。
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

    /** 焦点框只在用键盘时画，鼠标点选不画。 */
    private val focusRing = KeyboardFocusRing(this)

    init {
        isFocusable = true
        font = JBFont.small().biggerOn(1f)
        toolTipText = label // 启用 Swing 的悬停处理，具体名称由 getToolTipText 按位置提供。
        addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1 || e.isPopupTrigger) return
                focusRing.pointerPressed()
                indexAt(e.x)?.let { select(targets[it]) }
                requestFocusInWindow()
            }
        })
        listOf(KeyEvent.VK_LEFT to -1, KeyEvent.VK_RIGHT to 1).forEach { (key, step) ->
            val id = "imux.agentSegment.move$step"
            getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), id)
            actionMap.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) {
                    focusRing.keyboardUsed()
                    move(step)
                }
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

    private val pad get() = JBUI.scale(3)
    private val gap get() = JBUI.scale(6)

    private fun fullWidth(): Int {
        val metrics = getFontMetrics(font)
        val widest = targets.maxOf { AgentIcons.forAgent(it).iconWidth + gap + metrics.stringWidth(it.displayName) }
        return 2 * pad + targets.size * (widest + 2 * JBUI.scale(8))
    }

    override fun getPreferredSize() = Dimension(maxOf(JBUI.scale(300), fullWidth()), JBUI.scale(34))

    private fun boundary(index: Int) = pad + (width - 2 * pad) * index / targets.size

    private fun indexAt(x: Int): Int? = targets.indices.firstOrNull { x in boundary(it) until boundary(it + 1) }

    override fun getToolTipText(event: MouseEvent): String? =
        if (width < fullWidth()) indexAt(event.x)?.let { targets[it].displayName } else null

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
            g2.color = if (focusRing.shown) JBUI.CurrentTheme.Focus.focusColor() else JBColor.border()
            g2.draw(outer)
            val showNames = width >= fullWidth()
            g2.font = font
            val fm = g2.fontMetrics
            targets.forEachIndexed { i, agent ->
                val x = boundary(i)
                val w = boundary(i + 1) - x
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
                val name = agent.displayName
                val total = icon.iconWidth + if (showNames) gap + fm.stringWidth(name) else 0
                val startX = x + (w - total) / 2
                icon.paintIcon(this, g2, startX, (height - icon.iconHeight) / 2)
                if (!showNames) return@forEachIndexed
                g2.color = if (agent == selected) UIUtil.getLabelForeground() else UIUtil.getLabelInfoForeground()
                g2.drawString(name, startX + icon.iconWidth + gap, (height - fm.height) / 2 + fm.ascent)
            }
        } finally {
            g2.dispose()
        }
    }
}
