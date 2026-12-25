package com.github.izerui.imux.fold

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.launch.bundledClaudeModDir
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.ToolFolding
import com.github.izerui.imux.settings.GuidanceCapability
import com.github.izerui.imux.settings.ImuxSettings
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.github.izerui.imux.terminal.TerminalLaunchContributor
import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * 参照 Freehand 折叠工具调用：每次调用从开始到做完只占一行（有用途说明的终端命令多一行缩进的命令），连着的几次用树形连线串起来，输出不显示，ctrl+o 看全部。
 * 各家怎么做看 [AgentType.toolFolding]：Claude Code 启动时用 `--plugin-dir` 带上打包的 mod（`src/main/claude-mods/imux-tool-fold`），
 * 文案按 imux 界面语言放进 [TEXTS_ENV]，并要求模型按界面语言写终端命令的用途说明（[GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE]）；
 * CLI 自己会折叠的、没法折叠的什么都不加。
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
        toolFoldLaunch(agentType.toolFolding, ImuxSettings.getInstance().state.foldToolCalls, ::bundledClaudeModDir) { toolFoldTexts() }
}

internal const val TOOL_FOLD_MOD = "imux-tool-fold"

/**
 * imux 启动的 Claude Code 会话都带上它：`on` 表示带上了自带的 mod，`off` 表示设置里关了折叠。
 * 单独安装的 imux-tool-fold 看到 off 就让位、看到 on 只在 imux 这份被挤掉时顶上，见那边 `register.ts` 开头的约定。
 */
internal const val OWNER_ENV = "IMUX_TOOL_FOLD"

/** mod 读的文案变量（JSON，键见 mod 的 `fold.js` 里的 `DEFAULT_TEXTS`）。 */
internal const val TEXTS_ENV = "IMUX_TOOL_FOLD_TEXTS"

/**
 * 这次启动要带的东西。只看这家靠 imux 的 mod 折叠的（Claude Code）：
 * 开着且找得到打包的 mod 时，带上 mod 目录、文案、命令说明的语言要求和 [OWNER_ENV]=on；
 * 关着时只带 [OWNER_ENV]=off，让用户单独装的那份也不折叠；开着却找不到打包的 mod 时什么都不加。其他家什么都不加。
 */
internal fun toolFoldLaunch(
    folding: ToolFolding,
    enabled: Boolean,
    modDir: (String) -> Path?,
    texts: () -> String,
): TerminalLaunchContribution {
    return when (folding) {
        ToolFolding.CLAUDE_MOD -> if (!enabled) TerminalLaunchContribution(environment = mapOf(OWNER_ENV to "off")) else modDir(TOOL_FOLD_MOD)
            ?.let {
                TerminalLaunchContribution(
                    environment = mapOf(OWNER_ENV to "on", TEXTS_ENV to texts()),
                    // 折叠后终端命令那一行写的是模型现写的用途说明：要求它按界面语言写，不然中文界面里满屏英文。
                    guidance = setOf(GuidanceCapability.TOOL_DESCRIPTION_LANGUAGE),
                    claudePluginDirs = listOf(it),
                )
            }
            ?: TerminalLaunchContribution()
        ToolFolding.BUILT_IN, ToolFolding.NONE -> TerminalLaunchContribution()
    }
}

/** mod 的文案，按 imux 界面语言；数字的位置写成 mod 认的 `{n}`。 */
internal fun toolFoldTexts(language: PluginLanguage? = null): String {
    fun text(key: String, vararg params: Any) =
        if (language == null) ImuxBundle.message(key, *params) else ImuxBundle.message(language, key, *params)
    return JsonObject().apply {
        addProperty("failed", text("toolFold.failed"))
        addProperty("exitCode", text("toolFold.exitCode", "{n}"))
        addProperty("interrupted", text("toolFold.interrupted"))
        addProperty("background", text("toolFold.background"))
        addProperty("timedOut", text("toolFold.timedOut"))
    }.toString()
}
