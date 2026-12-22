package com.github.izerui.imux.launch

import java.nio.file.Files
import java.nio.file.Path

/**
 * 随插件打包的 Claude Code mod 目录（PrepareSandbox 从 `src/main/claude-mods/<name>` 复制到插件目录的 `claude-mods/<name>`）。
 * 先找已安装插件的目录，再找类路径附近（沙箱、测试）；找不到返回 null，调用方不加 `--plugin-dir`。
 */
internal fun bundledClaudeModDir(name: String): Path? {
    val relative = "claude-mods/$name"
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    fun under(root: Path?) = root?.resolve(relative)?.takeIf { Files.isRegularFile(it.resolve("hooks/register.ts")) }
    return under(pluginPath) ?: generateSequence(classPathEntry) { it.parent }.take(3).firstNotNullOfOrNull(::under)
}
