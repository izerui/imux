package com.github.izerui.imux.voice

import java.io.File
import java.util.concurrent.TimeUnit

/** node 可执行文件及其版本（已去掉前导 v）。 */
data class NodeExecutable(val path: String, val version: String?)

/**
 * 在用户机器上找可用于启动语音桥的 node。
 *
 * 三个 CLI（Claude Code/Codex/Pi）都依赖 node，但 node 常由版本管理器安装、不在插件进程继承的 PATH 里，
 * 所以除了 PATH 还要覆盖 Homebrew 与 nvm/fnm/mise/volta 的常见布局。文件系统访问全部可注入，便于测试。
 */
class NodeRuntimeDetector(
    private val pathEnv: String? = System.getenv("PATH"),
    private val home: String = System.getProperty("user.home"),
    private val isExecutable: (String) -> Boolean = { File(it).canExecute() },
    private val runVersion: (String) -> String? = ::defaultRunVersion,
) {
    fun detect(configured: String): NodeExecutable? {
        val candidates = buildList {
            if (configured.isNotBlank()) add(configured)
            pathEnv?.split(File.pathSeparator)?.filter { it.isNotBlank() }?.forEach { add("$it/node") }
            add("$home/opt/homebrew/bin/node")
            add("/usr/local/bin/node")
            // nvm/fnm/mise 一个管理器下可能有多个版本，glob 展开后取版本目录排序最靠后的
            addGlob("$home/.nvm/versions/node/*/bin/node")
            add("$home/.volta/bin/node")
            addGlob("$home/.fnm/node-versions/*/installation/bin/node")
            addGlob("$home/.local/share/mise/installs/node/*/bin/node")
        }
        val first = candidates.firstOrNull { it.isNotBlank() && isExecutable(it) } ?: return null
        return NodeExecutable(first, runVersion(first)?.trim()?.removePrefix("v"))
    }

    private fun MutableList<String>.addGlob(pattern: String) {
        // 只支持以 * 为通配的单段 glob，够覆盖版本管理器布局；多版本取字典序最靠后者
        val prefix = pattern.substringBefore("*")
        val suffix = pattern.substringAfter("*")
        val parent = File(prefix.substringBeforeLast('/', prefix))
        val namePrefix = prefix.substringAfterLast('/')
        val matched =
            parent
                .listFiles { f -> f.isDirectory && f.name.startsWith(namePrefix.removeSuffix("")) }
                ?.map { File(it, suffix.trimStart('/')).absolutePath }
                ?.filter { isExecutable(it) }
                ?.sortedDescending()
                .orEmpty()
        if (matched.isNotEmpty()) add(matched.first())
    }

    companion object {
        /** 真跑 `node -v`；超时或异常返回 null，不把探测失败抛给调用方。 */
        fun defaultRunVersion(bin: String): String? =
            try {
                val p = ProcessBuilder(bin, "-v").redirectErrorStream(true).start()
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    null
                } else {
                    p.inputStream.bufferedReader().readText().trim().takeIf { p.exitValue() == 0 }
                }
            } catch (_: Exception) {
                null
            }
    }
}
