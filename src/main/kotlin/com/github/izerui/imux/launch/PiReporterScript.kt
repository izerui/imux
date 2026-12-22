package com.github.izerui.imux.launch

import com.github.izerui.imux.shell.ShellDialect
import com.intellij.openapi.application.PathManager
import java.nio.file.Files
import java.nio.file.Path

/** 打包时放进插件目录的上报脚本，见 build.gradle.kts 的 prepareSandbox 配置。 */
private const val SCRIPT_RELATIVE_PATH = "scripts/pi-imux-reporter.js"
// 必须是 .js：pi 只对 .js 扩展把 `import "@earendil-works/pi-coding-agent"` 指到它自己（.mjs 走 Node 原生加载、找不到包），
// 扩展靠这个读 pi 的版本决定分不分组；改成 .mjs 不报错，只会悄悄一律整组直接给（PiIdeaMcpBehaviorTest 钉住）。
private const val IDEA_MCP_SCRIPT_RELATIVE_PATH = "scripts/pi-imux-idea-mcp.js"
private const val PLUGIN_MCP_SCRIPT_RELATIVE_PATH = "scripts/pi-imux-mcp.js"
private const val SESSION_GUIDANCE_SCRIPT_RELATIVE_PATH = "scripts/pi-imux-session-guidance.js"
internal const val PLUGIN_DIRECTORY_NAME = "imux"

private object PiReporterScriptLocation

/**
 * 插件目录下某个随包脚本的绝对路径；目录未知或文件不存在时返回 null。
 *
 * 脚本名做成参数而不是各写一份：向上找三层父目录那一段是这里唯一微妙的地方
 * （见 [pluginScriptNear]），复制一份就多一处会各自漂移的实现。
 */
internal fun pluginScriptIn(
    pluginPath: Path?,
    relativePath: String,
): Path? {
    val script = pluginPath?.resolve(relativePath) ?: return null
    return script.takeIf { Files.isRegularFile(it) }
}

/** 从插件 classpath 项（通常是 `<plugin>/lib/imux-*.jar`）向上定位脚本。 */
internal fun pluginScriptNear(
    classPathEntry: Path?,
    relativePath: String,
): Path? =
    generateSequence(classPathEntry) { it.parent }
        .take(3)
        .mapNotNull { pluginScriptIn(it, relativePath) }
        .firstOrNull()

/**
 * 上报脚本的绝对路径；插件目录未知或文件不存在时返回 null。
 *
 * 返回 null 时调用方必须**不加** `-e` 参数：把一个不存在的路径拼进命令行，
 * pi 会因加载不到扩展而启动异常，代价是整个会话起不来——
 * 而少了上报只是标签页不自动跟随，退回本功能上线前的行为。
 */
internal fun piReporterScriptIn(pluginPath: Path?): Path? = pluginScriptIn(pluginPath, SCRIPT_RELATIVE_PATH)

/** 从插件 classpath 项（通常是 `<plugin>/lib/imux-*.jar`）向上定位脚本。 */
internal fun piReporterScriptNear(classPathEntry: Path?): Path? = pluginScriptNear(classPathEntry, SCRIPT_RELATIVE_PATH)

internal fun piIdeaMcpScriptIn(pluginPath: Path?): Path? = pluginScriptIn(pluginPath, IDEA_MCP_SCRIPT_RELATIVE_PATH)

internal fun piIdeaMcpScriptNear(classPathEntry: Path?): Path? = pluginScriptNear(classPathEntry, IDEA_MCP_SCRIPT_RELATIVE_PATH)

internal fun locatePiReporterScript(
    pluginPath: Path?,
    classPathEntry: Path?,
): Path? = piReporterScriptIn(pluginPath) ?: piReporterScriptNear(classPathEntry)

internal fun locatePiIdeaMcpScript(
    pluginPath: Path?,
    classPathEntry: Path?,
): Path? = piIdeaMcpScriptIn(pluginPath) ?: piIdeaMcpScriptNear(classPathEntry)

/**
 * 生产入口：优先使用平台公开的插件目录；code source 仅作为非 IDE 环境的降级路径。
 *
 * runIde 会从构建输出加载插件类，class code source 不在 sandbox 插件目录下；只靠它定位
 * 会让脚本明明已被 PrepareSandboxTask 复制，却仍静默漏掉 `-e`。Gradle 构建的插件根目录
 * 名固定为项目名 `imux`，正式安装与 runIde 沙箱均为 `<plugins>/imux`。
 */
internal fun piReporterScript(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    return locatePiReporterScript(pluginPath, classPathEntry)
}

internal fun piIdeaMcpScript(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    return locatePiIdeaMcpScript(pluginPath, classPathEntry)
}

internal fun piSessionGuidanceScriptIn(pluginPath: Path?): Path? = pluginScriptIn(pluginPath, SESSION_GUIDANCE_SCRIPT_RELATIVE_PATH)

/** 会话引导（「修问题先找根因」「最终回复说人话」）的 pi 扩展；缺失时调用方不加 `-e`，只少这段引导。 */
internal fun piSessionGuidanceScript(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    return piSessionGuidanceScriptIn(pluginPath) ?: pluginScriptNear(classPathEntry, SESSION_GUIDANCE_SCRIPT_RELATIVE_PATH)
}

/** 注册插件内置 MCP 服务（imux_mobile、imux_session）的 Pi 扩展，各服务共用一份。 */
internal fun piPluginMcpScript(): Path? {
    val (pluginPath, classPathEntry) = pluginScriptRoots()
    return pluginScriptIn(pluginPath, PLUGIN_MCP_SCRIPT_RELATIVE_PATH) ?: pluginScriptNear(classPathEntry, PLUGIN_MCP_SCRIPT_RELATIVE_PATH)
}

internal fun pluginScriptRoots(): Pair<Path?, Path?> {
    val pluginPath =
        runCatching {
            PathManager.getPluginsDir().resolve(PLUGIN_DIRECTORY_NAME)
        }.getOrNull()

    val classPathEntry =
        runCatching {
            val location =
                PiReporterScriptLocation::class.java.protectionDomain.codeSource
                    ?.location
            location?.toURI()?.let(Path::of)
        }.getOrNull()
    return pluginPath to classPathEntry
}

internal fun capabilityScript(dialect: ShellDialect): Path? {
    val relative = if (dialect == ShellDialect.POSIX) "scripts/cli-help.sh" else "scripts/cli-help.ps1"
    val (plugin, classes) = pluginScriptRoots()
    return pluginScriptIn(plugin, relative) ?: pluginScriptNear(classes, relative)
}
