package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.GridLayout
import javax.swing.JPanel
import javax.swing.SwingConstants

internal val mainCallsColor = JBColor(0xA34019, 0xF0A483)
internal val subCallsColor = JBColor(0x265AA8, 0x93BBFA)

internal fun sessionCallsLegend(subagents: Boolean) = JPanel(BorderLayout()).apply {
    background = JBColor(0xF4F5F7, 0x202124)
    border = JBUI.Borders.empty(8, 16)
    add(JBLabel(ImuxBundle.message("session.info.calls")).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    })
    add(JPanel(GridLayout(1, 0, JBUI.scale(12), 0)).apply {
        isOpaque = false
        fun key(text: String) = JBLabel("\u25aa " + ImuxBundle.message(text), SwingConstants.RIGHT).apply {
            font = JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD)
        }
        add(key("session.info.main").apply { foreground = mainCallsColor })
        if (subagents) add(key("session.info.sub").apply { foreground = subCallsColor })
    }, BorderLayout.EAST)
}

internal fun callNumbers(calls: InfoCalls?, subagents: Boolean) = JPanel(GridLayout(1, 0, JBUI.scale(6), 0)).apply {
    isOpaque = false
    fun number(value: Int) = JBLabel(ImuxBundle.message("session.info.times", value), SwingConstants.RIGHT).apply {
        preferredSize = preferredSize.apply { width = maxOf(width, JBUI.scale(46)) }
    }
    if (calls == null) add(JBLabel(ImuxBundle.message("session.info.untracked"), SwingConstants.RIGHT).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }) else {
        add(number(calls.main).apply { foreground = mainCallsColor })
        if (subagents) add(number(calls.sub).apply { foreground = subCallsColor })
    }
}
