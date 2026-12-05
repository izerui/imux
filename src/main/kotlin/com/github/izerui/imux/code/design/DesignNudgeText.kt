package com.github.izerui.imux.code.design

/** 送给 AI 的设计交底提醒，保留触发文件、设计名与工程内同类数。 */
internal fun designNudgeText(chinese: Boolean, hit: DesignHit): String =
    if (chinese) "你刚改的 ${hit.file} 属于「${hit.label}」这套设计（工程内 ${hit.memberCount} 个同类）。继续之前先用 design_brief 领一份设计交底，按已有方式扩展，不要用条件分支绕过。"
    else "The file you just changed, ${hit.file}, belongs to the \"${hit.label}\" design (${hit.memberCount} siblings in this project). Before continuing, call design_brief to get the design brief and extend it the existing way instead of adding conditional branches."
