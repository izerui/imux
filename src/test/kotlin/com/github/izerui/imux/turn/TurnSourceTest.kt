package com.github.izerui.imux.turn

import com.github.izerui.imux.model.AgentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * 轮次监控不认是哪一家，各家盯哪些文件、读到什么算开始和结束由各家登记的 [TurnSource] 决定。
 * 现有三家都只盯会话记录一个文件；这里另造一家「两个文件」的来源（像 freehand：聊天记录里看开始，
 * 状态文件整份改写时看结束），验证共用的监控能接得住这种读法。
 */
class TurnSourceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `Claude 只盯会话记录一个文件`() {
        val record = Path.of("claude.jsonl")
        assertEquals(listOf(TurnFile(record)), TurnSource.forAgent(AgentType.CLAUDE, record).files)
    }

    @Test
    fun `Codex 只盯会话记录一个文件`() {
        val record = Path.of("codex.jsonl")
        assertEquals(listOf(TurnFile(record)), TurnSource.forAgent(AgentType.CODEX, record).files)
    }

    @Test
    fun `Pi 只盯会话记录一个文件`() {
        val record = Path.of("pi.jsonl")
        assertEquals(listOf(TurnFile(record)), TurnSource.forAgent(AgentType.PI, record).files)
    }

    /** 记录里一行 `start` 算开始；状态文件改写成 `idle` 算正常结束，`running` 不算结束。 */
    private class TwoFileSource(record: Path, private val state: Path) : TurnSource {
        override val files = listOf(TurnFile(record), TurnFile(state, rewritten = true))

        override fun initialState(tail: List<String>): TurnState? = null

        override fun parse(previous: TurnState, inputs: List<TurnInput>): TurnParseResult {
            var current = previous
            val transitions = mutableListOf<TurnTransition>()
            fun move(to: TurnState, event: TurnEvent) {
                if (current != to) transitions += TurnTransition(current, to, if (current == TurnState.WORKING) event else TurnEvent.NONE)
                current = to
            }
            for (input in inputs) when (input) {
                is TurnInput.Appended -> input.lines.filter { it == "start" }.forEach { _ -> move(TurnState.WORKING, TurnEvent.NONE) }
                is TurnInput.Rewritten -> if (input.text.trim() == "idle") move(TurnState.IDLE, TurnEvent.COMPLETED)
            }
            return TurnParseResult(current, transitions)
        }
    }

    private lateinit var record: File
    private lateinit var state: File

    private fun watcher(): TurnWatcher {
        record = tmp.newFile("journal.jsonl")
        state = File(tmp.root, "meta.json").apply { writeText("idle") }
        // 把状态文件的修改时间往前挪，后面改写时修改时间一定不同
        Files.setLastModifiedTime(state.toPath(), FileTime.fromMillis(state.lastModified() - 10_000))
        return TurnWatcher(sourceOf = { _, file -> TwoFileSource(file, state.toPath()) }).apply {
            watch("s", AgentType.CODEX, record.toPath(), inferInitialState = false)
        }
    }

    private fun rewriteState(text: String) {
        state.writeText(text)
        Files.setLastModifiedTime(state.toPath(), FileTime.fromMillis(System.currentTimeMillis()))
    }

    @Test
    fun `开始在一个文件、结束在另一个整份改写的文件：照常算完成并提醒`() {
        val watcher = watcher()
        record.appendText("start\n")
        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("s"), watcher.workingIds())

        rewriteState("idle ")
        assertEquals(listOf("s"), watcher.poll())
        assertTrue(watcher.workingIds().isEmpty())
    }

    @Test
    fun `监控开始前整份改写文件里的内容不算新内容`() {
        val watcher = watcher()
        // 状态文件开始监控前就写着 idle，没改写过：不产生任何事件
        assertTrue(watcher.poll().isEmpty())
        record.appendText("start\n")
        watcher.poll()
        assertTrue("没改写状态文件，这一轮还在跑", watcher.poll().isEmpty())
        assertEquals(setOf("s"), watcher.workingIds())
    }

    @Test
    fun `整份改写的文件中途改成「运行中」不算结束`() {
        val watcher = watcher()
        record.appendText("start\n")
        watcher.poll()
        rewriteState("running")
        assertTrue(watcher.poll().isEmpty())
        assertEquals(setOf("s"), watcher.workingIds())
    }
}
