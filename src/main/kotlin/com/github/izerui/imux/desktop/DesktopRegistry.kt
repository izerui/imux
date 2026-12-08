package com.github.izerui.imux.desktop

import com.google.gson.JsonObject
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** 桌面监视器读取的登记目录：每个开着的 IDE 进程一份 `<pid>.json`。 */
internal fun desktopInstancesDir(home: Path = Path.of(System.getProperty("user.home"))): Path =
    home.resolve(".imux").resolve("desktop").resolve("instances")

internal fun registryJson(pid: Long, port: Int, token: String, ideName: String): String =
    JsonObject().apply {
        addProperty("pid", pid)
        addProperty("port", port)
        addProperty("token", token)
        addProperty("ideName", ideName)
        addProperty("protocol", DESKTOP_PROTOCOL)
    }.toString()

/**
 * 原子写入登记文件，并收紧为只有本人可读写——文件里有令牌。
 *
 * 先写临时文件再 move：桌面应用监听这个目录，直接覆盖写可能让它读到半截 JSON。
 * 非 POSIX 文件系统（Windows）上不设权限，那里登记文件位于用户目录，已按用户隔离。
 */
internal fun writeRegistry(dir: Path, pid: Long, json: String): Path {
    Files.createDirectories(dir)
    val target = dir.resolve("$pid.json")
    val temp = Files.createTempFile(dir, "$pid.", ".tmp")
    try {
        runCatching { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")) }
        Files.writeString(temp, json)
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temp)
    }
    return target
}

internal fun deleteRegistry(dir: Path, pid: Long) {
    try {
        Files.deleteIfExists(dir.resolve("$pid.json"))
    } catch (e: IOException) {
        LOG.warn("删除桌面监视器登记文件失败", e)
    }
}

/**
 * 把本 IDE 登记给桌面监视器；IDE 退出（应用级服务释放）时撤销登记。
 *
 * 不写插件版本号：读它的两个平台 API（`PluginManagerCore.getPlugin`、`PluginManager.getPluginByClass`）
 * 都标了 Internal，插件验证器会报出来，而桌面应用并不需要版本号——认协议号即可。
 *
 * 应用级：内置 HTTP 服务整个 IDE 只有一个，登记也只有一份。崩溃时来不及撤销，
 * 留下的文件由桌面应用按「进程已不在」清理。
 */
@Service(Service.Level.APP)
internal class DesktopRegistry internal constructor(private val dir: Path) : Disposable {
    constructor() : this(desktopInstancesDir())

    val token: String = UUID.randomUUID().toString()
    private val pid = ProcessHandle.current().pid()
    private var published: String? = null

    /** 幂等：每个工程打开都会调到，内容不变就不重写，免得白白唤醒桌面应用的目录监听。 */
    @Synchronized
    fun publish(port: Int, ideName: String) {
        val json = registryJson(pid, port, token, ideName)
        if (json == published && Files.exists(dir.resolve("$pid.json"))) return
        writeRegistry(dir, pid, json)
        published = json
    }

    @Synchronized
    override fun dispose() {
        deleteRegistry(dir, pid)
        published = null
    }
}

private val LOG = logger<DesktopRegistry>()
