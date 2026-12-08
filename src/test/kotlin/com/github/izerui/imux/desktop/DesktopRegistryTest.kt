package com.github.izerui.imux.desktop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions

class DesktopRegistryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val pid = ProcessHandle.current().pid()

    @Test
    fun `登记目录在用户目录的 imux desktop instances 下`() {
        val home = tmp.root.toPath()
        assertEquals(home.resolve(".imux/desktop/instances"), desktopInstancesDir(home))
    }

    /** 令牌写在文件里：别的用户能读到，就能调动这个人的 IDE 窗口。 */
    @Test
    fun `登记文件写到 instances 目录且只有本人可读写`() {
        val dir = tmp.root.toPath().resolve("instances")
        val registry = DesktopRegistry(dir)
        registry.publish(port = 63342, ideName = "IntelliJ IDEA 2026.2")

        val file = dir.resolve("$pid.json")
        assertTrue(Files.exists(file))
        val json = JsonParser.parseString(Files.readString(file)).asJsonObject
        assertEquals(pid, json["pid"].asLong)
        assertEquals(63342, json["port"].asInt)
        assertEquals(registry.token, json["token"].asString)
        assertEquals("IntelliJ IDEA 2026.2", json["ideName"].asString)
        assertEquals(1, json["protocol"].asInt)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    /** 每个工程打开都会发布一次；内容没变还重写，桌面应用的目录监听会被白白唤醒。 */
    @Test
    fun `重复发布相同内容不改动文件`() {
        val dir = tmp.root.toPath()
        val registry = DesktopRegistry(dir)
        registry.publish(1, "IDE")
        val file = dir.resolve("$pid.json")
        val past = FileTime.fromMillis(1_000_000L)
        Files.setLastModifiedTime(file, past)

        registry.publish(1, "IDE")
        assertEquals(past, Files.getLastModifiedTime(file))

        registry.publish(2, "IDE")
        assertFalse("端口变了必须重写", past == Files.getLastModifiedTime(file))
    }

    /** IDE 退出后还留着登记文件，菜单栏就会挂着它的幽灵会话；但别的 IDE 的登记不能被误删。 */
    @Test
    fun `释放服务时删除本进程的登记文件，不碰别的进程`() {
        val dir = tmp.root.toPath()
        Files.writeString(dir.resolve("1.json"), "{}")
        val registry = DesktopRegistry(dir)
        registry.publish(1, "IDE")

        registry.dispose()

        assertFalse(Files.exists(dir.resolve("$pid.json")))
        assertTrue(Files.exists(dir.resolve("1.json")))
    }

    @Test
    fun `删除不存在的登记文件不报错`() {
        deleteRegistry(tmp.root.toPath().resolve("missing"), pid)
        DesktopRegistry(tmp.root.toPath()).dispose()
    }
}
