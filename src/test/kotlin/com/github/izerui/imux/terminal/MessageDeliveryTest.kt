package com.github.izerui.imux.terminal

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.model.MessageDelivery
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

/**
 * 不经输入框投递消息（结对意见、会话传话、手机发来的话、先聊再做的结论）：收件箱什么时候收、Codex 的排队命令、启动时带什么。
 * 失败时用户看到的是：本该单独送达的消息又和输入框里的草稿拼在一起发出去，或者消息被取走了却没交给 CLI。
 */
class MessageDeliveryTest {
    private var clock = 1_000L
    private val inbox = SessionInbox { clock }

    @Test
    fun `收件端从没来取过信时不收，调用方照旧粘贴`() {
        assertFalse(inbox.offer("tab", "你好"))
    }

    @Test
    fun `收件端正在等信时收下，等着的那一次立刻带走`() = runBlocking {
        val waiting = async { inbox.poll("tab", waitMillis = 5_000) }
        while (!inbox.attached("tab")) yield()
        assertTrue(inbox.offer("tab", "第一条"))
        assertEquals(listOf("第一条"), waiting.await())
    }

    @Test
    fun `取完信不久仍算接上，攒下的几条下一次一起带走，按先后顺序`() = runBlocking {
        assertEquals(emptyList<String>(), inbox.poll("tab", waitMillis = 1))
        clock += SessionInbox.ATTACHED_GRACE_MILLIS
        assertTrue(inbox.offer("tab", "一"))
        assertTrue(inbox.offer("tab", "二"))
        assertEquals(listOf("一", "二"), inbox.poll("tab", waitMillis = 1))
    }

    @Test
    fun `收件端很久没来（CLI 卡住或退出）就不再收`() = runBlocking {
        inbox.poll("tab", waitMillis = 1)
        clock += SessionInbox.ATTACHED_GRACE_MILLIS + 1
        assertFalse(inbox.offer("tab", "晚了"))
    }

    @Test
    fun `标签关了收件箱清掉，之后不收`() = runBlocking {
        inbox.poll("tab", waitMillis = 1)
        inbox.closed("tab")
        assertFalse(inbox.offer("tab", "关了"))
    }

    @Test
    fun `斜杠命令和感叹号开头的话按打字的意思执行，不走收件接口`() {
        assertTrue(typedCommand("/compact"))
        assertTrue(typedCommand("  /review"))
        assertTrue(typedCommand("!ls"))
        assertFalse(typedCommand("看一下 /tmp 下的文件"))
        assertFalse(typedCommand("【副驾驶审查意见】"))
    }

    @Test
    fun `Codex 排队命令退出码为 0 算送进去，命令里带着会话编号和原样的正文`() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val queue = CodexQueue(run = { commands += it; QueueRun(0, "") }, shell = { "/bin/zsh" })
        assertTrue(queue.send("019b-thread", "它说 \"好\"\n第二行"))
        val script = commands.single().last()
        assertEquals("codex queue --thread '019b-thread' --message '它说 \"好\"\n第二行'", script)
    }

    @Test
    fun `Codex 排队命令失败时改为粘贴，下次照样先试排队`() = runBlocking {
        var runs = 0
        val queue = CodexQueue(run = { runs++; QueueRun(1, "Error: no rollout found for thread id") }, shell = { "/bin/zsh" })
        assertFalse(queue.send("id", "a"))
        assertFalse(queue.send("id", "b"))
        assertEquals(2, runs)
    }

    @Test
    fun `旧版 Codex 不认得 queue 时记下来，之后不再起进程直接粘贴`() = runBlocking {
        var runs = 0
        val queue = CodexQueue(run = { runs++; QueueRun(2, "error: unrecognized subcommand 'queue'") }, shell = { "/bin/zsh" })
        assertFalse(queue.send("id", "a"))
        assertFalse(queue.send("id", "b"))
        assertEquals(1, runs)
    }

    @Test
    fun `Codex 排队命令起不来时改为粘贴`() = runBlocking {
        val queue = CodexQueue(run = { throw java.io.IOException("no shell") }, shell = { "/bin/zsh" })
        assertFalse(queue.send("id", "a"))
    }

    @Test
    fun `PowerShell 下正文里的双引号按原生参数规则包好`() = runBlocking {
        val commands = mutableListOf<List<String>>()
        val queue = CodexQueue(run = { commands += it; QueueRun(0, "") }, shell = { "pwsh" })
        queue.send("id", "说 \"好\"")
        val script = commands.single().last()
        assertTrue(script, script.startsWith("codex queue --thread 'id' --message \$("))
        assertTrue(script, script.contains("PSNativeCommandArgumentPassing"))
    }

    @Test
    fun `启动时各家带的东西：Claude 带收件 mod，Freehand 带开关变量，Pi 与 Codex 什么都不加`() {
        val mod = Path.of("/plugin/claude-mods/imux-inbox")
        val asked = mutableListOf<String>()
        val claude = messageInboxLaunch(MessageDelivery.CLAUDE_MOD) { asked += it; mod }
        assertEquals(listOf(mod), claude.claudePluginDirs)
        assertEquals(listOf(INBOX_MOD), asked)
        assertEquals(mapOf(FREEHAND_INBOX_ENV to "1"), messageInboxLaunch(MessageDelivery.FREEHAND_INJECTION) { null }.environment)
        for (delivery in listOf(MessageDelivery.PI_EXTENSION, MessageDelivery.CODEX_QUEUE)) {
            val launch = messageInboxLaunch(delivery) { mod }
            assertTrue(delivery.name, launch.claudePluginDirs.isEmpty() && launch.environment.isEmpty())
        }
    }

    @Test
    fun `找不到打包的 Claude mod 时什么都不加，照旧粘贴`() {
        val launch = messageInboxLaunch(MessageDelivery.CLAUDE_MOD) { null }
        assertTrue(launch.claudePluginDirs.isEmpty())
        assertNull(launch.environment[FREEHAND_INBOX_ENV])
    }

    @Test
    fun `四家各自的投递方式`() {
        assertEquals(MessageDelivery.CLAUDE_MOD, AgentType.CLAUDE.messageDelivery)
        assertEquals(MessageDelivery.CODEX_QUEUE, AgentType.CODEX.messageDelivery)
        assertEquals(MessageDelivery.PI_EXTENSION, AgentType.PI.messageDelivery)
        assertEquals(MessageDelivery.FREEHAND_INJECTION, AgentType.FREEHAND.messageDelivery)
    }
}
