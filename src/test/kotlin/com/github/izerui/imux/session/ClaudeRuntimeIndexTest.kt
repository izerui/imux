package com.github.izerui.imux.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Instant

class ClaudeRuntimeIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 默认认为所有 pid 都活着；需要测残留时再单独指定。 */
    private fun index(
        alive: (Long) -> Boolean = { true },
        startedAt: (Long) -> Instant? = { null },
    ) = ClaudeRuntimeIndex(tmp.root.toPath(), alive, startedAt)

    private fun writeSession(
        pid: Long,
        sessionId: String,
        kind: String = "interactive",
        status: String? = "idle",
        cwd: String = "/Users/demo/proj",
        waitingFor: String? = null,
        entrypoint: String = "cli",
    ) {
        val dir = File(tmp.root, "sessions").apply { mkdirs() }
        val statusField = if (status == null) "" else ""","status":"$status""""
        val waitingField = if (waitingFor == null) "" else ""","waitingFor":"$waitingFor""""
        File(dir, "$pid.json").writeText(
            """{"pid":"$pid","sessionId":"$sessionId","cwd":"$cwd","kind":"$kind","entrypoint":"$entrypoint"$statusField$waitingField}""",
        )
    }

    @Test
    fun `按项目目录过滤，别的项目的进程不算数`() {
        // 本机常年同时跑着好几个项目的 claude。不过滤的话，这个项目的 IDE 窗口
        // 会为别的项目的会话弹通知，而那些会话根本不在本项目列表里，
        // 连标题都取不到，只能显示一串 id。
        writeSession(1001, "mine", cwd = "/Users/demo/proj")
        writeSession(1002, "other", cwd = "/Users/demo/another")

        val loaded = index().load("/Users/demo/proj")

        assertEquals(setOf("mine"), loaded.keys)
    }

    @Test
    fun `项目内 Claude 隔离工作区仍归属于原工程`() {
        writeSession(1001, "worktree", cwd = "/Users/demo/proj/.claude/worktrees/random-plugin")
        writeSession(1002, "nested", cwd = "/Users/demo/proj/.claude/worktrees/random-plugin/packages/demo")
        writeSession(1003, "other", cwd = "/Users/demo/other/.claude/worktrees/random-plugin")

        val loaded = index().load("/Users/demo/proj")

        assertEquals(setOf("worktree", "nested"), loaded.keys)
    }

    @Test
    fun `Windows 分隔符下 Claude 隔离工作区仍归属于原工程`() {
        assertTrue(
            claudeCwdBelongsToProject(
                """C:\Users\demo\proj\.claude\worktrees\task""",
                "C:/Users/demo/proj",
                isWindows = true,
            ),
        )
        assertFalse(
            claudeCwdBelongsToProject(
                """C:\Users\demo\project-two\.claude\worktrees\task""",
                "C:/Users/demo/proj",
                isWindows = true,
            ),
        )
    }

    @Test
    fun `claude -p 这类无头进程不算会话`() {
        // 轨迹生成、peer 审查都在项目目录里起 `claude -p --no-session-persistence`。
        // 它同样写运行态文件，带工具时还会走 busy -> idle，被当成「一轮跑完」标未读；
        // 可它不落会话文件，永远进不了列表，那个未读就再也清不掉。
        writeSession(1001, "mine", status = "busy")
        writeSession(1002, "headless", status = "busy", entrypoint = "sdk-cli")

        assertEquals(setOf("mine"), index().load("/Users/demo/proj").keys)
    }

    @Test
    fun `不传项目目录时返回全部`() {
        writeSession(1001, "mine", cwd = "/Users/demo/proj")
        writeSession(1002, "other", cwd = "/Users/demo/another")

        assertEquals(setOf("mine", "other"), index().load().keys)
    }

    @Test
    fun `缺少 cwd 的运行态文件在过滤时被排除`() {
        // 判不出归属就不该认领：宁可漏一条提醒，也不要在无关项目里弹
        val dir = File(tmp.root, "sessions").apply { mkdirs() }
        File(dir, "1003.json").writeText("""{"pid":"1003","sessionId":"nocwd","kind":"interactive"}""")

        assertTrue(index().load("/Users/demo/proj").isEmpty())
        assertEquals(setOf("nocwd"), index().load().keys)
    }

    @Test
    fun `读出会话的运行态`() {
        writeSession(1001, "s1", kind = "bg", status = "busy")

        val entry = index().load()["s1"]!!
        assertEquals("bg", entry.kind)
        assertEquals("busy", entry.status)
        assertEquals(1001L, entry.pid)
    }

    @Test
    fun `后台且忙碌的会话被判为不可恢复`() {
        writeSession(1001, "s1", kind = "bg", status = "busy")

        val entry = index().load()["s1"]!!
        assertTrue(entry.blocksResume())
    }

    @Test
    fun `后台但空闲的会话不算忙碌`() {
        writeSession(1001, "s1", kind = "bg", status = "idle")

        val entry = index().load()["s1"]!!
        assertFalse(entry.blocksResume())
    }

    @Test
    fun `交互式会话不会阻止恢复`() {
        writeSession(1001, "s1", kind = "interactive", status = "busy")

        assertFalse(index().load()["s1"]!!.blocksResume())
    }

    /** 回答已输出但后台命令仍在跑，标签不能提前恢复为空闲。 */
    @Test
    fun `后台 shell 保持运行标记但不占用前台轮次`() {
        writeSession(1001, "s1", status = "shell")

        val session = index().load()["s1"]!!
        assertFalse(session.isBusy)
        assertTrue(session.isRunning)
    }

    /** 保温跟着标签图标走：只剩后台命令在跑时算「等后台任务」，一轮进行中、空闲、等确认都不算（那几种另有判断）。 */
    @Test
    fun `只有后台 shell 在跑时算等后台任务`() {
        for ((status, expected) in listOf("shell" to true, "busy" to false, "idle" to false, "waiting" to false)) {
            writeSession(1001, "s1", status = status)
            assertEquals(status, expected, index().load()["s1"]!!.isAwaitingBackground)
        }
    }

    /** 但会话仍被这个进程占着，resume 预检要按占用处理。 */
    @Test
    fun `只剩后台 shell 时仍算被占用`() {
        writeSession(1001, "s1", kind = "bg", status = "shell")

        val entry = index().load()["s1"]!!
        assertTrue(entry.isOccupied)
        assertTrue(entry.blocksResume())
    }

    @Test
    fun `空闲会话不算被占用`() {
        writeSession(1001, "s1", kind = "bg", status = "idle")

        assertFalse(index().load()["s1"]!!.isOccupied)
    }

    @Test
    fun `交互式会话不算后台`() {
        writeSession(1001, "s1", kind = "interactive", status = "idle")

        assertFalse(index().load()["s1"]!!.isBackground)
    }

    /**
     * `waiting` 是 CLI 的第四种状态：弹出了权限确认或选择框，这一轮已经停下等用户操作。
     * 对用户来说对话已经中断，不该继续转菊花——那会让人以为它还在跑。
     */
    @Test
    fun `等待用户选择时不算忙碌`() {
        writeSession(1001, "s1", status = "waiting")

        val entry = index().load()["s1"]!!
        assertFalse(entry.isBusy)
        assertTrue(entry.isWaiting)
    }

    /** 但进程仍占着会话，resume 预检要按占用处理。 */
    @Test
    fun `等待用户选择时仍算被占用`() {
        writeSession(1001, "s1", kind = "bg", status = "waiting")

        assertTrue(index().load()["s1"]!!.isOccupied)
    }

    @Test
    fun `读出等待原因`() {
        writeSession(1001, "s1", status = "waiting", waitingFor = "permission prompt")

        assertEquals("permission prompt", index().load()["s1"]!!.waitingFor)
    }

    @Test
    fun `缺少 status 字段时不算忙碌`() {
        writeSession(1001, "s1", status = null)

        assertFalse(index().load()["s1"]!!.isBusy)
    }

    /** 进程崩溃可能留下文件，据此报「正在运行」会误导。 */
    @Test
    fun `进程已死的残留文件被忽略`() {
        writeSession(1001, "活着", kind = "interactive")
        writeSession(2002, "死了", kind = "interactive")

        val loaded = index(alive = { it == 1001L }).load()

        assertEquals(setOf("活着"), loaded.keys)
        assertNull(loaded["死了"])
    }

    @Test
    fun `存活 PID 的启动时间晚于残留文件时不认领旧会话`() {
        val process = ProcessHandle.current()
        val startedAt = process.info().startInstant().orElseThrow()
        writeSession(process.pid(), "stale", kind = "bg", status = "busy")
        Files.setLastModifiedTime(
            tmp.root.toPath().resolve("sessions/${process.pid()}.json"),
            FileTime.from(startedAt.minusSeconds(60)),
        )

        assertNull(ClaudeRuntimeIndex(tmp.root.toPath()).load()["stale"])
    }

    @Test
    fun `默认进程探测保留启动后写出的会话`() {
        val process = ProcessHandle.current()
        writeSession(process.pid(), "current", status = "busy")

        assertTrue(ClaudeRuntimeIndex(tmp.root.toPath()).load()["current"]!!.isBusy)
    }

    @Test
    fun `启动时间超过文件精度余量时排除旧会话并保留有效会话`() {
        val writtenAt = Instant.parse("2026-01-01T00:00:00Z")
        writeSession(1001, "stale", kind = "bg", status = "busy")
        writeSession(1002, "valid")
        Files.setLastModifiedTime(
            tmp.root.toPath().resolve("sessions/1001.json"),
            FileTime.from(writtenAt),
        )
        Files.setLastModifiedTime(
            tmp.root.toPath().resolve("sessions/1002.json"),
            FileTime.from(writtenAt),
        )

        val loaded = index(startedAt = {
            if (it == 1001L) writtenAt.plusMillis(2001) else writtenAt.minusSeconds(60)
        }).load()

        assertNull(loaded["stale"])
        assertEquals(1002L, loaded["valid"]!!.pid)
    }

    @Test
    fun `文件时间精度余量内不误删刚启动的会话`() {
        writeSession(1001, "current")
        val modifiedAt = Files.getLastModifiedTime(tmp.root.toPath().resolve("sessions/1001.json")).toInstant()

        assertEquals(setOf("current"), index(startedAt = { modifiedAt.plusSeconds(2) }).load().keys)
    }

    @Test
    fun `长期空闲会话不按文件年龄淘汰`() {
        val writtenAt = Instant.parse("2020-01-01T00:00:00Z")
        writeSession(1001, "idle")
        Files.setLastModifiedTime(
            tmp.root.toPath().resolve("sessions/1001.json"),
            FileTime.from(writtenAt),
        )

        assertEquals(setOf("idle"), index(startedAt = { writtenAt.minusSeconds(60) }).load().keys)
    }

    @Test
    fun `启动时间不可用时保留存活会话并排除死进程`() {
        writeSession(1001, "alive")
        writeSession(1002, "dead")

        val loaded = index(alive = { it == 1001L }, startedAt = { null }).load()

        assertEquals(1001L, loaded["alive"]!!.pid)
        assertNull(loaded["dead"])
    }

    @Test
    fun `启动时间探测异常不会丢失存活会话或其它记录`() {
        writeSession(1001, "restricted")
        writeSession(1002, "other")
        val loaded = index(startedAt = {
            if (it == 1001L) throw SecurityException("process information unavailable")
            Instant.EPOCH
        }).load()

        assertEquals(1001L, loaded["restricted"]!!.pid)
        assertEquals(1002L, loaded["other"]!!.pid)
    }

    @Test
    fun `新版数字 PID 与进程时间字段仍接受文件时间校验`() {
        val writtenAt = Instant.parse("2026-01-01T00:00:00Z")
        val dir = File(tmp.root, "sessions").apply { mkdirs() }
        val file = File(dir, "1001.json")
        // 本机 CLI 的 startedAt/updatedAt 是毫秒，procStart 是平台相关字符串。
        file.writeText(
            """{"pid":1001,"sessionId":"numeric","kind":"interactive","entrypoint":"cli","startedAt":1767225600000,"updatedAt":1767225600000,"procStart":"Thu Jan  1 00:00:00 2026"}""",
        )
        Files.setLastModifiedTime(file.toPath(), FileTime.from(writtenAt))

        assertEquals(1001L, index(startedAt = { writtenAt.minusSeconds(10) }).load()["numeric"]!!.pid)
        assertNull(index(startedAt = { writtenAt.plusSeconds(60) }).load()["numeric"])
    }

    @Test
    fun `目录不存在时返回空表`() {
        assertTrue(index().load().isEmpty())
    }

    @Test
    fun `损坏的文件被跳过`() {
        File(tmp.root, "sessions").mkdirs()
        File(tmp.root, "sessions/坏的.json").writeText("这不是 json")
        writeSession(1001, "好的")

        assertEquals(setOf("好的"), index().load().keys)
    }

    @Test
    fun `缺少会话 id 的文件被跳过`() {
        File(tmp.root, "sessions").mkdirs()
        File(tmp.root, "sessions/999.json").writeText("""{"pid":"999","kind":"bg"}""")

        assertTrue(index().load().isEmpty())
    }
}
