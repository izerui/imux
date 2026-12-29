package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.mcp.McpToolResult
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.TagOperation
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
    /** 由别的会话的 AI 开出来的：不能再开新的。 */
    val openedByAgent: Boolean = false,
    val tags: List<String> = emptyList(),
    /** CLI 的显示标题可能来自上一条传话，只有独立保存的名字能用于署名。 */
    val taskTitle: String? = null,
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

/** 显式任务名与空会话的候选名分开传递，候选名只从加署名、转文件前的正文取。 */
internal class TaskName(val assigned: String?, text: String) {
    val initial = assigned ?: text.trimStart().lineSequence().first()
        .take(60).dropLastWhile(Char::isHighSurrogate).trimEnd()
}

/**
 * 开新标签的结果。[Failed] 是没开成；[Busy] 是 IDE 正开着对话框、没去开；[Preparing] 是已经在开、等了一阵还没开出来
 * （多半是用户中途打开了对话框），之后仍会开出来，不能再开一次。
 */
internal sealed interface LinkOpen {
    data class Opened(val tabId: String) : LinkOpen
    data object Preparing : LinkOpen
    data object Busy : LinkOpen
    data object Failed : LinkOpen
}

/**
 * `imux_session` 里会话之间的工具。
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
    private val submit: suspend (tabId: String, text: String, title: TaskName) -> LinkSubmit,
    private val nameSelf: suspend (String) -> String?,
    /** 把一段长内容存成对方读得到的文件，返回完整路径；存不了就抛出。 */
    private val saveText: suspend (String) -> Path,
    /** 能开哪几家：设置里启用、当前平台能用的。 */
    private val openable: () -> List<AgentType>,
    /** 开一个新标签并切过去，第二个参数是随启动带上的第一句话（没有为 null）。 */
    private val openTab: suspend (AgentType, String?, List<String>, String?) -> LinkOpen,
    private val editTags: suspend (String, TagOperation, List<String>) -> Pair<String, List<String>?>?,
    private val storedTags: suspend (String) -> List<String>,
    private val message: (String, List<Any>) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun setTitle(title: String): McpToolResult {
        val address = nameSelf(title) ?: return failure("session_closed")
        return McpToolResult(JsonObject().apply {
            addProperty("session_id", address)
            addProperty("title", title)
        })
    }

    suspend fun setTags(id: String?, operation: TagOperation, tags: List<String>): McpToolResult {
        val (address, updated) = editTags(id ?: selfTabId, operation, tags) ?: return failure("unknown_session")
        if (updated == null) return failure("too_many_tags")
        return McpToolResult(JsonObject().apply {
            addProperty("session_id", address)
            add("tags", strings(updated))
        })
    }

    suspend fun list(tags: List<String> = emptyList()): McpToolResult {
        val all = tabs()
        val self = all.firstOrNull { it.tabId == selfTabId }
        val sessions = JsonArray()
        for (tab in all) {
            if (tab.tabId == selfTabId || !tab.tags.containsAll(tags)) continue
            val files = filesOf(tab)
            sessions.add(JsonObject().apply {
                addProperty("session_id", tab.address)
                addProperty("agent", tab.agent.cli)
                addProperty("title", tab.title)
                add("tags", strings(tab.tags))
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
            add("you", JsonObject().apply {
                self?.let {
                    addProperty("session_id", it.address)
                    addProperty("title", it.title)
                }
                add("tags", strings(self?.tags.orEmpty()))
            })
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
            add("tags", strings(tab?.tags ?: storedTags(sessionId)))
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
        add("tags", strings(tab.tags))
        add("turns", JsonArray())
    })

    suspend fun send(sessionId: String, text: String, title: String? = null): McpToolResult {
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
        val taskName = TaskName(title, text)
        val (full, saved) = compose(self, text) ?: return failure("file_write_failed")
        repeat(SUBMIT_ATTEMPTS) { attempt ->
            when (submit(target.tabId, full, taskName)) {
                LinkSubmit.SUBMITTED -> return McpToolResult(JsonObject().apply {
                    addProperty("delivered", true)
                    addProperty("session_id", target.address)
                    add("tags", strings(target.tags))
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

    /**
     * 开一个 [agentCli] 的新会话，[text] 是交代的第一件事（没有就只开标签）。第一件事随启动命令带上，不等它起来再送：
     * 刚打开的终端收不了消息，等待与重试都省了。开出来的会话不能再开新的，免得一个接一个开下去；要不要开由用户说了算（写在工具说明里）。
     */
    suspend fun open(agentCli: String, text: String?, tags: List<String> = emptyList(), title: String? = null): McpToolResult {
        val self = tabs().firstOrNull { it.tabId == selfTabId } ?: return failure("sender_unknown")
        if (self.openedByAgent) return failure("opened_by_another_session")
        val agent = openable().firstOrNull { it.cli == agentCli }
            ?: return failure("agent_not_enabled") { add("available", strings(openable().map { it.cli })) }
        val task = text?.takeIf { it.isNotBlank() }
        val (full, saved) = if (task == null) null to null else compose(self, task) ?: return failure("file_write_failed")
        val initialTitle = task?.let { TaskName(title, it).initial } ?: title
        val tabId = when (val opened = openTab(agent, full, tags, initialTitle)) {
            is LinkOpen.Opened -> opened.tabId
            LinkOpen.Busy -> return failure("ide_busy")
            LinkOpen.Failed -> return failure("open_failed")
            LinkOpen.Preparing -> return McpToolResult(JsonObject().apply { addProperty("opened", false); addProperty("still_opening", true) })
        }
        // 标签开了不等于 CLI 起来了：没装、配置有误时它马上退出，标签随之关闭。看到它跑起来、过一会儿还在，才算开成。
        var tab = tabs().firstOrNull { it.tabId == tabId }
        var checks = 0
        while (tab != null && !tab.running && checks++ < START_CHECKS) {
            pause(START_CHECK_MILLIS)
            tab = tabs().firstOrNull { it.tabId == tabId }
        }
        if (tab != null && tab.running) {
            pause(SETTLE_MILLIS)
            tab = tabs().firstOrNull { it.tabId == tabId }
        }
        // 标签没了：CLI 一起来就退出，或者用户刚好自己关了，这里分不清，不说死是哪一种。
        if (tab == null) return failure("tab_closed")
        return McpToolResult(JsonObject().apply {
            addProperty("opened", true)
            addProperty("title", tab.title)
            add("tags", strings(tab.tags))
            addProperty("session_id", tab.address)
            addProperty("agent", agent.cli)
            // 终端要显示出来才启动：窗口最小化时可能还没跑起来，用户看到这个标签时会照常启动、照常带着第一件事。
            addProperty("running", tab.running)
            addProperty("task_given", task != null)
            saved?.let { addProperty("sent_as_file", it.toString()) }
        })
    }

    /**
     * 送给对方的完整文字，太长时存成文件（第二项是文件路径）；存不了为 null。
     * 太长的不整段发：各家收消息都有自己的上限（Codex 的命令行在 Windows 上最紧，Claude Code 的 mod 一次最多取 4 MiB，超了会悄悄丢掉），
     * 对方的上下文也会一下子被占满。存成文件、发路径，长短都送得到，发送方不用管。
     */
    private suspend fun compose(self: LinkedTab, text: String): Pair<String, Path?>? {
        val saved = if (text.length <= INLINE_TEXT_CHARS) null else orNull { saveText(text) } ?: return null
        val body = if (saved == null) text else linkedFileText(text, saved, message)
        return linkedMessage(self.address, self.agent, self.taskTitle, body, message, self.tags) to saved
    }

    /** 读写文件出错只当没读到、没存成；协程取消照常往外抛，不能被当成出错吞掉。 */
    private inline fun <T> orNull(block: () -> T): T? =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun failure(reason: String, more: JsonObject.() -> Unit = {}) =
        McpToolResult(JsonObject().apply { addProperty("reason", reason); more() }, failed = true)

    private fun strings(values: List<String>) = JsonArray().apply { values.forEach(::add) }

    companion object {
        const val DEFAULT_TURNS = 10
        const val MAX_TURNS = 50
        private const val MAX_LISTED_FILES = 100
        /** 输入框刚启动收不了字时再试几次（约 3 秒），仍不行就如实回报，不排队。 */
        private const val SUBMIT_ATTEMPTS = 5
        private const val SUBMIT_RETRY_MILLIS = 600L
        /** 新标签等它启动最多约 10 秒；跑起来后再看 2 秒，没装、配置有误的 CLI 这时已经退出。 */
        private const val START_CHECKS = 20
        private const val START_CHECK_MILLIS = 500L
        private const val SETTLE_MILLIS = 2_000L
    }
}
