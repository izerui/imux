package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.icons.AgentBrand
import com.github.izerui.imux.icons.AgentIcons
import com.github.izerui.imux.icons.AgentSegment
import com.github.izerui.imux.icons.BrandButton
import com.github.izerui.imux.model.AgentType
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke

/** 审查弹层确认后交给协调器的内容。 */
internal data class ReviewOnceRequest(val reviewer: AgentType, val instruction: String?, val keepPairing: Boolean)

private const val START_REVIEW = "imux.reviewOnce.start"

/**
 * 结对按钮下拉里「审查一次」打开的小弹层（用户在三个设计方向里选的「锚定小弹层」）：
 *
 * - 头部：左侧审查者品牌色的斜切色带，上面骑着审查者图标；右边「X 审查一次」和一句意见去向。
 * - 审查者：一排分段切换，只启用一个智能体时不显示（和原来的对话框一致）。
 * - 一行审查要求，可留空；回车即开始。
 * - 「同时开启结对编程」加一行说明；每次打开默认不勾，不记忆。
 * - 底部「Esc 关闭」与审查者品牌色的主按钮，勾了结对时按钮写「开始审查并结对」。
 *
 * 回车在弹层里任何位置都等于点主按钮；Esc、点外面由平台弹窗关闭。
 */
internal class ReviewOncePanel(
    private val targets: List<AgentType>,
    private val author: AgentType,
    initial: AgentType,
    private val onStart: (ReviewOnceRequest) -> Unit,
) : JPanel(BorderLayout()) {
    var reviewer: AgentType = initial.takeIf { it in targets } ?: targets.first()
        private set

    internal val instructionField = JBTextField().apply {
        emptyText.text = msg("action.peer.once.popup.instruction")
        accessibleContext.accessibleName = msg("action.peer.once.popup.instruction")
        addActionListener { start() }
    }
    internal val keepPairingBox = JBCheckBox(msg("action.peer.once.popup.keepPairing")).apply {
        isOpaque = false
        addActionListener { refreshButton() }
    }

    /** 只启用一个智能体时为 null：没得选就不占地方。 */
    internal val segment: AgentSegment? =
        if (targets.size > 1) AgentSegment(targets, reviewer, msg("action.peer.once.popup.agent")) { select(it) } else null
    internal val startButton = BrandButton(reviewer, msg("action.peer.once.popup.start")) { start() }
    private val header = Header()

    init {
        border = JBUI.Borders.empty()
        add(header, BorderLayout.NORTH)
        add(JPanel(VerticalLayout(JBUI.scale(10))).apply {
            isOpaque = false
            border = JBUI.Borders.empty(12, 14, 8, 14)
            segment?.let(::add)
            add(instructionField)
            add(JPanel(VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false
                add(keepPairingBox)
                add(JBLabel(msg("action.peer.once.popup.keepPairing.comment")).apply {
                    font = JBFont.small()
                    foreground = UIUtil.getContextHelpForeground()
                    // 和勾选框的文字对齐
                    border = JBUI.Borders.emptyLeft(UIUtil.getCheckBoxTextHorizontalOffset(keepPairingBox))
                })
            })
        }, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(JBColor.border()), JBUI.Borders.empty(10, 14, 12, 14))
            add(JBLabel(msg("action.peer.once.popup.escHint")).apply {
                font = JBFont.small()
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.WEST)
            add(startButton, BorderLayout.EAST)
        }, BorderLayout.SOUTH)
        // 回车：输入框自己接（见上面的 actionListener）；焦点在分段切换、勾选框上时由这里接。
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), START_REVIEW)
        actionMap.put(START_REVIEW, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = start()
        })
    }

    /**
     * 宽度至少 372；审查者切换、勾选框说明、底部按钮放不下时才加宽。头部副标题不参与：放不下就省略、悬停看全文。
     */
    override fun getPreferredSize(): Dimension {
        val inner = maxOf(
            segment?.preferredSize?.width ?: 0,
            keepPairingBox.preferredSize.width,
            UIUtil.getCheckBoxTextHorizontalOffset(keepPairingBox) +
                JBLabel(msg("action.peer.once.popup.keepPairing.comment")).apply { font = JBFont.small() }.preferredSize.width,
        ) + JBUI.scale(28)
        val footer = startButton.preferredSize.width + JBUI.scale(28 + 24) +
            JBLabel(msg("action.peer.once.popup.escHint")).apply { font = JBFont.small() }.preferredSize.width
        return Dimension(maxOf(JBUI.scale(372), inner, footer), super.getPreferredSize().height)
    }

    internal fun select(agent: AgentType) {
        if (agent !in targets || agent == reviewer) return
        reviewer = agent
        startButton.agent = agent
        header.refresh()
        segment?.select(agent)
    }

    internal fun start() {
        onStart(ReviewOnceRequest(reviewer, instructionField.text.trim().takeIf { it.isNotEmpty() }, keepPairingBox.isSelected))
    }

    private fun refreshButton() {
        startButton.text = msg(if (keepPairingBox.isSelected) "action.peer.once.popup.startPairing" else "action.peer.once.popup.start")
    }

    /** 头部：斜切色带 + 骑在上面的审查者图标块，右边标题和意见去向。 */
    private inner class Header : JPanel(BorderLayout(JBUI.scale(14), 0)) {
        private val tile = Tile()
        private val title = JBLabel().apply { font = JBFont.label().biggerOn(1f).asBold() }
        private val subtitle = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }

        init {
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(JBColor.border()), JBUI.Borders.empty(14))
            add(JPanel(BorderLayout()).apply {
                isOpaque = false
                // 文字从色带右边开始：图标块宽 36，后面留到色带右缘
                border = JBUI.Borders.emptyRight(14)
                add(tile, BorderLayout.CENTER)
            }, BorderLayout.WEST)
            add(JPanel(VerticalLayout(JBUI.scale(4))).apply {
                isOpaque = false
                add(title)
                add(subtitle)
            }, BorderLayout.CENTER)
            refresh()
        }

        fun refresh() {
            title.text = ImuxBundle.message("action.peer.once.popup.title", reviewer.displayName)
            subtitle.text = ImuxBundle.message("action.peer.once.popup.subtitle", author.displayName)
            subtitle.toolTipText = subtitle.text
            tile.icon = IconUtil.scale(AgentIcons.forAgent(reviewer), null, 20f / 16f)
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val band = JBUI.scale(70)
                val (from, to) = AgentBrand.gradient(reviewer)
                g2.paint = GradientPaint(0f, 0f, from, band.toFloat(), height.toFloat(), to)
                g2.fill(Polygon(intArrayOf(0, band, (band * 0.68).toInt(), 0), intArrayOf(0, 0, height, height), 4))
            } finally {
                g2.dispose()
            }
        }
    }

    /** 骑在色带上的图标块。 */
    private class Tile : JComponent() {
        var icon = AgentIcons.forAgent(AgentType.CLAUDE)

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
            icon.paintIcon(this, g, (width - icon.iconWidth) / 2, (height - icon.iconHeight) / 2)
        }
    }

    private fun msg(key: String) = ImuxBundle.message(key)
}
