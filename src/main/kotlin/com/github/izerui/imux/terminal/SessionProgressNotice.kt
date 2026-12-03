package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.progress.ProgressSnapshot
import com.intellij.icons.AllIcons
import com.intellij.ui.AnimatedIcon

/**
 * [running] 是标签图标转圈用的同一个运行态（[com.github.izerui.imux.monitor.SessionMonitor.runningIds]）。
 * 兜底：图标已经停了、又不是停在等用户确认（等待时图标本来就不转），进度条一律收起——
 * 不论进度记录因为漏掉结束信号还停在「执行中」，都不能比图标活得更久。
 */
internal fun sessionProgressNotice(sessionKey: String, snapshot: ProgressSnapshot, running: Boolean): Notice? {
    if (!snapshot.active) return null
    if (!running && !snapshot.waiting) return null
    val state = ImuxBundle.message(when {
        snapshot.waiting -> "progress.waiting"
        snapshot.progress == null -> "progress.unknown"
        else -> "progress.running"
    })
    val progress = snapshot.progress
    val stateWithPercent = progress?.let { "$state ${it.percent}%" } ?: state
    return Notice(
        key = "progress:$sessionKey",
        tone = NoticeTone.INFO,
        text = listOfNotNull(
            stateWithPercent,
            progress?.message,
            snapshot.recentAction?.let { ImuxBundle.message("progress.recent", it) },
        ).joinToString(" · "),
        icon = if (snapshot.waiting) AllIcons.Actions.Pause else AnimatedIcon.Default.INSTANCE,
        closable = false,
        progress = NoticeProgress(progress?.percent),
    )
}
