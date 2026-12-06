package com.github.izerui.imux.progress

/** 为什么此刻提醒 AI 上报进度；只用于测试与统计，送给 AI 的文字不区分原因。 */
internal enum class NudgeReason { START, BACKGROUND, STALE }

/**
 * 决定「这一刻要不要提醒 AI 上报进度」的纯逻辑，一个会话一份，不碰 IO，由 [TurnProgressStore] 加锁调用。
 *
 * 只在工具结束时提醒，成功上报后恢复额度，避免长任务后半段耗尽整轮额度。
 * 连续两次未响应则暂停提醒，直到主动上报或下一轮；出错、等待用户时不占额度。
 * 设计见 docs/superpowers/specs/2026-12-06-continuous-progress-design.md。
 */
internal class ProgressNudgePolicy {
    private var started = false

    // 距上次上报（本轮未报过则距本轮开始）
    private var reportedThisTurn = false
    private var sinceReportAt = 0L
    private var toolsSinceReport = 0
    private var backgroundPending = false
    private var toolsSinceBackground = 0

    // 距上次提醒；null 表示本轮尚未提醒或上报后已清零，不看间隔条件
    private var lastNudgeAt: Long? = null
    private var toolsSinceNudge = 0

    // 成功上报后恢复连续提醒额度；开工提醒仍只做一次。
    private var unansweredNudges = 0
    private var startNudges = 0

    fun turnStarted(at: Long) {
        reset()
        started = true
        sinceReportAt = at
    }

    fun turnEnded() = reset()

    fun reported(at: Long) {
        if (!started) turnStarted(at)
        reportedThisTurn = true
        unansweredNudges = 0
        sinceReportAt = at
        toolsSinceReport = 0
        backgroundPending = false
        toolsSinceBackground = 0
        lastNudgeAt = null
        toolsSinceNudge = 0
    }

    fun backgroundReturned() {
        backgroundPending = true
        toolsSinceBackground = 0
    }

    fun toolCompleted(tool: String, failed: Boolean, at: Long): NudgeReason? {
        if (tool.contains(REPORT_PROGRESS)) return null
        if (!started) turnStarted(at)
        toolsSinceReport++
        toolsSinceNudge++
        // Claude 前台子任务先发 SubagentStop、紧接着才是子任务工具自身的完成；那一次只是把结果交回来，不算 AI 已处理过结果。
        if (backgroundPending && tool !in SUBAGENT_TOOLS) toolsSinceBackground++
        if (failed || tool in WAIT_FOR_USER_TOOLS) return null
        if (unansweredNudges >= MAX_UNANSWERED_NUDGES) return null
        val last = lastNudgeAt
        if (last != null && (toolsSinceNudge < GAP_TOOLS || at - last < GAP_MILLIS)) return null
        val reason = when {
            !reportedThisTurn && startNudges < MAX_START && toolsSinceReport >= START_AFTER_TOOLS -> NudgeReason.START
            backgroundPending && toolsSinceBackground >= 1 -> NudgeReason.BACKGROUND
            at - sinceReportAt >= STALE_MILLIS -> NudgeReason.STALE
            else -> return null
        }
        unansweredNudges++
        when (reason) {
            NudgeReason.START -> startNudges++
            NudgeReason.BACKGROUND -> backgroundPending = false
            NudgeReason.STALE -> Unit
        }
        lastNudgeAt = at
        toolsSinceNudge = 0
        return reason
    }

    private fun reset() {
        started = false
        reportedThisTurn = false
        sinceReportAt = 0L
        toolsSinceReport = 0
        backgroundPending = false
        toolsSinceBackground = 0
        lastNudgeAt = null
        toolsSinceNudge = 0
        unansweredNudges = 0
        startNudges = 0
    }

    companion object {
        const val START_AFTER_TOOLS = 2
        const val STALE_MILLIS = 180_000L
        const val GAP_TOOLS = 6
        const val GAP_MILLIS = 90_000L
        const val MAX_START = 1
        const val MAX_UNANSWERED_NUDGES = 2
        val WAIT_FOR_USER_TOOLS = setOf("AskUserQuestion", "ExitPlanMode")
        val SUBAGENT_TOOLS = setOf("Agent", "Task")
        private const val REPORT_PROGRESS = "report_progress"
    }
}
