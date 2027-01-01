package com.github.izerui.imux.bridge.control

import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.InboundMessage
import com.github.izerui.imux.bridge.core.RobotId
import com.github.izerui.imux.bridge.core.TerminalKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

internal interface MobileOperations {
    suspend fun online(binding: Binding): Boolean
    suspend fun activeTurn(binding: Binding): Long?
    suspend fun snapshot(binding: Binding?, action: Choice): MobileContext
    suspend fun execute(id: RobotId, expected: Binding?, command: MobileCommand, current: () -> Boolean): Result
    enum class Result { CONNECTED, PROJECTS, FAILED, LAST_PROJECT, TIMEOUT }
}

internal enum class Routing { CHAT, HANDLED, STOP }

/** Serialized inbound messages per robot. Timer and IDE results may only advance their own screen. */
internal class MobileController(
    private val scope: CoroutineScope,
    private val operations: MobileOperations,
    private val bindingOf: (RobotId) -> Binding?,
    private val text: (String) -> String,
    send: suspend (RobotId, String, () -> Boolean) -> Boolean,
    private val pending: (Binding) -> Boolean,
    private val resume: suspend (Binding) -> Unit,
    private val warn: (String) -> Unit,
    private val idle: suspend () -> Unit = { delay(60.seconds) },
    private val pauseAnswers: (Binding) -> Unit = {},
) {
    private sealed interface Phase {
        data object Sending : Phase
        data class Browsing(val menu: Menu, val stack: List<Choice>) : Phase
        data class Executing(val command: MobileCommand) : Phase
        data object AwaitingReturn : Phase
    }

    private class Session(val binding: Binding?) {
        @Volatile var phase: Phase = Phase.Sending
        var timer: Job? = null
        @Volatile var reminded = false
    }

    // Menus and their notices have the same identity when quoted later.
    private val send: suspend (RobotId, String, () -> Boolean) -> Boolean = { id, body, valid ->
        send(id, "$MENU_MARK\n$body", valid)
    }
    private val sessions = ConcurrentHashMap<RobotId, Session>()
    private val menus = MobileMenu(text)
    private fun t(key: String) = text("bridge.control.$key")

    fun forget(id: RobotId) {
        sessions.remove(id)?.timer?.cancel()
    }

    fun connectionLost(id: RobotId) {
        bindingOf(id)?.let(pauseAnswers)
        forget(id)
    }

    fun bindingsChanged() {
        sessions.forEach { (id, state) ->
            val current = bindingOf(id)
            val command = (state.phase as? Phase.Executing)?.command
            if (current != state.binding && !state.reopening(command, current) && sessions.remove(id, state)) state.timer?.cancel()
        }
    }

    // 打开原工程可先恢复标签身份，再完成打开；同一绑定只保留结果通知，不保留旧菜单。
    private fun Session.reopening(command: MobileCommand?, current: Binding?): Boolean =
        command is MobileCommand.Open && current != null && binding != null &&
            command.path == binding.target.projectPath && binding.epoch == current.epoch &&
            binding.target.copy(tabId = current.target.tabId) == current.target

    fun managing(binding: Binding): Boolean = sessions[binding.robotId]?.binding == binding

    fun promptEnded(binding: Binding): Boolean {
        val state = sessions[binding.robotId]?.takeIf { it.binding == binding && it.reminded } ?: return false
        if (!pending(binding)) {
            state.reminded = false
            if (state.phase == Phase.AwaitingReturn) sessions.remove(binding.robotId, state)
        }
        return true
    }

    suspend fun remind(binding: Binding) {
        val state = sessions[binding.robotId]?.takeIf { it.binding == binding } ?: return
        if (!state.reminded) {
            state.reminded = true
            send(binding.robotId, t("pending")) { managing(binding) }
        }
    }

    suspend fun route(message: InboundMessage, binding: Binding?): Routing {
        val id = message.robotId
        val input = message.text.trim().takeIf { message.standaloneText }
        val online = binding != null && operations.online(binding)
        val state = sessions[id]?.takeIf {
            if (it.binding == binding) true else {
                if (sessions.remove(id, it)) it.timer?.cancel()
                false
            }
        }
        if (online && message.attachments.isEmpty() && TerminalKeys.isStop(message.text)) {
            forget(id)
            return Routing.CHAT
        }
        suspend fun notify(body: String) = send(id, body) { bindingOf(id) == binding }
        if (message.quote?.contains(MENU_MARK) == true) {
            notify(t("direct"))
            return Routing.HANDLED
        }
        if (state == null || input == "/imux") {
            if (online && input != "/imux") return Routing.CHAT
            show(id, binding, listOf(Choice.Page(Screen.HOME)), if (input == "/imux") "" else t("unsent"), state)
            return Routing.HANDLED
        }
        val phase = state.phase
        if (input == "0") {
            if (phase is Phase.Browsing && phase.stack.size > 1) {
                show(id, binding, phase.stack.dropLast(1), previous = state)
            } else if (sessions.remove(id, state)) {
                state.timer?.cancel()
                notify(t("exited"))
                if (binding != null && online) resume(binding)
            }
            return Routing.HANDLED
        }
        if (phase !is Phase.Browsing) {
            notify(t(if (phase == Phase.AwaitingReturn) "expiredPrompt" else "busy"))
            return Routing.HANDLED
        }
        val choice = input?.singleOrNull()?.digitToIntOrNull()?.let { phase.menu.options[it]?.choice }
        if (choice == null) {
            notify(t(if (message.standaloneText) "invalid" else "direct"))
            return Routing.HANDLED
        }
        if (choice !is Choice.Run) {
            val previous = phase.stack.last()
            val replace = previous is Choice.Page && choice is Choice.Page &&
                previous.screen == choice.screen && previous.path == choice.path
            show(id, binding, (if (replace) phase.stack.dropLast(1) else phase.stack) + choice, previous = state)
            return Routing.HANDLED
        }
        val command = choice.command
        state.timer?.cancel()
        if (command is MobileCommand.Stop) {
            if (!sessions.remove(id, state)) return Routing.HANDLED
            val turn = binding?.let { operations.activeTurn(it) }
            if (turn == command.turn && bindingOf(id) == binding) return Routing.STOP
            notify(if (turn == null) text("bridge.reply.nothingToStop") else t("turnChanged"))
            if (binding != null) resume(binding)
            return Routing.HANDLED
        }
        state.phase = Phase.Executing(command)
        execute(id, state, command)
        return Routing.HANDLED
    }

    private fun execute(id: RobotId, state: Session, command: MobileCommand) {
        val binding = state.binding
        scope.launch {
            val result = try {
                if (command is MobileCommand.Launch || command is MobileCommand.Open || command is MobileCommand.Close) {
                    send(id, t("working")) { sessions[id] === state && bindingOf(id) == binding }
                }
                operations.execute(id, binding, command) { sessions[id] === state && bindingOf(id) == binding }
            } catch (e: Exception) {
                if (!isActive) throw e
                warn("Mobile operation failed: ${e.javaClass.simpleName}")
                MobileOperations.Result.FAILED
            }
            if (sessions[id] !== state) return@launch
            val current = bindingOf(id)
            if (state.reopening(command, current) && current != null) {
                if (!sessions.remove(id, state)) return@launch
                val status = when {
                    operations.online(current) -> if (current != binding) return@launch else "done"
                    result == MobileOperations.Result.PROJECTS -> "dormant"
                    result == MobileOperations.Result.TIMEOUT -> "timeout"
                    else -> "failed"
                }
                send(id, t(status)) { bindingOf(id) == current && sessions[id] == null }
                if (status == "done") resume(current)
                return@launch
            }
            if (result == MobileOperations.Result.CONNECTED) {
                if (sessions.remove(id, state) && binding != null && bindingOf(id) == binding) {
                    send(id, t("done")) { bindingOf(id) == binding }
                    resume(binding)
                }
                return@launch
            }
            val next = when (result) {
                MobileOperations.Result.PROJECTS -> if (command is MobileCommand.Open)
                    Choice.Page(Screen.PROJECT, command.path) else Choice.Page(Screen.PROJECTS)
                else -> Choice.Page(Screen.HOME)
            }
            val prefix = when (result) {
                MobileOperations.Result.PROJECTS -> t("done")
                MobileOperations.Result.LAST_PROJECT -> t("last")
                MobileOperations.Result.TIMEOUT -> t("timeout")
                else -> t("failed")
            }
            val pages = if (next.screen == Screen.HOME) listOf(next) else listOf(Choice.Page(Screen.HOME), next)
            show(id, binding, pages, prefix, state)
        }
    }

    private suspend fun show(
        id: RobotId, binding: Binding?, stack: List<Choice>, prefix: String = "", previous: Session?,
    ) {
        val state = Session(binding)
        if (previous == null) {
            if (sessions.putIfAbsent(id, state) != null) return
        } else if (!sessions.replace(id, previous, state)) return
        previous?.timer?.cancel()
        if (previous == null && binding != null) pauseAnswers(binding)
        fun current() = sessions[id] === state && bindingOf(id) == binding
        try {
            val action = stack.last()
            val context = operations.snapshot(binding, action)
            val menu = when (action) {
                is Choice.Page -> menus.build(context, action)
                is Choice.Confirm -> menus.confirm(context, action)
                is Choice.Run -> error("Command cannot be a page")
            }
            val waiting = binding != null && pending(binding)
            state.reminded = waiting
            val body = listOf(prefix, menu.render(t(if (stack.size > 1) "back" else "exit")),
                if (waiting) t("pending") else "").filter(String::isNotBlank).joinToString("\n\n")
            if (!current() || !send(id, body, ::current) || !current()) return
            state.phase = Phase.Browsing(menu, stack)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn("Mobile menu failed: ${e.javaClass.simpleName}")
            send(id, t("failed"), ::current)
            return
        } finally {
            if (state.phase == Phase.Sending) sessions.remove(id, state)
        }
        state.timer = scope.launch {
            idle()
            if (sessions[id] !== state || state.phase !is Phase.Browsing) return@launch
            if (binding != null && current() && pending(binding)) {
                state.phase = Phase.AwaitingReturn
                send(id, t("expiredPrompt"), ::current)
            } else if (sessions.remove(id, state)) {
                send(id, t("expired")) { sessions[id] == null && bindingOf(id) == binding }
            }
        }
    }
}

private const val MENU_MARK = "[/imux]"
