package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.model.AgentType
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.nio.file.Path

/**
 * 工程里一个开着的会话标签此刻的样子（快照）。
 *
 * [sessionId] 是 CLI 自己的会话编号。Codex、Freehand 说过第一句话才有编号，刚打开、还没说过话时为 null（Claude、Pi 由 imux 在启动时
 * 定好，一打开就有）。没有编号不等于没启动：它照样能收消息，所以对外一律用 [address] 找它。
 */
internal data class LinkedTab(
    val tabId: String,
    val sessionId: String?,
    val agent: AgentType,
    val title: String,
    /** 终端里的 CLI 还在运行（没退出）。 */
    val running: Boolean,
    /** 终端还没启动起来。 */
    val starting: Boolean = false,
    val active: Boolean = false,
    val waiting: Boolean = false,
    val progress: String? = null,
    val progressPercent: Int? = null,
    val reportedAt: Long? = null,
    val transcript: Path? = null,
) {
    /** 给模型用来指这个会话的编号：有会话编号用会话编号，还没有就用标签编号（标签开着期间不变）。 */
    val address: String get() = sessionId ?: tabId

    /** [id] 指的是不是这个会话。标签编号一直认：对方说过第一句话、有了会话编号之后，之前拿到的标签编号照样能用。 */
    fun isAddressedBy(id: String): Boolean = id == tabId || id == sessionId
}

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
    /** 把一段长内容存成对方读得到的文件，返回完整路径；存不了就抛出。 */
    private val saveText: suspend (String) -> Path,
    private val message: (String, List<Any>) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun list(): McpToolResult {
        val all = tabs()
        val self = all.firstOrNull { it.tabId == selfTabId }
        val sessions = JsonArray()
        for (tab in all) {
            if (tab.tabId == selfTabId) continue
            val files = filesOf(tab)
            sessions.add(JsonObject().apply {
                addProperty("session_id", tab.address)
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
                tab.transcript?.let { addProperty("transcript_path", it.toString()) }
            })
        }
        return McpToolResult(JsonObject().apply {
            add("you", JsonObject().apply { self?.let { addProperty("session_id", it.address) } })
            add("sessions", sessions)
        })
    }

    suspend fun read(sessionId: String, limit: Int?): McpToolResult {
        val turns = (limit ?: DEFAULT_TURNS).coerceIn(1, MAX_TURNS)
        val tab = tabs().firstOrNull { it.isAddressedBy(sessionId) }
        val (agent, file) = transcriptOf(tab?.sessionId ?: sessionId)
            // 开着、还没说过话：没有记录可读，是「还没有对话」，不是「没有这个会话」。
            ?: return if (tab != null) noTurnsYet(tab) else failure("unknown_session")
        val working = tab != null && tab.running && tab.active
        val read = orNull { history(agent, file, turns, working) } ?: return failure("transcript_unreadable")
        return McpToolResult(JsonObject().apply {
            // 用标签编号来读的，也回它现在的会话编号：模型要深挖记录文件、续聊时用得上，标签编号在 CLI 那边查不到。
            addProperty("session_id", tab?.address ?: sessionId)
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

    private fun noTurnsYet(tab: LinkedTab) = McpToolResult(JsonObject().apply {
        addProperty("session_id", tab.address)
        addProperty("agent", tab.agent.cli)
        add("turns", JsonArray())
    })

    suspend fun send(sessionId: String, text: String): McpToolResult {
        if (text.isBlank()) return failure("empty_text")
        val all = tabs()
        val self = all.firstOrNull { it.tabId == selfTabId }
        val target = all.firstOrNull { it.isAddressedBy(sessionId) } ?: return failure("not_open")
        if (target.tabId == selfTabId) return failure("self")
        // 按人的直观感受：终端没在运行（还在启动、已结束）一律按不在线，不重试、不排队、不等启动。
        // 开着、还没说过话的会话是在线的：用户常常只打开标签，由别的会话给它派第一件活。
        if (!target.running) return failure("offline")
        // 对方正等用户确认（权限确认、提问、审批）：送过去的话会被当成对确认框的回答，不送。
        // 这里先挡一次，明显送不了就不必去试；真正把关在 submit 里，每次写入前当场再看。
        if (target.waiting) return failure("target_waiting_for_user")
        // 对方要能回话，必须知道这边是哪个会话；自己的标签已经关了就不发。
        if (self == null) return failure("sender_unknown")
        // 太长的不整段发：各家收消息都有自己的上限（Codex 的命令行在 Windows 上最紧，Claude Code 的 mod 一次最多取 4 MiB，超了会悄悄丢掉），
        // 对方的上下文也会一下子被占满。存成文件、发路径，长短都送得到，发送方不用管。
        val saved = if (text.length <= INLINE_TEXT_CHARS) null else orNull { saveText(text) } ?: return failure("file_write_failed")
        val body = if (saved == null) text else linkedFileText(text, saved, message)
        val full = linkedMessage(self.address, self.agent, self.title, body, message)
        repeat(SUBMIT_ATTEMPTS) { attempt ->
            when (submit(target.tabId, full)) {
                LinkSubmit.SUBMITTED -> return McpToolResult(JsonObject().apply {
                    addProperty("delivered", true)
                    addProperty("session_id", target.address)
                    saved?.let { addProperty("sent_as_file", it.toString()) }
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
        tab.starting -> "starting"
        !tab.running -> "exited"
        tab.waiting -> "waiting_for_user"
        tab.active -> "working"
        else -> "idle"
    }

    /** 读写文件出错只当没读到、没存成；协程取消照常往外抛，不能被当成出错吞掉。 */
    private inline fun <T> orNull(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun failure(reason: String) = McpToolResult(JsonObject().apply { addProperty("reason", reason) }, failed = true)

    private fun strings(values: List<String>) = JsonArray().apply { values.forEach(::add) }

    companion object {
        const val DEFAULT_TURNS = 10
        const val MAX_TURNS = 50
        private const val MAX_LISTED_FILES = 100
        /** 输入框刚启动收不了字时再试几次（约 3 秒），仍不行就如实回报，不排队。 */
        private const val SUBMIT_ATTEMPTS = 5
        private const val SUBMIT_RETRY_MILLIS = 600L
    }
}
