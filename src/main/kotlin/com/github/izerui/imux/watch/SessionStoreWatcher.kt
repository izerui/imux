package com.github.izerui.imux.watch

import com.intellij.openapi.Disposable
import com.intellij.util.concurrency.AppExecutorUtil
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 监听 CLI 会话库的变化，变化时回调。
 *
 * 为什么是轮询而非 java.nio 的 WatchService：
 * WatchService 只监听单层目录，而 codex 的会话落在 sessions/YYYY/MM/DD/ 下，
 * 监听 sessions 根目录收不到任何事件。要覆盖就得递归注册并对新建目录动态补注册，
 * 复杂度和出错面都明显更大。轮询只需 stat 少量目录，逻辑简单且可单测。
 *
 * 成本被刻意限制：claude 与 pi 侧各只看本项目那一个目录，codex 侧只看最近两天的
 * 日期目录——新会话必然落在这些位置。历史目录不参与轮询。
 *
 * 也不改用平台的 VFS 事件（`LocalFileSystem.addRootToWatch` + 文件变化监听），评估过三点：
 * 1. 每秒一拍的运行态刷新（[onTick]）与文件无关，轮询本来就得留着，省不掉这个定时器；
 * 2. 这些目录在工程之外，VFS 只对已经加载进来的文件发事件，得先把会话库（本机 codex 六百多个会话）
 *    整个装进 VFS，内存与首次扫描都比每 3 秒 stat 几个目录贵；
 * 3. 依赖 fsnotifier，Linux 上受 inotify 数量上限约束，超限时静默收不到事件，比轮询更难察觉。
 */
class SessionStoreWatcher(
    private val claudeHome: Path,
    private val codexHome: Path,
    /**
     * 每轮重新求值：超长路径的目录名带哈希，Claude 建出目录之前只能猜，
     * 建出之后才能在磁盘上认出来，见 ClaudeSessionReader.projectDirName。
     */
    private val claudeProjectDirName: () -> String,
    /**
     * 本项目的 pi 会话目录，见 PiSessionReader.sessionDir。
     *
     * 每轮重新求值：目录可能来自 pi 设置里的 `sessionDir`，用户改了设置要能跟上。
     * 指定了会话目录时这是所有项目共用的平铺目录，别的项目写会话也会触发 [onChange]。
     * 多一次重扫而已，结果由 reader 按 cwd 过滤。
     */
    private val piSessionDir: () -> Path,
    private val onChange: () -> Unit,
    /**
     * 刷新运行状态，与会话文件是否变化无关。
     *
     * 运行态（进程存活、忙碌与否）不体现在会话文件的指纹里，只能靠定时轮询。
     * 早先把它挂在 onChange 上，导致关闭标签页后标记要等下一次文件变化才消失。
     *
     * 触发节奏见 [fastTickWanted]。在调度线程上执行，可放心做 IO。
     */
    private val onTick: () -> Unit = {},
    /**
     * 是否需要密集轮询。为真时每轮都跑 [onTick]，否则只在慢周期跑。
     *
     * 由「有没有开着的标签页」决定：运行中标记只服务于自己正在用的会话，
     * 一个都没开时没人看标记，1 秒一轮纯属白耗电。
     */
    private val fastTickWanted: () -> Boolean = { false },
    private val today: () -> LocalDate = { LocalDate.now() },
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    /** 每多少个基础节拍做一次会话库全量比对。 */
    private val slowEveryTicks: Int = DEFAULT_SLOW_EVERY_TICKS,
    /**
     * 目录之外还要单独盯的会话文件，每轮重新求值：开着标签的 codex 会话。`codex resume` 往原来的
     * rollout 文件里追加，几天前的日期目录不在 [watchedDirs] 里，不单独盯的话续聊旧会话时列表停住。
     */
    private val watchedFiles: () -> List<Path> = { emptyList() },
) : Disposable {
    private val lastSignature = AtomicReference<String?>(null)
    private var future: Future<*>? = null
    private var ticks = 0L

    fun start() {
        lastSignature.set(signature())
        future =
            AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
                ::tick,
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS,
            )
    }

    /**
     * 基础节拍 1 秒，但两件事的节奏不同：
     *
     * - **运行状态**（[onTick]）要跟手，有标签页开着时每拍都跑
     * - **会话库全量比对**（[signature] + [onChange]）成本高得多——本机 620 个 codex
     *   会话文件，一次扫描 60–250ms——维持 3 秒一次即可，新会话晚两秒出现在列表里无所谓
     *
     * 两个回调都直接在本调度线程上跑，不再 invokeLater：它们要做文件 IO，
     * 挪到 EDT 上就是周期性卡顿。切回 EDT 由回调自己在需要时负责。
     */
    @org.jetbrains.annotations.VisibleForTesting
    internal fun tick() {
        ticks++
        val slowTurn = ticks % slowEveryTicks == 0L

        if (slowTurn || runCatching { fastTickWanted() }.getOrDefault(false)) {
            runCatching { onTick() }
        }

        if (!slowTurn) return
        val current = runCatching { signature() }.getOrNull() ?: return
        if (lastSignature.getAndSet(current) == current) return
        onChange()
    }

    /**
     * 被监听目录的廉价指纹：文件完整路径 + 大小 + 修改时间。任一变化即视为会话库有更新。
     *
     * 用完整路径而不只是文件名：pi 的会话目录可由设置切换，用户把会话整体挪到新目录
     * （保留文件属性）再改设置时，只看文件名的指纹一模一样，列表会一直指向旧位置的文件。
     */
    fun signature(): String {
        val inDirs =
            watchedDirs()
                .filter { Files.isDirectory(it) }
                .flatMap { dir ->
                    Files.list(dir).use { stream ->
                        stream
                            .toList()
                            .filter { it.fileName.toString().endsWith(".jsonl") }
                    }
                }
        val extra = runCatching { watchedFiles() }.getOrDefault(emptyList()).filter { Files.isRegularFile(it) }
        return (inDirs + extra).distinct()
            .mapNotNull { file ->
                // 列出与读属性之间文件可能刚被删掉：单独盯的文件允许缺席，不让整轮比对失败
                runCatching {
                    val attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java)
                    "$file:${attrs.size()}:${attrs.lastModifiedTime().toMillis()}"
                }.getOrElse { if (file in extra && file !in inDirs) null else throw it }
            }.sorted()
            .joinToString("|")
    }

    fun watchedDirs(): List<Path> {
        val day = today()
        val codexSessions = codexHome.resolve("sessions")
        return listOf(
            claudeHome.resolve("projects").resolve(claudeProjectDirName()),
            codexSessions.resolve(datePath(day)),
            codexSessions.resolve(datePath(day.minusDays(1))),
            // pi 与 claude 一样按 cwd 分目录，一个项目一个目录，不必按日期回看
            piSessionDir(),
        )
    }

    private fun datePath(date: LocalDate): String = "%04d/%02d/%02d".format(date.year, date.monthValue, date.dayOfMonth)

    override fun dispose() {
        future?.cancel(false)
        future = null
    }

    companion object {
        /** 基础节拍。运行状态的刷新粒度，也是标记出现的最大延迟。 */
        const val DEFAULT_INTERVAL_MS = 1000L

        /** 3 拍一次会话库全量比对，即维持原先的 3 秒节奏。 */
        const val DEFAULT_SLOW_EVERY_TICKS = 3
    }
}
