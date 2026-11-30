package com.github.izerui.imux.turn

import com.github.izerui.imux.session.ClaudeRuntimeSession

/**
 * 合成「此刻正在执行」的会话集合。
 *
 * 两个 agent 的信息来源不同，精度也不同：
 *
 * - **claude** 有按 pid 命名的运行态文件，`status` 是 CLI 自己写的一手状态，
 *   打开时就能知道在不在跑
 * - **codex 与 pi** 没有等价的东西（codex 那个运行态 sqlite 只答「这个 pid 在写哪个
 *   会话」，不答「在不在跑」），只能从会话文件的轮次信号推断（codex 看
 *   `task_started` / `task_complete`，pi 看 assistant 消息的 `stopReason`），
 *   且只覆盖被 [TurnWatcher] 监控的会话（即经本插件打开过的）
 *
 * 因此这两者有个已知盲区：点开一个**已经在跑**的会话，标记不会亮——监控从文件末尾
 * 开始，看不到之前那条开始信号。要等本轮结束、下一轮开始才亮。
 *
 * **运行态文件说了话，就以它为准。** 会话文件只用来补运行态里没有的会话：
 * claude 的文件推断可能停在「执行中」下不来（中途打断、最后一行是工具结果），
 * 而 CLI 自己写的 `status` 已经是 idle/waiting，两边一凑，旧进度条就永久挂着
 * 「执行中 · 尚未上报进度」。所以推断只补 `runtime` 里查不到的会话，冲突时听运行态。
 *
 * 纯函数，无 IO、无平台依赖，可完整单测。
 */
object RunningSessions {

    fun of(
        runtime: Map<String, ClaudeRuntimeSession>,
        fileInferredWorking: Set<String>,
    ): Set<String> =
        runtime.values.filter { it.isRunning }.map { it.sessionId }.toSet() +
            fileInferredWorking.filterNot { it in runtime }

    /** 前台轮次集合不包含后台 shell，轮次事件不能使用图标的运行集合。 */
    fun workingOf(
        runtime: Map<String, ClaudeRuntimeSession>,
        fileInferredWorking: Set<String>,
    ): Set<String> =
        runtime.values.filter { it.isBusy }.map { it.sessionId }.toSet() +
            fileInferredWorking.filterNot { it in runtime }
}
