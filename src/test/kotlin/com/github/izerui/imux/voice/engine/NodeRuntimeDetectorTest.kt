package com.github.izerui.imux.voice.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 全部用内存里的假文件系统：Homebrew、Program Files 是绝对路径，直接读真盘的话
 * 开发机上装了 node 就会让「找不到」类用例误绿或误红。
 */
class NodeRuntimeDetectorTest {
    private class FakeFs(vararg executables: String, private val dirs: Map<String, List<String>> = emptyMap()) {
        val files = executables.toSet()
        val probed = mutableListOf<String>()

        fun isExecutable(path: String): Boolean {
            probed += path
            return path in files
        }

        fun list(dir: String): List<String> = dirs[dir].orEmpty()
    }

    private fun detector(
        fs: FakeFs,
        pathEnv: String? = null,
        home: String = "/Users/me",
        windows: Boolean = false,
        env: Map<String, String> = emptyMap(),
    ) = NodeRuntimeDetector(
        pathEnv = pathEnv,
        home = home,
        windows = windows,
        env = { env[it] },
        isExecutable = fs::isExecutable,
        listDirs = fs::list,
        runVersion = { "v22.22.0" },
    )

    @Test
    fun `配置的路径可执行时优先用配置的路径`() {
        val fs = FakeFs("/custom/node", "/usr/bin/node")
        assertEquals("/custom/node", detector(fs, pathEnv = "/usr/bin").detect("/custom/node")?.path)
    }

    @Test
    fun `配置路径不存在时回退到 PATH 中的第一个`() {
        val fs = FakeFs("/a/node", "/b/node")
        assertEquals("/a/node", detector(fs, pathEnv = "/a:/b").detect("/missing/node")?.path)
    }

    @Test
    fun `PATH 没有时找 Apple 芯片 Homebrew 的系统级路径而不是用户目录`() {
        val fs = FakeFs("/opt/homebrew/bin/node")
        assertEquals("/opt/homebrew/bin/node", detector(fs, pathEnv = "/nowhere").detect("")?.path)
        assertTrue("不能再拼到用户目录下", fs.probed.none { it == "/Users/me/opt/homebrew/bin/node" })
    }

    @Test
    fun `nvm 多个版本时按版本号取最新而不是按字典序`() {
        val fs =
            FakeFs(
                "/Users/me/.nvm/versions/node/v9.11.2/bin/node",
                "/Users/me/.nvm/versions/node/v22.1.0/bin/node",
                dirs = mapOf("/Users/me/.nvm/versions/node" to listOf("v9.11.2", "v22.1.0")),
            )
        assertEquals("/Users/me/.nvm/versions/node/v22.1.0/bin/node", detector(fs, pathEnv = "/nowhere").detect("")?.path)
    }

    @Test
    fun `Windows 在 PATH 里找 node_exe 并用分号分隔`() {
        val fs = FakeFs("C:\\tools\\node.exe")
        val d = detector(fs, pathEnv = "C:\\Windows;C:\\tools", home = "C:\\Users\\me", windows = true)
        assertEquals("C:\\tools\\node.exe", d.detect("")?.path)
    }

    @Test
    fun `Windows 的 PATH 没有时找 Program Files 下的官方安装`() {
        val fs = FakeFs("C:\\Program Files\\nodejs\\node.exe")
        val d =
            detector(
                fs,
                pathEnv = "C:\\Windows",
                home = "C:\\Users\\me",
                windows = true,
                env = mapOf("ProgramFiles" to "C:\\Program Files"),
            )
        assertEquals("C:\\Program Files\\nodejs\\node.exe", d.detect("")?.path)
    }

    @Test
    fun `任何地方都没有时返回 null`() {
        assertNull(detector(FakeFs(), pathEnv = "/nowhere").detect(""))
    }

    @Test
    fun `检测结果带出去掉前缀 v 的版本号`() {
        val fs = FakeFs("/usr/bin/node")
        assertEquals("22.22.0", detector(fs, pathEnv = "/usr/bin").detect("")?.version)
    }
}
