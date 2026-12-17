package com.github.izerui.imux.keepalive

import com.github.izerui.imux.launch.pluginScriptRoots
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.AgentHomes
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.github.izerui.imux.terminal.TerminalLaunchContributor
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path

/**
 * 支持保温的智能体启动时带上它的续问器（Claude Code 是 `--plugin-dir` 加载的 mod），各家怎么带见 [KeepaliveFormat]。
 * 用户自己装了别的保温插件时不带，免得两边一起续。不支持保温的智能体什么都不加。
 *
 * 续问器和 imux 的通道复用会话工具已经注入的 IMUX_SESSION_URL、IMUX_SESSION_TOKEN，这里不另加环境变量。
 */
class CacheKeepaliveLaunchContributor : TerminalLaunchContributor {
    override suspend fun prepare(project: Project, tabId: String, agentType: AgentType): TerminalLaunchContribution {
        val format = KeepaliveFormat.forAgent(agentType) ?: return TerminalLaunchContribution()
        val warmer = format.otherWarmer(AgentHomes.current(), project.basePath)
        if (project.isDisposed) return format.warmerLaunch(warmer) {}
        // 保温跟着这次启动走：状态重置，并记下这次有没有别的保温插件（有就置灰写明「检测到 cache-warmer，保温由它负责」）。
        val service = CacheKeepaliveService.getInstance(project)
        service.launched(tabId, agentType, warmer)
        // 终端结束或关标签时（imux 关标签即结束进程）释放：这个标签的保温状态整个删掉。
        return format.warmerLaunch(warmer) { service.closed(tabId) }
    }
}

/** Claude 会话要带上的 mod 目录：找得到打包的 mod、没有别的保温插件时才带。 */
internal fun keepaliveModDirs(modDir: Path?, otherWarmer: String?): List<Path> =
    if (modDir != null && otherWarmer == null) listOf(modDir) else emptyList()

private const val MOD_RELATIVE_PATH = "claude-mods/imux-cache-keepalive"

/** 插件目录下打包的 mod（PrepareSandbox 从 `src/main/claude-mods` 复制）；找不到返回 null，调用方不加 `--plugin-dir`。 */
internal fun keepaliveModDir(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    fun under(root: Path?) = root?.resolve(MOD_RELATIVE_PATH)?.takeIf { Files.isRegularFile(it.resolve("hooks/register.ts")) }
    return under(pluginPath) ?: generateSequence(classPathEntry) { it.parent }.take(3).firstNotNullOfOrNull(::under)
}
