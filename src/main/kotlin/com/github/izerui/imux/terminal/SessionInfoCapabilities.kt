package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiSessionReport
import com.github.izerui.imux.session.SessionUsage
import com.github.izerui.imux.session.mcpServerOf

/**
 * 三端共享分类，不把配置或调用历史冒充当前工具清单。
 * Claude/Codex 的现有快照没有完整工具清单；Pi 上报的是当前向模型声明的工具。
 */
internal fun sessionInfoPages(
    agent: AgentType,
    usage: SessionUsage,
    piReport: PiSessionReport?,
    services: List<InfoRow>,
    catalogs: Map<String, List<String>> = emptyMap(),
    descriptions: Map<String, String> = emptyMap(),
): List<InfoPage> {
    val pi = piReport.takeIf { agent.hasSessionReportChannel }
    val labels = SessionToolLabels(ImuxBundle.currentLanguage())
    val tools = pi?.activeTools?.distinct()?.sorted()
    val byServer = tools.orEmpty().groupBy { mcpServerOf(it) }
    val hidden = com.github.izerui.imux.session.UsageFormat.forAgent(agent).hiddenToolNames
    val history = (usage.toolCalls.orEmpty().keys + usage.subagentToolCalls.keys)
        .filterNot { it in hidden }.sorted().groupBy { mcpServerOf(it) }
    fun toolPage(name: String, listed: List<String>?, server: String? = null): InfoPage {
        val names = listed ?: history[server]
        val rows = names.orEmpty().map { id ->
            val label = labels.tool(id)
            InfoRow(id, detail = label?.second ?: descriptions[id] ?: pi?.toolDescriptions?.get(id).orEmpty(), label = label?.first,
                calls = usage.toolCalls?.let { InfoCalls(it[id] ?: 0, usage.subagentToolCalls[id] ?: 0) })
        }
        return InfoPage(
            name, rows, reported = names != null,
            emptyKey = if (names == null) "session.info.toolsUnknown" else "session.info.toolsEmpty",
            showCalls = true, historyOnly = listed == null && names != null,
        )
    }
    val knownServers = services.filterNot { it.failed }.map { it.title }.toSet()
    // 用户自己配置的 MCP 也会出现在 Pi 清单中，不能把它们误归为内置工具或丢掉。
    val discovered = (byServer.keys + history.keys).filterNotNull().filter { it !in knownServers }.map { name ->
        val main = usage.mcpCalls?.let { it[name] ?: 0 }
        val sub = usage.subagentMcpCalls[name] ?: 0
        val status = main?.let { ImuxBundle.message("session.info.mcpCalls", it + sub) }.orEmpty()
        InfoRow(name, status = status, calls = main?.let { InfoCalls(it, sub) })
    }
    val mcp = (services + discovered).map { row ->
        if (row.failed) return@map row
        val catalog = catalogs[row.title]
        val names = if (catalog == null && tools == null) null else
            (catalog.orEmpty().map { "mcp__${row.title}__$it" } + byServer[row.title].orEmpty()).distinct().sorted()
        val child = toolPage(ImuxBundle.message("session.info.tools"), names, row.title)
        row.copy(label = labels.server(row.title), children = if (catalog == null) child else child.copy(emptyKey = "session.info.catalogEmpty"))
    }
    val skills = (pi?.skillNames ?: usage.skills.takeIf { usage.skillsReported })?.distinct()?.sorted()
    return listOf(
        InfoPage("MCP", mcp, showCalls = true),
        InfoPage(
            ImuxBundle.message("session.info.skills"), skills.orEmpty().map {
                InfoRow(
                    it, detail = pi?.skillDescriptions?.get(it) ?: usage.skillDescriptions[it].orEmpty(),
                    location = pi?.skillLocations?.get(it) ?: usage.skillLocations[it],
                    label = labels.skill(it),
                    calls = usage.skillCalls?.let { counts -> InfoCalls(counts[it] ?: 0, usage.subagentSkillCalls[it] ?: 0) },
                )
            }, reported = skills != null,
            emptyKey = if (skills == null) "session.info.skillsUnknown" else "session.info.skillsEmpty",
            showCalls = true,
        ),
        toolPage(ImuxBundle.message("session.info.otherTools"), tools?.let { byServer[null].orEmpty() }),
    )
}
