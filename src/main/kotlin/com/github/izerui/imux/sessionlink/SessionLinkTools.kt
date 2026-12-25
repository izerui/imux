package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.nio.file.Path

/** 工程里一个开着的会话标签此刻的样子（快照）。[sessionId] 为 null 是 CLI 还在启动、没有会话编号。 */
internal data class LinkedTab(
    val tabId: String,
    val sessionId: String?,
    val agent: AgentType,
    val title: String,
    /** 终端里的 CLI 还在运行（没退出）。 */
    val running: Boolean,
    val active: Boolean = false,
    val waiting: Boolean = false,
    val progress: String? = null,
    val progressPercent: Int? = null,
    val reportedAt: Long? = null,
    val transcript: Path? = null,
)

/**
 * 往对方终端送一次文字的结果。[NOT_READY] 是终端在、但输入框还收不了（CLI 刚启动），稍后可再试；
 * [MENU_OPEN] 是对方开着菜单（Codex 的 `/review`），字会落进菜单，没有送；
 * [WAITING] 是对方正等用户确认或回答，字会被当成对确认框的回答，没有送。
 * 这两种都在每次真正写入终端前当场看：重试期间对方可能刚弹出确认或打开菜单。
 */
internal enum class LinkSubmit { SUBMITTED, NOT_READY, OFFLINE, MENU_OPEN, WAITING }

/**
 * `imux_session` 里会话之间的三个工具：看其他会话、读对方最近的对话、发给对方。
 * 取数与送达都由外面注入（IDE 里的接法见 [ideSessionLinkTools]），这里只管规则与回给模型的内容。
 */
internal class SessionLinkTools(
    private val selfTabId: String,
    private val tabs: suspend () -> List<LinkedTab>,
    /** 按会话编号找本工程的会话记录（开着的、关了的都算）：哪家与记录文件；找不到为 null。 */
    private val transcriptOf: suspend (String) -> Pair<AgentType, Path>?,
    private val editedFiles: suspend (AgentType, Path) -> List<String>,
    /** 读最近几轮；最后一个参数为最后一轮还在进行（对方此刻正在干活）。 */
    private val history: suspend (AgentType, Path, Int, Boolean) -> LinkedHistory,
    /** 写入对方终端；写之前当场核对对方没在等确认、没开菜单（见 [LinkSubmit]）。 */
    private val submit: suspend (tabId: String, text: String) -> LinkSubmit,
    private val message: (String, List<Any>) -> String,
    private val rateLimit: LinkRateLimit = LinkRateLimit(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun list(): McpToolResult {
        val all = tabs()
        val self = all.firstOrNull { it.tabId == selfTabId }
        val mine = self?.let { filesOf(it) }.orEmpty()
        val sessions = JsonArray()
        for (tab in all) {
            if (tab.tabId == selfTabId) continue
            val files = filesOf(tab)
            sessions.add(JsonObject().apply {
                tab.sessionId?.let { addProperty("session_id", it) }
                addProperty("agent", tab.agent.cli)
                addProperty("title", tab.title)
                addProperty("state", stateOf(tab))
                tab.progress?.let { text ->
                    add("progress", JsonObject().apply {
                        addProperty("message", text)
                        tab.progressPercent?.let { addProperty("percent", it) }
                        tab.reportedAt?.let { addProperty("minutes_ago", (clock() - it).coerceAtLeast(0) / 60_000) }
                    })
                }
                add("edited_files", strings(files.take(MAX_LISTED_FILES)))
                if (files.size > MAX_LISTED_FILES) addProperty("edited_files_total", files.size)
                val overlap = files.filter { it in mine }
                if (overlap.isNotEmpty()) add("overlaps_with_you", strings(overlap))
                tab.transcript?.let { addProperty("transcript_path", it.toString()) }
            })
        }
        return McpToolResult(JsonObject().apply {
            add("you", JsonObject().apply { self?.sessionId?.let { addProperty("session_id", it) } })
            add("sessions", sessions)
        })
    }

    suspend fun read(sessionId: String, limit: Int?): McpToolResult {
        val turns = (limit ?: DEFAULT_TURNS).coerceIn(1, MAX_TURNS)
        val (agent, file) = transcriptOf(sessionId) ?: return failure("unknown_session")
        val working = tabs().firstOrNull { it.sessionId == sessionId }?.let { it.running && it.active } == true
        val read = orNull { history(agent, file, turns, working) } ?: return failure("transcript_unreadable")
        return McpToolResult(JsonObject().apply {
            addProperty("session_id", sessionId)
            addProperty("agent", agent.cli)
            addProperty("transcript_path", file.toString())
            add("turns", JsonArray().apply {
                read.exchanges.forEach { turn ->
                    add(JsonObject().apply {
                        turn.user?.let { addProperty("user", it) }
                        turn.reply?.let { addProperty("reply", it) }
                        if (turn.ongoing) addProperty("ongoing", true)
                    })
                }
            })
            if (read.partial) addProperty("partial", true)
        })
    }

    suspend fun send(sessionId: String, text: String): McpToolResult {
        if (text.isBlank()) return failure("empty_text")
        if (text.length > MAX_TEXT_CHARS) return failure("text_too_long")
        val all = tabs()
        val self = all.firstOrNull { it.tabId == selfTabId }
        val target = all.firstOrNull { it.sessionId == sessionId } ?: return failure("not_open")
        if (target.tabId == selfTabId) return failure("self")
        // 按人的直观感受：终端没在运行（还在启动、已结束）一律按不在线，不重试、不排队、不等启动。
        if (!target.running || target.sessionId == null) return failure("offline")
        // 对方正等用户确认（权限确认、提问、审批）：送过去的话会被当成对确认框的回答，不送。
        // 这里先挡一次，免得白占频率额度；真正把关在 submit 里，每次写入前当场再看。
        if (target.waiting) return failure("target_waiting_for_user")
        // 对方要能回话，必须知道这边的会话编号；还没有编号时（刚启动）先不发。
        val from = self?.sessionId ?: return failure("sender_unknown")
        if (!rateLimit.tryAcquire(from, sessionId)) return failure("rate_limited")
        val full = linkedMessage(from, self.agent, self.title, text, message)
        repeat(SUBMIT_ATTEMPTS) { attempt ->
            when (submit(target.tabId, full)) {
                LinkSubmit.SUBMITTED -> return McpToolResult(JsonObject().apply {
                    addProperty("delivered", true)
                    addProperty("session_id", sessionId)
                })
                LinkSubmit.OFFLINE -> return failure("offline")
                LinkSubmit.MENU_OPEN -> return failure("target_menu_open")
                LinkSubmit.WAITING -> return failure("target_waiting_for_user")
                LinkSubmit.NOT_READY -> if (attempt < SUBMIT_ATTEMPTS - 1) pause(SUBMIT_RETRY_MILLIS)
            }
        }
        return failure("not_ready")
    }

    private suspend fun filesOf(tab: LinkedTab): List<String> =
        tab.transcript?.let { orNull { editedFiles(tab.agent, it) } }.orEmpty()

    private fun stateOf(tab: LinkedTab): String = when {
        !tab.running -> "exited"
        tab.sessionId == null -> "starting"
        tab.waiting -> "waiting_for_user"
        tab.active -> "working"
        else -> "idle"
    }

    /** 读文件出错只当读不到；协程取消照常往外抛，不能被当成「读不到」吞掉。 */
    private inline fun <T> orNull(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun failure(reason: String) = McpToolResult(JsonObject().apply { addProperty("reason", reason) }, failed = true)

    private fun strings(values: List<String>) = JsonArray().apply { values.forEach(::add) }

    companion object {
        const val DEFAULT_TURNS = 10
        const val MAX_TURNS = 50
        const val MAX_TEXT_CHARS = 8000
        private const val MAX_LISTED_FILES = 100
        /** 输入框刚启动收不了字时再试几次（约 3 秒），仍不行就如实回报，不排队。 */
        private const val SUBMIT_ATTEMPTS = 5
        private const val SUBMIT_RETRY_MILLIS = 600L
    }
}
