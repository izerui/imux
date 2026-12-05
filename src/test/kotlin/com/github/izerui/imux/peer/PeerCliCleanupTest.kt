package com.github.izerui.imux.peer

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * 副驾驶审查结束后不能留下东西：审查中起的后台进程（Bash 后台任务、开发服务器）此前在 CLI 先退出后
 * 就找不到了，会一直挂着；用 Claude 当副驾驶时，工具输出过大写下的临时目录也从不清理，越积越多。
 * 单次 agent 早已修过这两处，副驾驶这套此前没跟上。
 */
class PeerCliCleanupTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `CLI 先退出后，它起的后台进程也被结束`() {
        assumeFalse("用 /bin/sh 起后台进程，只在 POSIX 上跑", System.getProperty("os.name").startsWith("Windows"))
        val pidFile = temp.root.toPath().resolve("child.pid")
        // 后台 sleep 在父进程退出后被系统重新托管；父进程多活一会儿，让清理有机会记下它。
        val script = "sleep 60 >/dev/null 2>&1 & echo \$! > '$pidFile'; sleep 1; echo $PEER_OUTPUT_MARKER; echo 完成"
        val output = runPeerCli(AgentType.PI, listOf("/bin/sh", "-c", script), temp.root.toPath(), "", emptyMap(), 10, {}, {})
        assertEquals("完成", output)

        val child = ProcessHandle.of(Files.readString(pidFile).trim().toLong())
        val alive = child.map { handle -> runCatching { handle.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS) }; handle.isAlive }
            .orElse(false)
        assertFalse("审查结束后后台进程仍在运行", alive)
    }

    @Test
    fun `Claude 副驾驶结束后删掉这次调用写下的临时目录，正常保存的会话不动`() {
        assumeFalse("用 /bin/sh 模拟 CLI，只在 POSIX 上跑", System.getProperty("os.name").startsWith("Windows"))
        val id = "0b6f2d8e-1c3a-4e5f-8a9b-1234567890ab"
        val kept = "11111111-2222-3333-4444-555555555555"
        val claudeHome = temp.newFolder("claude").toPath()
        val project = Files.createDirectories(claudeHome.resolve("projects").resolve("-demo"))
        val scratch = Files.createDirectories(project.resolve(id))
        val saved = Files.createDirectories(project.resolve(kept))
        Files.writeString(project.resolve("$kept.jsonl"), "{}")

        val init = """{"type":"system","subtype":"init","session_id":"$id","model":"m"}"""
        val result = """{"type":"result","result":"好","session_id":"$id"}"""
        val script = "echo $PEER_OUTPUT_MARKER; echo '$init'; echo '$result'"
        val output = runPeerCli(
            AgentType.CLAUDE, listOf("/bin/sh", "-c", script), temp.root.toPath(), "", emptyMap(), 10, {}, {},
            claudeHome = { claudeHome },
        )

        assertEquals("好", output)
        assertFalse("这次调用的临时目录应被删除", Files.exists(scratch))
        assertTrue("旁边有会话文件的目录是正常会话，不能动", Files.exists(saved))
    }

    @Test
    fun `解析 Claude 输出时记下会话编号，初始化事件缺失时从结果事件补上`() {
        val fromInit = PeerJsonEventParser(AgentType.CLAUDE) {}
        fromInit.accept("""{"type":"system","subtype":"init","session_id":"a","model":"m"}""")
        fromInit.accept("""{"type":"result","result":"x","session_id":"b"}""")
        assertEquals("a", fromInit.claudeSessionId)

        val fromResult = PeerJsonEventParser(AgentType.CLAUDE) {}
        fromResult.accept("""{"type":"result","result":"x","session_id":"b"}""")
        assertEquals("b", fromResult.claudeSessionId)
    }
}
