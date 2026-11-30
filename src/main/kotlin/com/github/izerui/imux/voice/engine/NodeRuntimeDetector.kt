package com.github.izerui.imux.voice.engine

import java.io.File
import java.util.concurrent.TimeUnit

/** node 可执行文件及其版本（已去掉前导 v）。 */
data class NodeExecutable(val path: String, val version: String?)

/**
 * 在用户机器上找可用于启动语音桥的 node。
 *
 * node 常由版本管理器安装、不在 IDE 进程继承的 PATH 里（从 Dock 启动的 IDE 尤其如此），
 * 所以除了 PATH 还要覆盖 Homebrew、nvm/fnm/mise/volta 与 Windows 的常见安装位置。
 * 文件系统与平台全部可注入，便于测试。
 */
class NodeRuntimeDetector(
    private val pathEnv: String? = System.getenv("PATH"),
    private val home: String = System.getProperty("user.home"),
    private val windows: Boolean = System.getProperty("os.name").lowercase().contains("win"),
    private val env: (String) -> String? = System::getenv,
    private val isExecutable: (String) -> Boolean = { File(it).let { f -> f.isFile && f.canExecute() } },
    private val listDirs: (String) -> List<String> = { dir -> File(dir).listFiles { f -> f.isDirectory }?.map { it.name }.orEmpty() },
    private val runVersion: (String) -> String? = ::defaultRunVersion,
) {
    fun detect(configured: String): NodeExecutable? {
        val first = candidates(configured.trim()).firstOrNull { isExecutable(it) } ?: return null
        return NodeExecutable(first, runVersion(first)?.trim()?.removePrefix("v"))
    }

    private fun candidates(configured: String): List<String> =
        buildList {
            if (configured.isNotEmpty()) add(configured)
            val exe = if (windows) "node.exe" else "node"
            val separator = if (windows) ";" else ":"
            pathEnv?.split(separator)?.filter { it.isNotBlank() }?.forEach { add(join(it, exe)) }
            if (windows) {
                listOfNotNull(env("ProgramFiles"), env("ProgramFiles(x86)")).forEach { add(join(it, "nodejs", exe)) }
                env("APPDATA")?.let { newestVersion(join(it, "nvm"))?.let { dir -> add(join(dir, exe)) } }
                add(join(home, ".volta", "bin", exe))
            } else {
                add("/opt/homebrew/bin/node")
                add("/usr/local/bin/node")
                newestVersion("$home/.nvm/versions/node")?.let { add("$it/bin/node") }
                add("$home/.volta/bin/node")
                newestVersion("$home/.fnm/node-versions")?.let { add("$it/installation/bin/node") }
                newestVersion("$home/.local/share/mise/installs/node")?.let { add("$it/bin/node") }
            }
        }

    /** 版本管理器目录下按语义化版本取最新的一个（v9 < v22），而不是按字典序。 */
    private fun newestVersion(dir: String): String? =
        listDirs(dir)
            .mapNotNull { name -> parseVersion(name)?.let { name to it } }
            .maxWithOrNull { a, b -> compareVersions(a.second, b.second) }
            ?.let { join(dir, it.first) }

    private fun join(vararg parts: String): String = parts.joinToString(if (windows) "\\" else "/") { it.trimEnd('/', '\\') }

    companion object {
        internal fun parseVersion(name: String): List<Int>? =
            name.removePrefix("v").split('.').map { it.toIntOrNull() ?: return null }.takeIf { it.isNotEmpty() }

        internal fun compareVersions(a: List<Int>, b: List<Int>): Int {
            for (i in 0 until maxOf(a.size, b.size)) {
                val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
                if (diff != 0) return diff
            }
            return 0
        }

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
