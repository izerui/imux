package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JPanel
import javax.swing.SwingConstants

/** 次数数字的亮色版：品牌色在暗色底上提亮一档、在亮色底上压暗一档，保证读得清。 */
internal fun callsColor(accent: Color): Color = JBColor(accent.darker(), accent.brighter())

/** 一个合计次数「N 次」；[calls] 为 null 表示这类调用没有统计（写「未统计」），0 次用淡色。 */
internal fun callNumbers(calls: InfoCalls?, accent: Color) = JPanel(BorderLayout()).apply {
    isOpaque = false
    add(if (calls == null) JBLabel(ImuxBundle.message("session.info.untracked"), SwingConstants.RIGHT).apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    } else JBLabel(ImuxBundle.message("session.info.times", calls.total), SwingConstants.RIGHT).apply {
        foreground = if (calls.total > 0) callsColor(accent) else UIUtil.getInactiveTextColor()
        preferredSize = preferredSize.apply { width = maxOf(width, JBUI.scale(48)) }
    })
}
