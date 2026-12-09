package com.github.izerui.imux.toolwindow

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.session.TokenCounts
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** 启动器里 token 数的写法。 */
internal object TokenFormat {
    /**
     * 格子顶上的简写：一格只有二十来像素宽，统一用 K / M / B 且最多三位有效数字（882K、45M、1.1B），
     * 不跟语言走——中文的「4536万」放不下。
     */
    fun short(n: Long): String {
        if (n < 1_000) return n.toString()
        var unit = 0
        var v = n.toDouble()
        // 四舍五入后够 1000 就进位（999_950 写成 1.0M，不写 1000K）
        while (unit < UNITS.lastIndex && v >= 999.5) {
            v /= 1_000
            unit++
        }
        val text = if (v >= 9.95) Math.round(v).toString() else String.format(Locale.ROOT, "%.1f", v)
        return text + UNITS[unit]
    }

    private val UNITS = listOf("", "K", "M", "B")

    /** 合计和提示里的数：按插件语言的习惯简写（中文 3.7亿、英文 370M），地方够。 */
    fun long(
        n: Long,
        locale: Locale = ImuxBundle.currentLanguage().locale,
    ): String =
        NumberFormat.getCompactNumberInstance(locale, NumberFormat.Style.SHORT)
            .apply { maximumFractionDigits = 1 }
            .format(n)

    /** 鼠标停在某一格上的提示：哪天，四类各多少，格子里的数是哪几类相加。 */
    fun tooltip(
        day: LocalDate,
        counts: TokenCounts,
        today: LocalDate = LocalDate.now(),
        locale: Locale = ImuxBundle.currentLanguage().locale,
    ): String {
        val date = day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
        val title = if (day == today) "$date · ${ImuxBundle.message("new.session.launcher.today")}" else date
        fun row(
            key: String,
            value: Long,
        ) = "<tr><td>${ImuxBundle.message(key)}</td><td align='right'>&nbsp;&nbsp;${long(value, locale)}</td></tr>"
        return buildString {
            append("<html><b>").append(title).append("</b><table cellpadding='0' cellspacing='0'>")
            append(row("new.session.launcher.activity.input", counts.input))
            append(row("new.session.launcher.activity.output", counts.output))
            append(row("new.session.launcher.activity.cache.write", counts.cacheWrite))
            append(row("new.session.launcher.activity.cache.read", counts.cacheRead))
            append(row("new.session.launcher.activity.counted", counts.counted))
            append("</table></html>")
        }
    }
}
