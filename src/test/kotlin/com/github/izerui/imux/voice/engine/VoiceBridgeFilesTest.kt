package com.github.izerui.imux.voice.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VoiceBridgeFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val resourceFiles =
        listOf(
            "voice-bridge.mjs",
            "node_modules/node-gyp-build/index.js",
            "node_modules/node-gyp-build/node-gyp-build.js",
            "node_modules/node-gyp-build/package.json",
        )

    private fun readerFor(content: (String) -> ByteArray): VoiceResourceReader =
        object : VoiceResourceReader {
            override fun read(relativePath: String): ByteArray? =
                if (relativePath in resourceFiles) content(relativePath) else null
        }

    @Test
    fun `首次释放写出脚本与 node-gyp-build 并返回脚本路径和 NODE_PATH`() {
        val dest = tmp.root
        val files = VoiceBridgeFiles(dest, readerFor { "$it-v1".toByteArray() })
        val layout = files.ensure().getOrThrow()

        assertTrue(layout.script.exists())
        assertEquals(File(dest, "bridge/voice-bridge.mjs").absolutePath, layout.script.absolutePath)
        // NODE_PATH 指向释放目录的 node_modules，使桥里的裸 require('node-gyp-build') 可解析
        assertEquals(File(dest, "bridge/node_modules").absolutePath, layout.nodeModulesRoot)
        assertTrue(File(dest, "bridge/node_modules/node-gyp-build/node-gyp-build.js").exists())
    }

    @Test
    fun `资源内容不变时第二次释放保持幂等`() {
        val files = VoiceBridgeFiles(tmp.root, readerFor { "$it-v1".toByteArray() })
        val first = files.ensure().getOrThrow()
        val mtime = first.script.lastModified()
        val second = files.ensure().getOrThrow()
        assertEquals(first.script.absolutePath, second.script.absolutePath)
        assertEquals(mtime, second.script.lastModified())
    }

    @Test
    fun `每个必需文件被删掉后再次释放都会补回`() {
        val files = VoiceBridgeFiles(tmp.root, readerFor { "$it-v1".toByteArray() })
        files.ensure().getOrThrow()
        for (path in resourceFiles) {
            val target = File(tmp.root, "bridge/$path")
            assertTrue(target.delete())
            files.ensure().getOrThrow()
            assertTrue("$path 应被补回", target.isFile)
            assertEquals("$path-v1", target.readText())
        }
    }

    @Test
    fun `node_modules 整个目录被删掉后再次释放会补回`() {
        val files = VoiceBridgeFiles(tmp.root, readerFor { "$it-v1".toByteArray() })
        files.ensure().getOrThrow()
        assertTrue(File(tmp.root, "bridge/node_modules").deleteRecursively())
        files.ensure().getOrThrow()
        assertTrue(File(tmp.root, "bridge/node_modules/node-gyp-build/node-gyp-build.js").isFile)
    }

    @Test
    fun `资源内容变化后重新释放覆盖旧文件`() {
        var suffix = "v1"
        val files = VoiceBridgeFiles(tmp.root, readerFor { "$it-$suffix".toByteArray() })
        val first = files.ensure().getOrThrow()
        assertEquals("voice-bridge.mjs-v1", first.script.readText())
        suffix = "v2"
        val second = files.ensure().getOrThrow()
        assertEquals("voice-bridge.mjs-v2", second.script.readText())
    }

    @Test
    fun `资源缺失时返回失败而不是抛异常`() {
        val files =
            VoiceBridgeFiles(tmp.root, object : VoiceResourceReader {
                override fun read(relativePath: String): ByteArray? = null
            })
        val result = files.ensure()
        assertTrue(result.isFailure)
    }
}
