package com.github.izerui.imux.code.design

/**
 * 送给 AI 的设计交底提醒，保留触发文件、设计名与工程内同类数。
 * 一次挂起了几套设计（一个文件属于多套，或连改了几个文件）时合成一条，列出每套设计与各自同类数、涉及的文件；
 * 只有一套时沿用单条句式。[hits] 不能为空。
 */
internal fun designNudgeText(chinese: Boolean, hits: List<DesignHit>): String {
    require(hits.isNotEmpty())
    val hit = hits.singleOrNull()
    val files = hits.map { it.file }.distinct()
    return if (chinese) {
        if (hit != null) "你刚改的 ${hit.file} 属于「${hit.label}」这套设计（工程内 ${hit.memberCount} 个同类）。继续之前先用 design_brief 领一份设计交底，按已有方式扩展，不要用条件分支绕过。"
        else "你刚改的 ${files.joinToString("、")} 属于 ${hits.size} 套设计：" +
            hits.joinToString("、") { "「${it.label}」（工程内 ${it.memberCount} 个同类）" } +
            "。继续之前先用 design_brief 逐套领一份设计交底，按已有方式扩展，不要用条件分支绕过。"
    } else {
        if (hit != null) "The file you just changed, ${hit.file}, belongs to the \"${hit.label}\" design (${hit.memberCount} siblings in this project). Before continuing, call design_brief to get the design brief and extend it the existing way instead of adding conditional branches."
        else (if (files.size == 1) "The file you just changed, ${files.single()}, belongs to ${hits.size} designs: "
        else "The files you just changed, ${files.joinToString(", ")}, belong to ${hits.size} designs: ") +
            hits.joinToString(", ") { "\"${it.label}\" (${it.memberCount} siblings in this project)" } +
            ". Before continuing, call design_brief for each design to get its brief and extend it the existing way instead of adding conditional branches."
    }
}
