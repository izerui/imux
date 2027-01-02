package com.github.izerui.imux.launch

import com.jediterm.terminal.util.CharUtils
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.regex.Pattern

/** 折叠按终端格数、活动行按实际字体像素排版。先扣掉圆点和状态，只截短说明。 */
internal data class CodexToolRow(val label: String, val status: String) {
    val text get() = "$label  $status"

    fun fit(width: Int, measure: (String) -> Int = ::cells): String {
        val available = width * 95 / 100 - measure("• ")
        if (measure(text) <= available) return text
        val tail = "…  $status"
        val remaining = available - measure(tail)
        if (remaining < 0) return status
        val clusters = grapheme.matcher(label)
        var end = 0
        var used = 0
        while (clusters.find()) {
            used += measure(clusters.group())
            if (used > remaining) break
            end = clusters.end()
        }
        return label.substring(0, end).trimEnd() + tail
    }

    private companion object {
        val grapheme: Pattern = Pattern.compile("\\X")
        fun cells(text: String): Int = text.codePoints().map {
            if (CharUtils.isDoubleWidthCharacter(it, false)) 2 else 1
        }.sum()
    }
}

/** 与 Claude Code 的 fold.js formatDuration 相同，包括秒的小数位和进位。 */
internal fun toolDuration(ms: Long?): String? {
    if (ms == null || ms < 0) return null
    if (ms < 1000) return "${ms}ms"
    if (ms < 10000) return "${BigDecimal(ms / 1000.0).setScale(1, RoundingMode.HALF_UP)}s"
    val seconds = ms / 1000 + if (ms % 1000 >= 500) 1 else 0
    return if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"
}
