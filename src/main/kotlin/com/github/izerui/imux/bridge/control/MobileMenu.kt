package com.github.izerui.imux.bridge.control

import com.github.izerui.imux.bridge.core.Binding
import com.github.izerui.imux.bridge.core.PhoneMarkdown
import com.github.izerui.imux.bridge.core.SessionTarget
import com.github.izerui.imux.model.AgentType

internal data class MobileTab(
    val target: SessionTarget,
    val title: String,
    val status: String,
    val running: Boolean,
    val turn: Long? = null,
    val occupant: Binding? = null,
    val details: String = "",
)

internal data class MobileHistory(val id: String, val agent: AgentType, val label: String)
internal data class CloseImpact(val turns: Map<SessionTarget, Long?>, val bindings: Set<Binding>, val recoverable: Boolean)
internal data class MobileProject(
    val path: String,
    val label: String,
    val tabs: List<MobileTab>,
    val history: List<MobileHistory>,
    val agents: List<AgentType>,
    val impact: CloseImpact,
    val canRestoreCurrent: Boolean = false,
)

internal data class MobileContext(
    val projects: List<MobileProject>,
    val recent: Map<String, String>,
    val binding: Binding?,
    val currentLabel: String,
) {
    val project = projects.find { it.path == binding?.target?.projectPath }
    val tab = project?.tabs?.find { it.target.tabId == binding?.target?.tabId }
}

internal sealed interface MobileCommand {
    data class Connect(val target: SessionTarget, val occupant: Binding?) : MobileCommand
    data class Launch(val path: String, val agent: AgentType, val resume: String? = null) : MobileCommand
    data class Open(val path: String) : MobileCommand
    data class Close(val path: String, val impact: CloseImpact) : MobileCommand
    data class Stop(val turn: Long) : MobileCommand
    data object Disconnect : MobileCommand
}

internal enum class Screen { HOME, PROJECTS, PROJECT, RECENT, SESSIONS, HISTORY, AGENTS, DETAILS }
internal sealed interface Choice {
    data class Page(val screen: Screen, val path: String? = null, val offset: Int = 0) : Choice
    data class Confirm(val description: String, val action: String, val command: MobileCommand) : Choice
    data class Run(val command: MobileCommand) : Choice
}

internal data class Option(val text: String, val choice: Choice)
internal data class Menu(val heading: String, val options: Map<Int, Option>) {
    fun render(back: String): String = buildString {
        appendLine(heading)
        appendLine()
        // Markdown 的有序列表会把跳号和末尾的 0 重排，显示的必须是实际查表键。
        options.forEach { (number, option) ->
            append("【$number】")
            append(PhoneMarkdown.inline(option.text).replace("\n", PhoneMarkdown.LINE_BREAK))
            append(PhoneMarkdown.LINE_BREAK)
        }
        append("【0】$back")
    }
}

internal fun String.menuLine(limit: Int = 55) = replace(Regex("""[\p{C}\s]+"""), " ").trim().let {
    if (it.length <= limit) it else it.take(limit - 1) + "…"
}

/** A displayed number owns its exact target. Only navigation takes a new snapshot. */
internal class MobileMenu(private val text: (String) -> String) {
    private fun t(name: String) = text("bridge.control.$name")

    fun build(context: MobileContext, page: Choice.Page): Menu = Builder(context, page).build()

    private inner class Builder(private val context: MobileContext, private val page: Choice.Page) {
        private val options = sortedMapOf<Int, Option>()
        private val selected = context.projects.find { it.path == page.path }
        private val binding = context.binding
        private val current = binding?.target
        private val projects = context.projects
        private val recent = context.recent
        private val heading = listOfNotNull(context.currentLabel, context.tab?.status).joinToString("\n")
        private fun candidates() = projects.filter { p ->
            p.history.isNotEmpty() || p.tabs.any { it.running && it.target.tabId != current?.tabId }
        }

        private fun item(n: Int, name: String, choice: Choice) {
            options[n] = Option(name, choice)
        }

        private fun go(n: Int, name: String, screen: Screen, path: String? = null) =
            item(n, name, Choice.Page(screen, path))

        private fun list(all: List<Option>, first: Int = 1) {
            val count = 6 - first
            val start = page.offset.coerceAtMost(((all.size - 1).coerceAtLeast(0) / count) * count)
            all.drop(start).take(count).forEachIndexed { index, option -> options[first + index] = option }
            if (start > 0) item(6, t("prev"), page.copy(offset = start - count))
            if (start + count < all.size) item(9, t("next"), page.copy(offset = start + count))
        }

        private fun agents(p: MobileProject): String {
            list(p.agents.map {
                Option(it.displayName, Choice.Run(MobileCommand.Launch(p.path, it)))
            })
            return "${p.label} · ${if (p.agents.isEmpty()) t("unavailable") else text("action.new.session.text")}"
        }

        private fun history(p: MobileProject) = p.history.map {
            Option(it.label, Choice.Run(MobileCommand.Launch(p.path, it.agent, it.id)))
        }

        private fun sessions(p: MobileProject): String {
            val tabs = p.tabs.filter { it.running && it.target.tabId != current?.tabId }
            if (tabs.isEmpty() && p.history.isEmpty()) {
                return if (binding == null) agents(p) else "${p.label} · ${t("unavailable")}"
            }
            if (p.agents.isNotEmpty()) go(1, text("action.new.session.text"), Screen.AGENTS, p.path)
            if (tabs.isEmpty()) {
                list(history(p), 2)
                return "${p.label} · ${t("restore")}"
            }
            list(tabs.map {
                val label = "${it.target.agentType.displayName} · ${it.title}\n   ${it.status.menuLine(40)}"
                val shown = if (it.occupant == null) label else "$label · ${t("taken")}"
                val connect = MobileCommand.Connect(it.target, it.occupant)
                Option(shown, if (it.occupant == null) Choice.Run(connect)
                    else Choice.Confirm("${p.label}\n$shown", t("connect"), connect))
            }, 2)
            if (p.history.isNotEmpty()) go(7, t("restore"), Screen.HISTORY, p.path)
            return "${p.label} · ${t("connect")}"
        }

        private fun projectsList(manage: Boolean): String {
            list(projects.map { p ->
                val target = if (manage) Screen.PROJECT else Screen.SESSIONS
                Option("${p.label} (${p.tabs.size})", Choice.Page(target, p.path))
            })
            if (recent.isNotEmpty()) go(8, t("open"), Screen.RECENT)
            return t("projects")
        }

        private fun unbound() = when (projects.size) {
            0 -> recentProjects()
            1 -> {
                go(8, t("projects"), Screen.PROJECTS)
                sessions(projects.single())
            }
            else -> {
                go(7, t("projects"), Screen.PROJECTS)
                projectsList(false)
            }
        }

        private fun recentProjects(): String {
            list(recent.map { Option(it.value, Choice.Run(MobileCommand.Open(it.key))) })
            return if (recent.isEmpty()) t("unavailable") else t("open")
        }

        private fun home(): String {
            if (current == null) return "${t("unbound")}\n${unbound()}"
            item(4, text("bridge.action.disconnect"), Choice.Run(MobileCommand.Disconnect))
            go(6, t("projects"), Screen.PROJECTS)
            val p = context.project
            val destinations = candidates()
            if (destinations.isNotEmpty()) go(2, t("switch"), Screen.SESSIONS, destinations.singleOrNull()?.path)
            if (context.tab?.running != true) {
                if (p == null && current.projectPath in recent) {
                    item(1, t("open"), Choice.Run(MobileCommand.Open(current.projectPath)))
                } else if (p?.canRestoreCurrent == true && current.sessionId != null) {
                    item(1, t("restore"), Choice.Run(MobileCommand.Launch(p.path, current.agentType, current.sessionId)))
                }
                if (projects.isNotEmpty()) go(3, text("action.new.session.text"), Screen.AGENTS, p?.path)
                return "${text("bridge.action.robot.bound.offline")} · ${context.currentLabel}"
            }
            if (p?.agents?.isNotEmpty() == true) go(1, text("action.new.session.text"), Screen.AGENTS, p.path)
            go(3, text("session.info.title"), Screen.DETAILS)
            context.tab.turn?.let { turn ->
                item(5, text("bridge.help.section.stop"), Choice.Run(MobileCommand.Stop(turn)))
            }
            return "${text("bridge.action.robot.bound")} · $heading"
        }

        fun build(): Menu = Menu(title(), options)

        private fun title() = when (page.screen) {
            Screen.HOME -> home()
            Screen.PROJECTS -> projectsList(true)
            Screen.PROJECT -> {
                val p = requireNotNull(selected)
                if (p.agents.isNotEmpty()) go(1, text("action.new.session.text"), Screen.AGENTS, p.path)
                if (p.tabs.any { it.running && it.target != current }) go(2, t("connect"), Screen.SESSIONS, p.path)
                if (p.history.isNotEmpty()) go(3, t("restore"), Screen.HISTORY, p.path)
                if (projects.size > 1 && p.impact.recoverable) {
                    val summary = "${t("close")} · ${p.label} (${p.tabs.size})\n" +
                        "${text("progress.running")} ${p.impact.turns.values.count { it != null }} · " +
                        "${text("session.info.bound")} ${p.impact.bindings.size}\n${t("interrupt")}"
                    item(4, t("close"), Choice.Confirm(summary, t("close"), MobileCommand.Close(p.path, p.impact)))
                } else if (recent.isNotEmpty()) go(8, t("open"), Screen.RECENT)
                if (projects.size > 1 && !p.impact.recoverable) "${p.label}\n${t("keep")}" else p.label
            }
            Screen.RECENT -> recentProjects()
            Screen.SESSIONS, Screen.AGENTS -> {
                val choices = if (page.screen == Screen.SESSIONS && binding != null) candidates() else projects
                if (page.path == null) {
                    list(choices.map { Option(it.label, Choice.Page(page.screen, it.path)) })
                    if (recent.isNotEmpty()) go(8, t("open"), Screen.RECENT)
                    if (choices.isEmpty()) t("unavailable") else t("projects")
                } else {
                    val p = requireNotNull(selected)
                    if (choices.any { it.path != p.path } || recent.isNotEmpty()) go(8, t("projects"), page.screen)
                    if (page.screen == Screen.SESSIONS) sessions(p) else agents(p)
                }
            }
            Screen.HISTORY -> {
                list(history(requireNotNull(selected)))
                "${selected.label} · ${t("restore")}"
            }
            Screen.DETAILS -> {
                item(1, text("action.refresh.text"), page)
                "$heading\n${context.tab?.details.orEmpty()}"
            }
        }
    }

    fun confirm(context: MobileContext, action: Choice.Confirm): Menu {
        val old = if (action.command is MobileCommand.Connect && context.binding != null)
            "\n${t("replace")} · ${context.currentLabel}" else ""
        return Menu(action.description + old, mapOf(1 to Option(action.action, Choice.Run(action.command))))
    }
}
