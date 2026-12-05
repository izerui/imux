package com.github.izerui.imux.watch

import com.github.izerui.imux.session.ClaudeSessionReader
import com.github.izerui.imux.session.PiSessionReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

/**
 * 这个类是整个刷新节奏的心脏——运行中标记多久亮、新会话多久出现在列表里，
 * 全由它的节拍决定。它早就为可测性注入了 today / intervalMs / slowEveryTicks，
 * 却一直没有测试。
 *
 * 不测 [SessionStoreWatcher.start]：那要占用平台的调度器。直接驱动 tick 即可，
 * 节奏逻辑本身与线程无关。
 */
class SessionStoreWatcherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val today = LocalDate.of(2026, 8, 6)

    private lateinit var claudeHome: File
    private lateinit var codexHome: File
    private lateinit var piHome: File

    private var changes = 0
    private var ticks = 0

    private fun watcher(
        fastTickWanted: () -> Boolean = { false },
        slowEveryTicks: Int = 3,
        onTick: () -> Unit = { ticks++ },
    ): SessionStoreWatcher {
        claudeHome = File(tmp.root, "claude").apply { mkdirs() }
        codexHome = File(tmp.root, "codex").apply { mkdirs() }
        piHome = File(tmp.root, "pi").apply { mkdirs() }
        return SessionStoreWatcher(
            claudeHome = claudeHome.toPath(),
            codexHome = codexHome.toPath(),
            claudeProjectDirName = { "-Users-demo-proj" },
            piSessionDir = { piHome.toPath().resolve("agent/sessions/--Users-demo-proj--") },
            onChange = { changes++ },
            onTick = onTick,
            fastTickWanted = fastTickWanted,
            today = { today },
            slowEveryTicks = slowEveryTicks,
        )
    }

    private fun claudeDir(): File = File(claudeHome, "projects/-Users-demo-proj").apply { mkdirs() }

    private fun codexDir(day: LocalDate = today): File =
        File(codexHome, "sessions/%04d/%02d/%02d".format(day.year, day.monthValue, day.dayOfMonth))
            .apply { mkdirs() }

    private fun piDir(): File = File(piHome, "agent/sessions/--Users-demo-proj--").apply { mkdirs() }

    // ---- 监听范围 ----

    @Test
    fun `只盯本项目的 claude 与 pi 目录，以及 codex 最近两天`() {
        val w = watcher()

        // 比 Path 而不是 toString()：Windows 上分隔符是反斜杠，字符串断言在那里必然失败
        val codexSessions = codexHome.toPath().resolve("sessions")
        assertEquals(
            listOf(
                claudeHome.toPath().resolve("projects").resolve("-Users-demo-proj"),
                codexSessions.resolve("2026").resolve("08").resolve("06"),
                codexSessions.resolve("2026").resolve("08").resolve("05"),
                // pi 与 claude 一样是一个项目一个目录，不必按日期回看
                piHome.toPath().resolve("agent").resolve("sessions").resolve("--Users-demo-proj--"),
            ),
            w.watchedDirs(),
        )
    }

    @Test
    fun `pi 会话文件的变化会触发回调`() {
        val w = watcher()
        w.start()
        File(piDir(), "2026-08-13T10-00-00-000Z_p1.jsonl").writeText("{}")

        repeat(3) { w.tick() }

        assertEquals(1, changes)
    }

    /**
     * 超长路径的目录名带 Bun.hash，Claude 建出目录之前只能猜。
     * 同一个 reader 与 watcher 联动：目录在监听启动后才出现，也必须被后续 tick 发现。
     * 这钉住两件事——watcher 每轮重新解析目录名，reader 不缓存未命中。
     */
    @Test
    fun `长路径的 claude 目录在监听启动后才创建也能被发现`() {
        val projectPath = "/Users/demo/" + "very_long_directory_name/".repeat(9) + "proj"
        claudeHome = File(tmp.root, "claude").apply { mkdirs() }
        val reader = ClaudeSessionReader(claudeHome.toPath(), isWindows = false)
        val w =
            SessionStoreWatcher(
                claudeHome = claudeHome.toPath(),
                codexHome = File(tmp.root, "codex").apply { mkdirs() }.toPath(),
                claudeProjectDirName = { reader.projectDirName(projectPath) },
                piSessionDir = { File(tmp.root, "pi/agent/sessions/--p--").toPath() },
                onChange = { changes++ },
                today = { today },
            )

        // 目录还不存在：第一个慢周期只建立基线
        repeat(3) { w.tick() }
        val baseline = changes
        assertTrue(reader.read(projectPath).isEmpty())

        // 原生安装包的哈希与 djb2 兜底值不同，只能靠 cwd 在磁盘上认出来
        val guessed = reader.projectDirName(projectPath)
        val actual = guessed.substringBeforeLast('-') + "-bunhash9"
        File(claudeHome, "projects/$actual").apply { mkdirs() }
            .resolve("late.jsonl")
            .writeText("""{"type":"user","cwd":"$projectPath","message":{"content":"迟到的会话"}}""")

        repeat(3) { w.tick() }

        assertEquals(baseline + 1, changes)
        assertTrue(w.watchedDirs()[0].endsWith(actual))
        assertEquals(listOf("late"), reader.read(projectPath).map { it.id })
    }

    /**
     * 用户把 pi 会话整体挪到新目录（保留文件名、大小、修改时间）后改设置里的 sessionDir。
     * 指纹若只看文件名，前后完全一样，列表就一直指向旧位置的文件，恢复和写标题都会落空。
     */
    @Test
    fun `pi 会话目录经设置切换后即使文件属性相同也会刷新`() {
        val project = tmp.newFolder("proj").toPath()
        val agentDir = tmp.newFolder("pi-agent").toPath()
        val oldDir = tmp.newFolder("old-sessions").toPath()
        val newDir = tmp.newFolder("new-sessions").toPath()
        val settings = agentDir.resolve("settings.json")
        fun pointTo(dir: java.nio.file.Path) =
            Files.writeString(settings, """{"sessionDir":"${dir.toString().replace("\\", "\\\\")}"}""")

        val cwd = project.toString().replace("\\", "\\\\")
        val content =
            """{"type":"session","version":3,"id":"pi-1","timestamp":"2026-08-13T08:03:09.173Z","cwd":"$cwd"}""" + "\n" +
                    """{"type":"message","id":"u1","parentId":null,"timestamp":"2026-08-13T08:03:20.000Z","message":{"role":"user","content":"消息"}}"""
        val name = "2026-08-13T08-03-09-173Z_pi-1.jsonl"
        val mtime = java.nio.file.attribute.FileTime.fromMillis(1_786_000_000_000)
        listOf(oldDir, newDir).forEach { dir ->
            Files.setLastModifiedTime(Files.writeString(dir.resolve(name), content), mtime)
        }

        pointTo(oldDir)
        val reader = PiSessionReader(agentDir, userHome = tmp.root.toPath())
        val w =
            SessionStoreWatcher(
                claudeHome = File(tmp.root, "claude").toPath(),
                codexHome = File(tmp.root, "codex").toPath(),
                claudeProjectDirName = { "p" },
                piSessionDir = { reader.sessionDir(project.toString()) },
                onChange = { changes++ },
                today = { today },
            )
        w.start()
        try {
            assertEquals(oldDir.resolve(name), reader.read(project.toString()).single().filePath)

            pointTo(newDir)
            repeat(3) { w.tick() }

            assertEquals(1, changes)
            assertEquals(newDir.resolve(name), reader.read(project.toString()).single().filePath)
        } finally {
            w.dispose()
        }
    }

    /** 跨月要借位到上个月的最后一天，不能变成 08/00。 */
    @Test
    fun `月初回看上个月最后一天`() {
        claudeHome = File(tmp.root, "claude").apply { mkdirs() }
        codexHome = File(tmp.root, "codex").apply { mkdirs() }
        val w =
            SessionStoreWatcher(
                claudeHome = claudeHome.toPath(),
                codexHome = codexHome.toPath(),
                claudeProjectDirName = { "p" },
                piSessionDir = { File(tmp.root, "pi/agent/sessions/--p--").toPath() },
                onChange = {},
                today = { LocalDate.of(2026, 8, 1) },
            )

        assertEquals(
            codexHome.toPath().resolve("sessions").resolve("2026").resolve("07").resolve("31"),
            w.watchedDirs()[2],
        )
    }

    // ---- 指纹 ----

    @Test
    fun `指纹只统计 jsonl 文件`() {
        val w = watcher()
        File(claudeDir(), "a.jsonl").writeText("x")
        val withJsonl = w.signature()

        File(claudeDir(), "b.txt").writeText("y")

        assertEquals(withJsonl, w.signature())
    }

    @Test
    fun `文件内容变化会改变指纹`() {
        val w = watcher()
        val file = File(claudeDir(), "a.jsonl").apply { writeText("x") }
        val before = w.signature()

        file.writeText("xxxxxx")

        assertTrue(before != w.signature())
    }

    @Test
    fun `目录不存在时指纹为空而不抛异常`() {
        assertEquals("", watcher().signature())
    }

    // ---- 节奏 ----

    @Test
    fun `会话库比对只在慢周期做`() {
        val w = watcher(slowEveryTicks = 3)
        File(claudeDir(), "a.jsonl").writeText("x")

        w.tick()
        w.tick()
        assertEquals("前两拍不该做全量比对", 0, changes)

        w.tick()
        assertEquals(1, changes)
    }

    @Test
    fun `指纹没变时不触发刷新`() {
        val w = watcher(slowEveryTicks = 1)
        File(claudeDir(), "a.jsonl").writeText("x")

        w.tick()
        assertEquals(1, changes)

        w.tick()
        assertEquals("内容没动就不该再刷", 1, changes)
    }

    @Test
    fun `有标签页开着时每拍都刷新运行状态`() {
        val w = watcher(fastTickWanted = { true }, slowEveryTicks = 3)

        repeat(3) { w.tick() }

        assertEquals(3, ticks)
    }

    /** 一个标签页都没开时没人看运行中标记，退回慢节奏省电。 */
    @Test
    fun `没有标签页时只在慢周期刷新运行状态`() {
        val w = watcher(fastTickWanted = { false }, slowEveryTicks = 3)

        repeat(3) { w.tick() }

        assertEquals(1, ticks)
    }

    // ---- 容错 ----

    @Test
    fun `onTick 抛异常不影响会话库比对`() {
        val w = watcher(fastTickWanted = { true }, slowEveryTicks = 1, onTick = { error("炸") })
        File(claudeDir(), "a.jsonl").writeText("x")

        w.tick()

        assertEquals("onTick 的异常不该带走 onChange", 1, changes)
    }

    @Test
    fun `fastTickWanted 抛异常时按不需要处理`() {
        val w = watcher(fastTickWanted = { error("炸") }, slowEveryTicks = 3)

        w.tick()

        assertEquals(0, ticks)
    }

    @Test
    fun `codex 会话落在昨天的目录里也能发现`() {
        val w = watcher(slowEveryTicks = 1)
        File(codexDir(today.minusDays(1)), "a.jsonl").writeText("x")

        w.tick()

        assertEquals(1, changes)
    }

    /**
     * `codex resume` 往原来的 rollout 文件里追加，而几天前的日期目录不在轮询范围里：续聊旧会话时，
     * 列表里这个会话的时间、排序、标题会停住。开着标签的会话文件要单独盯上。
     */
    @Test
    fun `开着标签的旧日期会话文件有变化时也会通知`() {
        val old = File(tmp.root, "codex/sessions/2026/07/01").apply { mkdirs() }
        val rollout = File(old, "rollout-2026-07-01T10-00-00-abc.jsonl").apply { writeText("{}\n") }
        val w = SessionStoreWatcher(
            claudeHome = File(tmp.root, "claude").apply { mkdirs() }.toPath(),
            codexHome = File(tmp.root, "codex").toPath(),
            claudeProjectDirName = { "-p" },
            piSessionDir = { File(tmp.root, "pi").toPath() },
            onChange = { changes++ },
            today = { today },
            watchedFiles = { listOf(rollout.toPath()) },
        )
        repeat(3) { w.tick() }
        val baseline = changes
        rollout.appendText("{\"type\":\"event_msg\"}\n")
        rollout.setLastModified(rollout.lastModified() + 2_000)
        repeat(3) { w.tick() }
        assertEquals("续聊旧会话写进的内容要让列表刷新", baseline + 1, changes)
    }
}
