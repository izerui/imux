package com.github.izerui.imux.session

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.*
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes

/**
 * CLI 配置在工程外，VFS 未加载或未刷新时收不到通知。每个工程共用一个目录监听器，
 * 小表原有的后台刷新顺便收取事件，不另开计时器。文件还不存在时监听最近的上级目录。
 */
internal class WindowConfigWatch : AutoCloseable {
    private var watcher: WatchService? = null
    private val directories = mutableMapOf<Path, WatchKey>()
    private val subscriptions = mutableSetOf<Subscription>()
    private var closed = false

    inner class Subscription : AutoCloseable {
        internal val files = mutableSetOf<Path>()
        internal val fallback = mutableMapOf<Path, Pair<Long, Long>?>()
        internal var dirty = false

        fun track(file: Path) = synchronized(this@WindowConfigWatch) {
            if (closed) return@synchronized
            subscriptions.add(this)
            // 替换链接和修改目标会在不同目录产生事件。逐级解析，目标暂时不存在也能等到重建。
            var path = file.toAbsolutePath().normalize()
            val seen = mutableSetOf<Path>()
            while (seen.add(path) && seen.size <= 40) {
                val link = generateSequence(path) { it.parent }.firstOrNull(Files::isSymbolicLink)
                if (link == null) {
                    watchPath(path)
                    break
                }
                watchPath(link)
                val target = runCatching { Files.readSymbolicLink(link) }.getOrNull() ?: break
                path = link.resolveSibling(target).resolve(link.relativize(path)).normalize()
            }
        }

        private fun watchPath(path: Path) {
            val dir = generateSequence(path.parent) { it.parent }.firstOrNull { Files.isDirectory(it) }
            if (dir == null || !register(dir)) {
                fallback[path] = stamp(path)
            } else {
                files.add(dir.resolve(dir.relativize(path).first()))
            }
        }

        fun changed(): Boolean = synchronized(this@WindowConfigWatch) {
            drain()
            dirty || fallback.any { (file, before) -> stamp(file) != before }
        }

        fun beginRead() = synchronized(this@WindowConfigWatch) {
            drain()
            files.clear()
            fallback.clear()
            dirty = false
        }

        fun endRead() = synchronized(this@WindowConfigWatch) { prune() }

        override fun close() = synchronized(this@WindowConfigWatch) {
            subscriptions.remove(this)
            prune()
        }
    }

    private fun register(dir: Path): Boolean = runCatching {
        if (directories[dir]?.isValid != true) {
            val service = watcher ?: FileSystems.getDefault().newWatchService().also { watcher = it }
            directories[dir] = dir.register(service, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
        }
        true
    }.getOrDefault(false)

    private fun stamp(path: Path) = runCatching {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        attrs.size() to attrs.lastModifiedTime().toMillis()
    }.getOrNull()

    private fun drain() {
        while (true) {
            val key = watcher?.poll() ?: return
            val events = key.pollEvents()
            val valid = key.reset()
            for (dir in directories.filterValues { it === key }.keys) {
                for (sub in subscriptions) {
                    if (!valid || events.any { it.kind() == OVERFLOW || dir.resolve(it.context() as Path) in sub.files }) {
                        sub.dirty = true
                    }
                }
                if (!valid) directories.remove(dir)
            }
        }
    }

    private fun prune() {
        val unused = directories.keys.filter { dir -> subscriptions.none { s -> s.files.any { it.parent == dir } } }
        val removed = unused.mapNotNull { directories.remove(it) }
        removed.filterNot { it in directories.values }.forEach { it.cancel() }
    }

    @Synchronized override fun close() {
        closed = true
        subscriptions.clear()
        directories.clear()
        runCatching { watcher?.close() }
        watcher = null
    }
}
