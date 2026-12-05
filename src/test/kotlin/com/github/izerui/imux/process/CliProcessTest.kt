package com.github.izerui.imux.process

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * 生成标题、副驾驶审查、一次性调用共用的后台 CLI 运行逻辑。三处各自的错误处理由各自的测试覆盖，
 * 这里钉住公共部分：标记行之前的 shell 噪音跳过、提示词经 stdin 送达或立即关闭、stderr 收集、超时。
 */
class CliProcessTest {
    private fun sh(script: String) = { ProcessBuilder("/bin/sh", "-c", script).start() }

    private val posix = !System.getProperty("os.name").startsWith("Windows")

    @Test
    fun `跳过标记之前的 shell 噪音，提示词经 stdin 送达，退出码与 stderr 如实带回`() {
        assumeFalse(!posix)
        val lines = mutableListOf<String>()
        val outcome = runCliProcess(
            start = sh("echo 欢迎语; echo MARK; cat; echo 出错了 >&2; exit 3"),
            input = "第一行\n第二行\n",
            timeoutSeconds = 10,
            outputMarker = "MARK",
            onLine = { lines += it },
            onTimeout = { IllegalStateException("timeout") },
        )
        assertEquals(listOf("第一行", "第二行"), lines)
        assertEquals(3, outcome.exitCode)
        assertEquals("出错了", outcome.stderr)
        assertTrue(outcome.inputDelivered)
        assertTrue(outcome.outputDrained)
    }

    @Test
    fun `没有提示词时立即关闭 stdin，不设标记时每一行都算`() {
        assumeFalse(!posix)
        val lines = mutableListOf<String>()
        val outcome = runCliProcess(
            start = sh("cat; echo 完"),
            input = null,
            timeoutSeconds = 10,
            outputMarker = null,
            onLine = { lines += it },
            onTimeout = { IllegalStateException("timeout") },
        )
        assertEquals("stdin 已关闭，cat 立即结束", listOf("完"), lines)
        assertEquals(0, outcome.exitCode)
    }

    @Test
    fun `超时抛调用方给的异常，并结束进程`() {
        assumeFalse(!posix)
        var process: Process? = null
        val error = runCatching {
            runCliProcess(
                start = sh("sleep 30"),
                input = null,
                timeoutSeconds = 1,
                outputMarker = null,
                onLine = {},
                onTimeout = { IllegalStateException("超时 ${it}s") },
                onStarted = { process = it.process },
            )
        }.exceptionOrNull()
        assertEquals("超时 1s", error?.message)
        assertFalse("超时后进程已结束", process!!.isAlive)
    }
}
