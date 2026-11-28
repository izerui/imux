package com.github.izerui.imux.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NodeRuntimeDetectorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** 在临时目录里造一个可执行的假 node，返回其绝对路径。 */
    private fun fakeNode(dir: File, name: String = "node"): String {
        dir.mkdirs()
        val f = File(dir, name)
        f.writeText("#!/bin/sh\necho v22.22.0\n")
        f.setExecutable(true)
        return f.absolutePath
    }

    private fun detector(
        home: File = tmp.root,
        pathEnv: String? = null,
    ) = NodeRuntimeDetector(
        pathEnv = pathEnv,
        home = home.absolutePath,
        runVersion = { "v22.22.0" },
    )

    @Test
    fun `配置的路径可执行时优先用配置的路径`() {
        val configured = fakeNode(File(tmp.root, "custom-bin"))
        val pathNode = fakeNode(File(tmp.root, "path-bin"))
        val d = detector(pathEnv = File(pathNode).parentFile.absolutePath)
        assertEquals(configured, d.detect(configured)?.path)
    }

    @Test
    fun `PATH 中存在 node 时取 PATH 中的第一个`() {
        val first = File(tmp.root, "a-bin").also { fakeNode(it) }
        File(tmp.root, "b-bin").also { fakeNode(it) }
        val d = detector(pathEnv = "${first.absolutePath}:${File(tmp.root, "b-bin").absolutePath}")
        assertEquals(File(first, "node").absolutePath, d.detect("")?.path)
    }

    @Test
    fun `PATH 没有时从 nvm 版本目录找到 node`() {
        val node = fakeNode(File(tmp.root, ".nvm/versions/node/v22.22.0/bin"))
        val d = detector(pathEnv = "/nonexistent-path")
        assertEquals(node, d.detect("")?.path)
    }

    @Test
    fun `PATH 没有时从 Homebrew 路径找到 node`() {
        // Apple 芯片 Homebrew：<home>/opt/homebrew/bin/node
        val node = fakeNode(File(tmp.root, "opt/homebrew/bin"))
        val d = detector(pathEnv = "/nonexistent-path")
        assertEquals(node, d.detect("")?.path)
    }

    @Test
    fun `任何地方都没有时返回 null`() {
        val d = detector(pathEnv = "/nonexistent-path")
        assertNull(d.detect(""))
    }

    @Test
    fun `配置路径不存在时回退到 PATH`() {
        val pathNode = fakeNode(File(tmp.root, "path-bin"))
        val d = detector(pathEnv = File(pathNode).parentFile.absolutePath)
        assertEquals(pathNode, d.detect(File(tmp.root, "missing/node").absolutePath)?.path)
    }

    @Test
    fun `nvm 与 Homebrew 两个分支各自只命中自己的目录布局`() {
        // 只有 nvm 布局
        val nvmNode = fakeNode(File(tmp.root, ".nvm/versions/node/v20.0.0/bin"))
        run {
            val d = detector(pathEnv = "/nonexistent-path")
            assertEquals(nvmNode, d.detect("")?.path)
        }
        // 换一个只有 Homebrew 布局的假 HOME
        val brewHome = tmp.newFolder("brew-home")
        val brewNode = fakeNode(File(brewHome, "opt/homebrew/bin"))
        run {
            val d = detector(home = brewHome, pathEnv = "/nonexistent-path")
            assertEquals(brewNode, d.detect("")?.path)
        }
    }

    @Test
    fun `检测结果带出版本号`() {
        val node = fakeNode(File(tmp.root, "bin"))
        val d = detector(pathEnv = File(node).parentFile.absolutePath)
        assertEquals("22.22.0", d.detect("")?.version)
    }
}
