package com.github.izerui.imux.peer

import com.github.izerui.imux.model.AgentType

internal enum class PeerScheduleResult { SCHEDULED, ALREADY_PAIRED, FEEDBACK_TURN, CLOSED }

internal data class ScheduledPeerReview(val target: AgentType, val instruction: String?)

/**
 * 一个会话的单次审查生命周期；写操作由协调器在 EDT 串行执行。
 *
 * 审查与反馈是两个阶段：审查收尾只解除预约/单次绑定，反馈保护到主会话轮次结束才解除。
 * 反馈总是直接发给主会话，送出即进入反馈处理阶段。
 * 主动绑定会开始新的审查意图；解绑、关闭或换会话则丢弃整个对象。
 */
internal class PeerReviewLifecycle {
    private sealed interface Review {
        data object Idle : Review
        data class Scheduled(val request: ScheduledPeerReview) : Review
        data class OneShot(val generation: Long) : Review
    }

    @Volatile private var review: Review = Review.Idle
    @Volatile var isHandlingFeedback: Boolean = false
        private set
    @Volatile var outcome: PeerOutcome? = null
        private set

    /**
     * 「已中止」是在哪一轮开始时留下的，那一轮还没结束。同一轮的开始可能报告不止一次（Pi 收到用户消息
     * 先报一次，运行态轮询看到进入工作态再报一次），只有这一轮结束后的下一轮开始才清除它。
     */
    @Volatile var interruptedTurnOpen: Boolean = false
        private set

    /** 持续结对连续自动审查到上限而暂停时，记下上限轮数；用户发下一条消息、重新开启或下一轮审查开始时清除。 */
    @Volatile var pausedAtLimit: Int? = null
        private set

    val scheduled: ScheduledPeerReview? get() = (review as? Review.Scheduled)?.request
    val isOneShot: Boolean get() = review is Review.OneShot

    fun isOneShot(generation: Long): Boolean = (review as? Review.OneShot)?.generation == generation

    fun schedule(target: AgentType, instruction: String?) {
        check(!isOneShot && !isHandlingFeedback)
        review = Review.Scheduled(ScheduledPeerReview(target, instruction))
        isHandlingFeedback = false
        clearFailure()
    }

    fun takeScheduled(): ScheduledPeerReview? = scheduled?.also { review = Review.Idle }

    /** 不清反馈状态，以免取消操作绕过反馈轮保护。 */
    fun cancelScheduled(): Boolean = takeScheduled() != null

    fun bind() {
        review = Review.Idle
        isHandlingFeedback = false
        pausedAtLimit = null
        clearFailure()
    }

    fun startOneShot(generation: Long) {
        review = Review.OneShot(generation)
    }

    fun keepPairing(): Boolean {
        if (!isOneShot) return false
        review = Review.Idle
        isHandlingFeedback = false
        return true
    }

    /** 自动收尾、新轮抢占或取消审查不能撤销已经送出的反馈。 */
    fun detachReview() {
        review = Review.Idle
    }

    fun feedbackDelivered(generation: Long) {
        if (isOneShot(generation)) isHandlingFeedback = true
    }

    fun turnCompleted() {
        isHandlingFeedback = false
        interruptedTurnOpen = false
    }

    /** 单次审查没交出结论就被新一轮打断；见 [PeerOutcomeKind.INTERRUPTED]。 */
    fun interrupted(result: PeerOutcome) {
        outcome = result
        interruptedTurnOpen = true
    }

    fun reviewStarted() {
        outcome = null
        pausedAtLimit = null
    }

    fun limitReached(maxRounds: Int) {
        pausedAtLimit = maxRounds
    }

    /** 用户自己发了消息：轮数重新计，暂停随之解除。 */
    fun userTurnStarted() {
        pausedAtLimit = null
    }

    /** 未持续结对时，结果只留到下次任务；自动处理审查意见仍属于原任务。 */
    fun clearUnpairedOutcome(): Boolean {
        if (isHandlingFeedback || outcome == null) return false
        if (outcome?.kind == PeerOutcomeKind.INTERRUPTED && interruptedTurnOpen) return false
        outcome = null
        return true
    }

    fun recordOutcome(result: PeerOutcome) {
        outcome = result
    }

    /** 失败与「已中止」都挂着按当时方式再审的入口；重新预约或换伙伴后它们已过时。 */
    private fun clearFailure() {
        if (outcome?.kind == PeerOutcomeKind.FAILED || outcome?.kind == PeerOutcomeKind.INTERRUPTED) outcome = null
    }
}
