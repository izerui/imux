package com.github.izerui.imux.turn

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.PiStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant

class TurnWatcherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val started = """{"type":"event_msg","payload":{"type":"task_started"}}"""
    private val done = """{"type":"event_msg","payload":{"type":"task_complete"}}"""
    private val aborted = """{"type":"event_msg","payload":{"type":"turn_aborted"}}"""

    private fun newFile(
        name: String,
        content: String = "",
    ): File = File(tmp.root, name).apply { writeText(content) }

    private fun File.append(line: String) = appendText("$line\n")

    @Test
    fun `普通正文不提前结束监控轮次而真实完成事件仍提醒`() {
        val file = newFile("text-event.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        file.append(started)
        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("s1"), watcher.workingIds())

        file.append("""{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"task_complete"}]}}""")
        assertTrue("正文不触发完成提醒", watcher.poll().isEmpty())
        assertEquals("正文不清除运行标记", setOf("s1"), watcher.workingIds())

        file.append(done)
        assertEquals(listOf("s1"), watcher.poll())
        assertTrue(watcher.workingIds().isEmpty())
        assertTrue("完成只提醒一次", watcher.poll().isEmpty())
    }

    @Test
    fun `启动回溯时正文中的完成关键字不掩盖运行状态`() {
        val text = """{"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"task_complete"}]}}"""
        val file = newFile("history-text-event.jsonl", "$started\n$text\n")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertEquals(setOf("s1"), watcher.workingIds())
        assertTrue("回溯历史不发提醒", watcher.poll().isEmpty())
        file.append(done)
        assertEquals(listOf("s1"), watcher.poll())
    }

    /** 这条最关键：插件启动后，历史会话不该莫名其妙地被标记。 */
    @Test
    fun `开始监控时不因历史内容误报`() {
        val file = newFile("a.jsonl", "$started\n$done\n")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertTrue("历史内容不该触发提醒", watcher.poll().isEmpty())
    }

    @Test
    fun `新追加的完成信号触发提醒`() {
        val file = newFile("b.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        file.append(done)

        assertEquals(listOf("s1"), watcher.poll())
    }

    @Test
    fun `同一次完成只提醒一次`() {
        val file = newFile("c.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        file.append(done)
        watcher.poll()

        assertTrue(watcher.poll().isEmpty())
    }

    @Test
    fun `中断不触发提醒`() {
        val file = newFile("d.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        file.append(aborted)

        assertTrue(watcher.poll().isEmpty())
    }

    @Test
    fun `codex 与 pi 的中断都单独报出，不进提醒列表`() {
        val codex = newFile("abort-codex.jsonl")
        val pi = newFile("abort-pi.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("c1", AgentType.CODEX, codex.toPath())
        watcher.watch("p1", AgentType.PI, pi.toPath())

        codex.append(started)
        pi.append(piUser)
        watcher.poll()
        assertTrue(watcher.abortedInLastPoll().isEmpty())

        codex.append(aborted)
        pi.append(piAborted)
        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("c1", "p1"), watcher.abortedInLastPoll().toSet())

        watcher.poll()
        assertTrue("只报一次", watcher.abortedInLastPoll().isEmpty())
    }

    @Test
    fun `中断后同一批又开了新一轮的不算中断停下`() {
        val file = newFile("abort-restart.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("c1", AgentType.CODEX, file.toPath())
        file.append(started)
        watcher.poll()

        file.append(aborted)
        file.append(started)
        watcher.poll()
        assertTrue(watcher.abortedInLastPoll().isEmpty())
    }

    @Test
    fun `取消监控后不再提醒`() {
        val file = newFile("e.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        watcher.unwatch("s1")

        file.append(started)
        file.append(done)

        assertTrue(watcher.poll().isEmpty())
    }

    @Test
    fun `文件变短时重置而不崩溃`() {
        val file = newFile("f.jsonl", "$started\n$done\n$started\n$done\n")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.writeText("")
        assertTrue(watcher.poll().isEmpty())

        file.append(started)
        file.append(done)
        assertEquals(listOf("s1"), watcher.poll())
    }

    @Test
    fun `文件不存在时不崩溃`() {
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, File(tmp.root, "不存在.jsonl").toPath())

        assertTrue(watcher.poll().isEmpty())
    }

    @Test
    fun `多个会话各自独立`() {
        val a = newFile("g.jsonl")
        val b = newFile("h.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("sa", AgentType.CODEX, a.toPath())
        watcher.watch("sb", AgentType.CODEX, b.toPath())

        a.append(started)
        a.append(done)

        assertEquals(listOf("sa"), watcher.poll())
    }

    @Test
    fun `开始信号到达后计入执行中`() {
        val file = newFile("j.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        assertTrue("刚开始监控时应是空闲", watcher.workingIds(AgentType.CODEX).isEmpty())

        file.append(started)
        watcher.poll()

        assertEquals(setOf("s1"), watcher.workingIds(AgentType.CODEX))
    }

    @Test
    fun `完成信号到达后移出执行中`() {
        val file = newFile("k.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        file.append(done)
        watcher.poll()

        assertTrue(watcher.workingIds(AgentType.CODEX).isEmpty())
    }

    /** 中断与完成对提醒的意义不同，但对「还在不在跑」是一样的：都停了。 */
    @Test
    fun `中断同样移出执行中`() {
        val file = newFile("l.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        file.append(aborted)
        watcher.poll()

        assertTrue(watcher.workingIds(AgentType.CODEX).isEmpty())
    }

    @Test
    fun `取消监控后不再计入执行中`() {
        val file = newFile("m.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        watcher.unwatch("s1")

        assertTrue(watcher.workingIds(AgentType.CODEX).isEmpty())
    }

    @Test
    fun `执行中会话可按 agent 类型筛选`() {
        val codexFile = newFile("n.jsonl")
        val claudeFile = newFile("o.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("codex", AgentType.CODEX, codexFile.toPath())
        watcher.watch("claude", AgentType.CLAUDE, claudeFile.toPath())

        codexFile.append(started)
        claudeFile.append("""{"type":"user","message":{"content":[]}}""")
        watcher.poll()

        assertEquals(setOf("codex"), watcher.workingIds(AgentType.CODEX))
    }

    // 原先这里有一条「claude 会话同样可监控」，断言 claude 的完成也由本类报告。
    // 那正是双通知的来源，已被上面「claude 会话的完成信号不产生提醒」取代。
    // 解析 claude 信号的能力本身仍由 TurnSignalParserTest 覆盖。

    private class FakeClock(
        var now: Instant = Instant.parse("2026-08-04T10:00:00Z"),
    ) : () -> Instant {
        override fun invoke(): Instant = now

        fun advance(seconds: Long) {
            now = now.plusSeconds(seconds)
        }
    }

    @Test
    fun `记录从开始执行到完成的耗时`() {
        val file = newFile("dur.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll() // 进入执行态，记下起点
        clock.advance(42)
        file.append(done)
        watcher.poll() // 完成，结算耗时

        assertEquals(Duration.ofSeconds(42), watcher.lastDuration("s1"))
    }

    @Test
    fun `同一轮内多次轮询不影响起点`() {
        val file = newFile("dur2.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(10)
        watcher.poll() // 无新内容，不该重置起点
        clock.advance(10)
        file.append(done)
        watcher.poll()

        assertEquals(Duration.ofSeconds(20), watcher.lastDuration("s1"))
    }

    @Test
    fun `没跑完过的会话没有耗时`() {
        val file = newFile("dur3.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()

        assertNull(watcher.lastDuration("s1"))
    }

    @Test
    fun `取消监控时一并清掉耗时记录`() {
        val file = newFile("dur4.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(5)
        file.append(done)
        watcher.poll()
        watcher.unwatch("s1")

        assertNull(watcher.lastDuration("s1"))
    }

    @Test
    fun `同批开始并完成时清除上一轮耗时`() {
        val file = newFile("dur5.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(8)
        file.append(done)
        watcher.poll()
        assertEquals(Duration.ofSeconds(8), watcher.lastDuration("s1"))

        file.append(started)
        file.append(done)
        watcher.poll()

        assertNull(watcher.lastDuration("s1"))
    }

    @Test
    fun `同批中止后重新开始会重置耗时起点`() {
        val file = newFile("dur6.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(10)
        file.append(aborted)
        file.append(started)
        watcher.poll()
        clock.advance(5)
        file.append(done)
        watcher.poll()

        assertEquals(Duration.ofSeconds(5), watcher.lastDuration("s1"))
    }

    @Test
    fun `同批完成后重新开始会结算旧轮并记录新起点`() {
        val file = newFile("dur7.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(10)
        file.append(done)
        file.append(started)

        assertEquals(listOf("s1"), watcher.poll())
        assertEquals(Duration.ofSeconds(10), watcher.lastDuration("s1"))

        clock.advance(5)
        file.append(done)
        watcher.poll()

        assertEquals(Duration.ofSeconds(5), watcher.lastDuration("s1"))
    }

    @Test
    fun `一次读取里跨越两轮时，新一轮的起点不丢`() {
        // 轮询间隔 1 秒，而 CLI 完全可能在这 1 秒内跑完一轮又开一轮，
        // 于是同一批新增行里既有完成信号又有开始信号。只看首尾状态就会漏掉新起点。
        val file = newFile("multi.jsonl")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        file.append(started)
        watcher.poll()
        clock.advance(10)

        file.append(done) // 第一轮完成
        file.append(started) // 紧接着第二轮开始
        watcher.poll()

        clock.advance(30)
        file.append(done) // 第二轮完成
        watcher.poll()

        assertEquals(Duration.ofSeconds(30), watcher.lastDuration("s1"))
    }

    // ---- 开始监控时的初始状态 ----
    //
    // 偏移设到文件末尾意味着之前的 task_started 再也读不到。若初始状态硬编码为
    // 空闲，点开一个正在跑的会话就不会亮标记，新建会话的第一轮更是必然不亮——
    // 绑定发生在 CLI 已经开跑之后。因此必须回溯尾部推断出「此刻」的状态。

    @Test
    fun `点开一个正在跑的会话，立刻算执行中`() {
        val file = newFile("running.jsonl", "$started\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertEquals(setOf("s1"), watcher.workingIds(AgentType.CODEX))
    }

    @Test
    fun `点开一个已经跑完的会话，算空闲`() {
        val file = newFile("finished.jsonl", "$started\n$done\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertTrue(watcher.workingIds(AgentType.CODEX).isEmpty())
    }

    @Test
    fun `中断收尾的会话算空闲`() {
        val file = newFile("aborted.jsonl", "$started\n$aborted\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertTrue(watcher.workingIds(AgentType.CODEX).isEmpty())
    }

    // ---- claude 不由本类监控 ----
    //
    // claude 有 CLI 亲自写的运行态文件，那是一手状态。两边都监控会让同一轮完成被报
    // 两次：实测两个信号相隔约 0.1 秒，而轮询 1 秒一拍，约 10% 的概率跨拍，
    // 此时 SessionMonitor 的 distinct 兜不住，于是弹出两个通知气泡。

    private val claudeToolUse = """{"type":"assistant","message":{"stop_reason":"tool_use"}}"""
    private val claudeDone = """{"type":"assistant","message":{"stop_reason":"end_turn"}}"""

    // ---- pi ----
    //
    // pi 与 codex 一样没有运行态文件，轮次只能从会话文件推断，因此同样归本类监控。

    private val piUser =
        """{"type":"message","id":"u1","timestamp":"2026-08-13T08:03:09.000Z","message":{"role":"user","content":[{"type":"text","text":"改一下"}]}}"""
    private val piStop =
        """{"type":"message","id":"a1","timestamp":"2026-08-13T08:03:21.000Z","message":{"role":"assistant","content":[],"stopReason":"stop"}}"""
    private val piAborted =
        """{"type":"message","id":"a3","timestamp":"2026-08-13T08:03:21.000Z","message":{"role":"assistant","content":[],"stopReason":"aborted"}}"""
    private val piError =
        """{"type":"message","id":"a2","timestamp":"2026-08-13T08:03:21.000Z","message":{"role":"assistant","content":[],"stopReason":"error"}}"""

    @Test
    fun `pi 会话纳入监控并按 stopReason 判定执行中`() {
        val file = newFile("pi.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("p1", AgentType.PI, file.toPath())

        file.append(piUser)
        watcher.poll()

        assertEquals(setOf("p1"), watcher.workingIds(AgentType.PI))
    }

    @Test
    fun `重开被关闭的 pi 会话不继承上次被强杀的忙碌状态`() {
        val file = newFile("pi-reopened.jsonl", "$piUser\n")
        val watcher = TurnWatcher()

        watcher.watch("p1", AgentType.PI, file.toPath(), inferInitialState = false)

        assertTrue(watcher.workingIds(AgentType.PI).isEmpty())
        file.append(
            """{"type":"message","id":"u2","message":{"role":"user","content":"继续"}}""",
        )
        watcher.poll()
        assertEquals(setOf("p1"), watcher.workingIds(AgentType.PI))
    }

    @Test
    fun `pi 会话完成时触发提醒`() {
        val file = newFile("pi2.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("p1", AgentType.PI, file.toPath())

        file.append(piUser)
        file.append(piStop)

        assertEquals(listOf("p1"), watcher.poll())
    }

    @Test
    fun `pi error 写入时不提醒直到 agent settled`() {
        val file = newFile("pi-error.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("p1", AgentType.PI, file.toPath())

        file.append(piUser)
        file.append(piError)

        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("p1"), watcher.workingIds(AgentType.PI))

        watcher.reportSettled("p1", PiTurnSource.settlement(PiStopReason.ERROR, "a2")!!)

        assertEquals(listOf("p1"), watcher.poll())
        assertEquals("a2", watcher.settledFailureMessageId("p1"))
        assertTrue(watcher.workingIds(AgentType.PI).isEmpty())
    }

    @Test
    fun `旧轮 settled 不会结束已经开始的新轮`() {
        val file = newFile("pi-stale-settled.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("p1", AgentType.PI, file.toPath())

        file.append(piUser)
        file.append(piError)
        watcher.poll()
        watcher.reportSettled("p1", PiTurnSource.settlement(PiStopReason.ERROR, "a2")!!)
        file.append(
            """{"type":"message","id":"u2","timestamp":"2026-08-13T08:04:00.000Z","message":{"role":"user","content":"继续"}}""",
        )

        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("p1"), watcher.workingIds(AgentType.PI))
    }

    @Test
    fun `pi 自动重试成功后只由最终 stop 提醒`() {
        val file = newFile("pi-retry-success.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("p1", AgentType.PI, file.toPath())

        file.append(piUser)
        file.append(piError)
        assertTrue(watcher.poll().isEmpty())

        file.append(piStop)

        assertEquals(listOf("p1"), watcher.poll())
        assertTrue(watcher.poll().isEmpty())
    }

    /**
     * SessionMonitor 要的是「所有靠会话文件推断的 agent 此刻在跑的会话」。
     * 按类型逐个取再合并，等于每加一个 agent 就得改一次调用点，漏了就静默不亮。
     */
    @Test
    fun `执行中会话可一次取全而不必逐个 agent 点名`() {
        val codexFile = newFile("all-codex.jsonl")
        val piFile = newFile("all-pi.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("codex1", AgentType.CODEX, codexFile.toPath())
        watcher.watch("pi1", AgentType.PI, piFile.toPath())

        codexFile.append(started)
        piFile.append(piUser)
        watcher.poll()

        assertEquals(setOf("codex1", "pi1"), watcher.workingIds())
    }

    @Test
    fun `claude 会话不纳入监控`() {
        val file = newFile("claude.jsonl", "$claudeToolUse\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CLAUDE, file.toPath())

        assertTrue(watcher.workingIds(AgentType.CLAUDE).isEmpty())
    }

    @Test
    fun `claude 会话的完成信号不产生提醒`() {
        val file = newFile("claude2.jsonl", "$claudeToolUse\n")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CLAUDE, file.toPath())

        file.append(claudeDone)

        assertTrue("claude 的完成由运行态文件判定，不该在这里再报一次", watcher.poll().isEmpty())
    }

    @Test
    fun `拒绝 claude 不影响同时监控的 codex 会话`() {
        val claudeFile = newFile("mixed-claude.jsonl", "$claudeToolUse\n")
        val codexFile = newFile("mixed-codex.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("claude1", AgentType.CLAUDE, claudeFile.toPath())
        watcher.watch("codex1", AgentType.CODEX, codexFile.toPath())

        codexFile.append(started)
        codexFile.append(done)

        assertEquals(listOf("codex1"), watcher.poll())
    }

    /** 起点在观察窗口之外，报一个从 watch 时刻算起的耗时是错的，宁可不报。 */
    @Test
    fun `开始就在执行中的会话完成时提醒但不报耗时`() {
        val file = newFile("noduration.jsonl", "$started\n")
        val clock = FakeClock()
        val watcher = TurnWatcher(clock)
        watcher.watch("s1", AgentType.CODEX, file.toPath())

        clock.advance(5)
        file.append(done)

        assertEquals(listOf("s1"), watcher.poll())
        assertNull(watcher.lastDuration("s1"))
    }

    /** 历史内容不该触发提醒这条底线，不能因为增加了推断而破掉。 */
    @Test
    fun `推断初始状态不会把历史内容变成提醒`() {
        val file = newFile("history.jsonl", "$started\n$done\n$started\n$done\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertTrue(watcher.poll().isEmpty())
    }

    /** codex 单条 function_call_output 可达数百 KB，信号很容易被挤出初始窗口。 */
    @Test
    fun `信号被大量内容挤出初始窗口时仍能推断出执行中`() {
        val padding = """{"type":"response_item","payload":{"output":"${"x".repeat(200_000)}"}}"""
        val file = newFile("huge.jsonl", "$started\n$padding\n")
        val watcher = TurnWatcher()

        watcher.watch("s1", AgentType.CODEX, file.toPath())

        assertEquals(setOf("s1"), watcher.workingIds(AgentType.CODEX))
    }

    /**
     * CLI 写一行可能分几次落盘（长行尤其如此，Pi 的回复行带着整段正文）。此前每次读到文件末尾就整段解析，
     * 写到一半的行前后两半都解析不出来：恰好是「完成」信号时，会话会一直显示执行中、完成提醒不来。
     */
    @Test
    fun `一行分两次写入时等写完再解析，完成信号不丢`() {
        val file = newFile("split.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        file.append(started)
        watcher.poll()
        assertEquals(setOf("s1"), watcher.workingIds())

        file.appendText(done.substring(0, 20))
        assertTrue("半行不产出事件", watcher.poll().isEmpty())
        file.appendText(done.substring(20) + "\n")
        assertEquals("写完后完成信号照常提醒", listOf("s1"), watcher.poll())
        assertTrue(watcher.workingIds().isEmpty())
    }

    @Test
    fun `最后一行一直没有换行符时，两次轮询都不再增长就照常解析`() {
        val file = newFile("no-newline.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        file.append(started)
        watcher.poll()

        file.appendText(done)
        assertTrue("刚出现时先等一拍，可能还在写", watcher.poll().isEmpty())
        assertEquals("下一拍没再增长：当作完整的一行", listOf("s1"), watcher.poll())
    }

    @Test
    fun `半行里的多字节字符被切开时不出乱码，写完后正常解析`() {
        val file = newFile("utf8.jsonl")
        val watcher = TurnWatcher()
        watcher.watch("s1", AgentType.CODEX, file.toPath())
        file.append(started)
        watcher.poll()

        val line = """{"type":"event_msg","payload":{"type":"task_complete","last_agent_message":"完成了"}}""" + "\n"
        val bytes = line.toByteArray(Charsets.UTF_8)
        val cut = line.indexOf("完") .let { line.substring(0, it).toByteArray(Charsets.UTF_8).size + 1 }
        file.appendBytes(bytes.copyOfRange(0, cut))
        assertTrue(watcher.poll().isEmpty())
        file.appendBytes(bytes.copyOfRange(cut, bytes.size))
        assertEquals(listOf("s1"), watcher.poll())
    }
}
