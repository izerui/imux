package com.github.izerui.imux.fold

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.launch.bundledClaudeModDir
import com.github.izerui.imux.launch.pluginScriptIn
import com.github.izerui.imux.launch.pluginScriptNear
import com.github.izerui.imux.launch.pluginScriptRoots
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.ToolFolding
import com.github.izerui.imux.settings.GuidanceCapability
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.settings.ToolCallDisplay
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.github.izerui.imux.terminal.TerminalLaunchContributor
import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * 折叠时保留调用摘要，隐藏时只在运行状态行显示当前调用。
 * 各家怎么做看 [AgentType.toolFolding]：Claude Code 启动时用 `--plugin-dir` 带上打包的 mod（`src/main/claude-mods/imux-tool-fold`），
 * 文案按 imux 界面语言放进 [TEXTS_ENV]，并要求模型按界面语言写终端命令的用途说明（[GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE]）；
 * Pi 由扩展接管渲染，Freehand 在原生命令组中排版。Codex 由 CodexTabClient 接管，无需扩展。
 * 设置里关掉后，之后新开的会话不再带 mod，与原来完全一样；已经开着的会话要重开才变（mod 只能在启动时带上）。
 * 启动前不查 Claude Code 的版本（查要起进程，会拖慢打开）：mod 自己在会话里问版本，不够新就照原样画，
 * 最低版本见 mod 的 `fold.js` 里的 `MIN_ENGINE`。更旧的、不加载 mod 的版本（2.1.286 之前）带上也只是被忽略。
 *
 * 同一个 mod 也单独发布给不用 imux 的人装（同名 `imux-tool-fold`，代码各自维护）。在 imux 启动的会话里只用 imux 自带的这份：
 * - 开着折叠：`--plugin-dir` 带的先加载，同名的已安装版本 Claude Code 不再加载；万一装的那份排在前面（组织统一下发的），
 *   它看到 [OWNER_ENV]=on 会照常折叠，用 [TEXTS_ENV] 的文案，不重复加命令说明的语言要求；
 * - 关了折叠：不带自己的，已安装的会被加载，靠 [OWNER_ENV]=off 让它什么都不做，开关以 imux 为准。
 * 找不到打包的 mod 时不设变量，用户自己装了的话由那份照常折叠。
 */
class ToolFoldLaunchContributor : TerminalLaunchContributor {
    override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution =
        toolFoldLaunch(agentType.toolFolding, ImuxSettings.getInstance().state.toolCallDisplay, ::bundledClaudeModDir) {
            toolFoldTexts(folding = agentType.toolFolding)
        }
}

internal const val TOOL_FOLD_MOD = "imux-tool-fold"

/**
 * imux 启动的 Claude Code 会话都带上它：`on` 表示带上了自带的 mod，`off` 表示设置里关了折叠。
 * 单独安装的 imux-tool-fold 看到 off 就让位、看到 on 只在 imux 这份被挤掉时顶上，见那边 `register.ts` 开头的约定。
 */
internal const val OWNER_ENV = "IMUX_TOOL_FOLD"
internal const val HIDE_ENV = "IMUX_TOOL_HIDE"

/** mod 读的文案变量（JSON，键见 mod 的 `fold.js` 里的 `DEFAULT_TEXTS`）。 */
internal const val TEXTS_ENV = "IMUX_TOOL_FOLD_TEXTS"

private fun piToolScript(): Path? {
    val path = "scripts/pi-imux-tools.js"
    val (plugin, classes) = pluginScriptRoots()
    return pluginScriptIn(plugin, path) ?: pluginScriptNear(classes, path)
}

internal fun toolFoldLaunch(
    folding: ToolFolding,
    display: ToolCallDisplay,
    modDir: (String) -> Path?,
    piScript: () -> Path? = ::piToolScript,
    texts: () -> String,
): TerminalLaunchContribution {
    val hide = display == ToolCallDisplay.HIDE
    return when (folding) {
        ToolFolding.CLAUDE_MOD -> if (display == ToolCallDisplay.ORIGINAL) TerminalLaunchContribution(environment = mapOf(OWNER_ENV to "off")) else modDir(TOOL_FOLD_MOD)
            ?.let {
                TerminalLaunchContribution(
                    environment = mapOf(
                        OWNER_ENV to "on",
                        HIDE_ENV to if (hide) "on" else "off",
                        TEXTS_ENV to texts(),
                    ),
                    // 折叠后终端命令那一行写的是模型现写的用途说明：要求它按界面语言写，不然中文界面里满屏英文。
                    guidance = setOf(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE),
                    claudePluginDirs = listOf(it),
                )
            }
            ?: TerminalLaunchContribution()
        ToolFolding.PI_RENDERER -> {
            val script = if (display == ToolCallDisplay.ORIGINAL) null else piScript()
            if (script == null) TerminalLaunchContribution() else TerminalLaunchContribution(
                piExtensions = listOf(script),
                environment = mapOf("IMUX_PI_TOOL_DISPLAY" to if (hide) "hide" else "fold", TEXTS_ENV to texts()),
            )
        }
        ToolFolding.BUILT_IN -> if (display != ToolCallDisplay.ORIGINAL) {
            TerminalLaunchContribution(environment = mapOf("IMUX_FREEHAND_TOOL_DISPLAY" to if (hide) "hide" else "fold",
                TEXTS_ENV to texts()))
        } else TerminalLaunchContribution()
        ToolFolding.CODEX_SERVER -> TerminalLaunchContribution()
    }
}

/** mod 的文案，按 imux 界面语言；数字的位置写成 mod 认的 `{n}`。 */
internal fun toolFoldTexts(language: PluginLanguage? = null, folding: ToolFolding = ToolFolding.CLAUDE_MOD): String {
    fun text(key: String, vararg params: Any) =
        if (language == null) ImuxBundle.message(key, *params) else ImuxBundle.message(language, key, *params)
    return JsonObject().apply {
        addProperty("failed", text("toolFold.failed"))
        addProperty("exitCode", text("toolFold.exitCode", "{n}"))
        addProperty("interrupted", text("toolFold.interrupted"))
        addProperty("background", text("toolFold.background"))
        addProperty("timedOut", text("toolFold.timedOut"))
        if (folding == ToolFolding.BUILT_IN) addProperty("timeout", text("toolFold.timeout"))
    }.toString()
}
