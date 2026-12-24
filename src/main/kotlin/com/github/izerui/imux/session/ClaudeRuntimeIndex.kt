package com.github.izerui.imux.session

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * 一个正在运行的 Claude 进程所对应的会话。
 *
 * @param kind `interactive` 或 `bg`（后台 agent）
 * @param status `busy` 正在干活、`shell` 回答已打完但后台命令还在跑、
 *   `idle` 等待新输入、`waiting` 等待用户确认
 */
data class ClaudeRuntimeSession(
    val sessionId: String,
    val pid: Long,
    val kind: String?,
    val status: String?,
    val cwd: String?,
    val waitingFor: String? = null,
    val entrypoint: String? = null,
) {
    /**
     * `claude -p` 与 Agent SDK 起的无头进程（`entrypoint` 为 `sdk-cli`、`sdk-ts` 等）。
     *
     * 插件自己的轨迹生成、peer 审查就是这种进程，同样在项目目录里写运行态文件，
     * 带工具时还会走 `busy -> idle`。但它们不是用户的会话：`--no-session-persistence`
     * 不落会话文件，永远进不了列表，被当成「一轮跑完」标上的未读就再也清不掉。
     */
    val isHeadless: Boolean get() = entrypoint?.startsWith("sdk-") == true

    val isBackground: Boolean get() = kind == "bg"

    /** 弹出了权限确认或选择框，这一轮停下等用户操作。 */
    val isWaiting: Boolean get() = status == WAITING

    /**
     * 前台轮次还在执行，用于轮次通知与结对审查。
     *
     * `busy` -> `shell` 时本轮回答已结束，手机仍应及时收到回复；
     * 后台任务的运行标记由 [isRunning] 独立判断。
     *
     * `waiting` 同样不算：那是 CLI 弹出了权限确认或选择框，对话已经停下等用户操作。
     * 继续转菊花会让人以为它还在跑，而实际上不去点一下它永远不会动。
     */
    val isBusy: Boolean
        get() =
            status != null && status != "idle" && status != SHELL && status != WAITING

    /** 标签与窗口运行数：后台命令尚未结束时仍显示执行中。 */
    val isRunning: Boolean get() = isBusy || status == SHELL

    /** 这一轮的回答已打完，但后台命令还在跑（跑完会自动开始新的一轮）：标签图标仍在转、保温照常持续的就是这种状态。 */
    val isAwaitingBackground: Boolean get() = status == SHELL

    /** 会话被这个进程占着。resume 一个未空闲的后台会话会被 CLI 拒绝。 */
    val isOccupied: Boolean get() = status != null && status != "idle"

    private companion object {
        const val SHELL = "shell"
        const val WAITING = "waiting"
    }
}

/** 后台进程仍占着会话时，Claude CLI 会拒绝另一个 resume。 */
internal fun ClaudeRuntimeSession?.blocksResume(): Boolean =
    this != null && isBackground && isOccupied

/**
 * 读取 `~/.claude/sessions/` 下的每个 json——Claude Code 为每个运行中的进程写的运行态文件。
 *
 * （注意：注释里不要写 `sessions` 加斜杠星号的通配路径。Kotlin 的块注释可以嵌套，
 * 那个斜杠星号会开启一个嵌套注释，导致外层 KDoc 永远闭合不了。）
 *
 * 这是「会话此刻在干什么」的一手信息，由 CLI 自己维护并实时更新。它同时解决三件事：
 *
 * 1. `kind=bg` 且 `status!=idle` 时 resume 会被 CLI 拒绝
 *    （`Session ... is currently running as a background agent`），可提前拦住
 * 2. `status` 的 `busy -> idle` 跃迁就是「这一轮跑完了」，比从会话文件反推可靠
 * 3. 文件对应的进程仍存在，可据此显示运行中标记
 *
 * 只覆盖**活着的进程**（本机实测 13 个文件对应几百个历史会话），因此是补充而非替代。
 * 进程崩溃可能留下残留文件，故校验 pid 存活，并排除启动时间晚于文件的复用 pid。
 * 此索引只读取 Claude 运行态；Codex 与 Pi 的状态来源不经过这里。
 */
class ClaudeRuntimeIndex(
    private val claudeHome: Path,
    private val isProcessAlive: (Long) -> Boolean = ::defaultIsProcessAlive,
    private val processStartedAt: (Long) -> Instant? = { pid ->
        ProcessHandle.of(pid).flatMap { it.info().startInstant() }.orElse(null)
    },
) {

    /**
     * @param projectPath 只保留 cwd 等于它的进程；传 null 则不过滤。
     *
     * 必须按项目过滤：这个目录是全机器共享的，本机实测常年同时跑着五六个不同项目的
     * claude。不过滤的话，每个 IDE 窗口都会为所有项目的会话弹提醒，而那些会话不在
     * 本项目的列表里，连标题都查不到，只能显示一串会话 id。
     *
     * cwd 缺失的一律排除：判不出归属就不该认领。
     */
    fun load(projectPath: String? = null): Map<String, ClaudeRuntimeSession> {
        val dir = claudeHome.resolve("sessions")
        if (!Files.isDirectory(dir)) return emptyMap()

        return runCatching {
            Files.list(dir).use { stream ->
                stream.toList()
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                    .mapNotNull { readOne(it) }
                    .filterNot { it.isHeadless }
                    .filter {
                        projectPath == null ||
                            it.cwd?.let { cwd -> claudeCwdBelongsToProject(cwd, projectPath) } == true
                    }
                    .filter { isProcessAlive(it.pid) }
                    .associateBy { it.sessionId }
            }
        }.getOrElse {
            LOG.warn("读取 Claude 运行态目录失败", it)
            emptyMap()
        }
    }

    private fun readOne(file: Path): ClaudeRuntimeSession? = runCatching {
        // 先取时间，避免读到旧内容后 CLI 刚好重写文件，新 mtime 掩盖旧记录。
        val modifiedAt = runCatching { Files.getLastModifiedTime(file).toInstant() }.getOrNull()
        val record = JsonParser.parseString(Files.readString(file)).asJsonObject
        val sessionId = record.stringOf("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        val pid = record.longOf("pid") ?: return null
        val startedAt = runCatching { processStartedAt(pid) }.getOrNull()
        // 不匹配命令名：原生 claude 和 node/npm 都合法。macOS、Linux、Windows 统一
        // 使用 JDK 启动时间，不解析 CLI 平台相关的 procStart；缺少信息时退回存活校验。
        // 为低精度文件时间留 2 秒余量，只排除可证实的 PID 复用，不按文件年龄淘汰空闲会话。
        if (modifiedAt != null && startedAt != null && startedAt.isAfter(modifiedAt.plusSeconds(2))) return null

        ClaudeRuntimeSession(
            sessionId = sessionId,
            pid = pid,
            kind = record.stringOf("kind"),
            status = record.stringOf("status"),
            cwd = record.stringOf("cwd"),
            waitingFor = record.stringOf("waitingFor"),
            entrypoint = record.stringOf("entrypoint"),
        )
    }.getOrNull()

    private fun JsonObject.stringOf(key: String): String? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        return runCatching { element.asString.trim() }.getOrNull()
    }

    /** 新版 CLI 写数字 pid，旧记录可能是字符串，两种都接受。 */
    private fun JsonObject.longOf(key: String): Long? {
        val element = get(key) ?: return null
        if (!element.isJsonPrimitive) return null
        return runCatching { element.asLong }.getOrNull()
            ?: runCatching { element.asString.trim().toLong() }.getOrNull()
    }

    private companion object {
        val LOG = logger<ClaudeRuntimeIndex>()
    }
}

internal fun claudeCwdBelongsToProject(
    cwd: String,
    projectPath: String,
    isWindows: Boolean = SystemInfo.isWindows,
): Boolean {
    val current = codexCwdKey(cwd, isWindows).trimEnd('/')
    val project = codexCwdKey(projectPath, isWindows).trimEnd('/')
    return current == project || current.startsWith("$project/.claude/worktrees/")
}

private fun defaultIsProcessAlive(pid: Long): Boolean =
    runCatching { ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }.getOrDefault(false)
