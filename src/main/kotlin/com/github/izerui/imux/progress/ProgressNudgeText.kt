package com.github.izerui.imux.progress

/**
 * 送给 AI 的进度提醒：固定一句，不带用时、步数等任何其他描述（用户决定：信息越少越不会让 AI 多想）。
 * 开头的 `[imux]` 让 AI 知道这句来自插件而不是用户，也供统计脚本识别。
 */
internal fun progressNudgeText(chinese: Boolean): String =
    if (chinese) "[imux] 上报一下当前工作进度（report_progress）。"
    else "[imux] Report your current work progress (report_progress)."
