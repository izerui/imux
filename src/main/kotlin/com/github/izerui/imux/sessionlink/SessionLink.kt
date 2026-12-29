package com.github.izerui.imux.sessionlink

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.settings.PluginLanguage
import com.github.izerui.imux.project.cleanupDatedDirectories
import com.github.izerui.imux.project.ensureImuxIgnored
import com.github.izerui.imux.session.ConversationRecordFormat
import com.github.izerui.imux.session.isUserInput
import com.github.izerui.imux.session.transcriptMessage
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 同一工程里会话之间的「看见」与「传话」：查看其他会话、读对方最近的对话、把一段话送进对方会话。
 * 这里只放与 IDE 无关的规则（按轮取对话、传话的开头说明），取数和送达见 [SessionLinkTools]。
 */

/** 一轮对话：用户说的话与这一轮的最终回复。[user] 为 null 是没有用户输入就开始的回复（记录从中间读起、CLI 自己开的一轮）；[ongoing] 为这一轮还没结束。 */
internal data class LinkedExchange(val user: String?, val reply: String?, val ongoing: Boolean)

/** 会话记录里与「按轮取对话」有关的一行：用户输入、助手正文、工具调用。 */
internal sealed interface LinkLine {
    data class User(val text: String) : LinkLine
    data class Reply(val text: String) : LinkLine
    data object Tool : LinkLine
}

/**
 * 用户这一轮只发了附件（图片、文件、音频等）：内容读不到可以省略，但这一轮本身不能丢，否则它的回答会被接到上一个问题下面。
 * 给模型读的，用英文，与工具里其他字段一致。
 */
internal const val ATTACHMENT_ONLY_INPUT = "[attachment only (image, file or audio); its content is not included]"

/**
 * 把一行会话记录认成 [LinkLine]；与对话无关的行为 null。读法沿用会话层的 [ConversationRecordFormat]（四家各一份，
 * 标题、消息导航也用它），不借手机桥接的解码器：桥接是旁路扩展，别的功能不能反过来依赖它。
 * 工具调用行（Claude、Pi 同一条记录里工具前面可能带一段说明）整行算工具调用，那段说明是过程，不算回复。
 */
internal fun linkLine(line: String, agent: AgentType): LinkLine? {
    if (ConversationRecordFormat.forAgent(agent).isToolCallLine(line)) return LinkLine.Tool
    val message = transcriptMessage(line, agent, Int.MAX_VALUE, keepLineBreaks = true, attachmentOnlyPlaceholder = ATTACHMENT_ONLY_INPUT) ?: return null
    return when {
        // 记录标明的过程说明（Codex 的 commentary）不是回复，与手机桥接只转最终回复同一口径
        message.role == "assistant" && message.progressNote -> null
        message.role == "assistant" -> LinkLine.Reply(message.text)
        message.isUserInput() -> LinkLine.User(message.text)
        else -> null
    }
}

/**
 * 按轮取出用户输入与最终回复。最终回复与手机桥接同一口径：最后一次工具调用之后的助手正文，工具调用之前的是过程说明。
 * 记录里看不出一轮结束没有，最后一轮是否进行中由调用方按会话此刻的状态给（[lastOngoing]），之前的轮都已过去。
 */
internal fun linkedExchanges(lines: Sequence<LinkLine>, lastOngoing: Boolean): List<LinkedExchange> {
    val result = mutableListOf<LinkedExchange>()
    var open = false
    var user: String? = null
    val reply = mutableListOf<String>()
    fun flush() {
        if (open) result += LinkedExchange(user, reply.joinToString("\n\n").ifBlank { null }, ongoing = false)
        open = false; user = null; reply.clear()
    }
    for (line in lines) {
        when (line) {
            is LinkLine.User -> { flush(); open = true; user = line.text }
            is LinkLine.Reply -> { if (!open) { open = true; user = null }; reply += line.text }
            LinkLine.Tool -> { if (!open) { open = true; user = null }; reply.clear() }
        }
    }
    flush()
    if (lastOngoing && result.isNotEmpty()) result[result.lastIndex] = result.last().copy(ongoing = true)
    return result
}

/** 读到的最近几轮；[partial] 为记录太长、只读了末尾一段，更早的轮没读到。 */
internal data class LinkedHistory(val exchanges: List<LinkedExchange>, val partial: Boolean)

/** 每次最多读会话记录末尾这么多字节：够几十轮对话，又不会把几十兆的记录整个读进来。 */
internal const val HISTORY_TAIL_BYTES = 8L * 1024 * 1024

/** 单条话的上限：一条回复动辄上万字，太长只给开头，要细节去读记录文件。 */
internal const val EXCHANGE_TEXT_CHARS = 4000

/** 读会话记录末尾，取最近 [limit] 轮。坏行、读不懂的行跳过。 */
internal fun readLinkedHistory(
    agent: AgentType,
    file: Path,
    limit: Int,
    lastOngoing: Boolean = false,
    tailBytes: Long = HISTORY_TAIL_BYTES,
): LinkedHistory {
    val (text, partial) = RandomAccessFile(file.toFile(), "r").use { raf ->
        val start = (raf.length() - tailBytes).coerceAtLeast(0)
        val bytes = ByteArray((raf.length() - start).toInt())
        raf.seek(start)
        raf.readFully(bytes)
        val all = String(bytes, Charsets.UTF_8)
        // 从中间开始读时，第一行多半是半行，丢掉。
        (if (start > 0) all.substringAfter('\n', "") else all) to (start > 0)
    }
    val exchanges = linkedExchanges(text.lineSequence().filter { it.isNotBlank() }.mapNotNull { linkLine(it, agent) }, lastOngoing)
        .takeLast(limit)
        .map { it.copy(user = it.user?.let(::clip), reply = it.reply?.let(::clip)) }
    return LinkedHistory(exchanges, partial)
}

private fun clip(text: String): String = if (text.length <= EXCHANGE_TEXT_CHARS) text else text.take(EXCHANGE_TEXT_CHARS) + "…"

/**
 * 送进对方会话的完整文字：开头说明是哪家、哪个标题的会话发来的，结尾附回话用的工具和发送方的会话编号。
 * 不另加「只当商量」「须用户同意」之类的限制：本意是会话之间分工干活，对方照常按自己 CLI 的规矩和权限处理。
 */
internal fun linkedMessage(
    fromSession: String, fromAgent: AgentType, fromTitle: String, text: String,
    message: (String, List<Any>) -> String, tags: List<String> = emptyList(),
): String {
    val title = if (isLinkedMessageTitle(fromTitle)) fromSession.take(8) else fromTitle
    return buildString {
        append(message("sessionlink.message.header", listOf(fromAgent.displayName, title)))
        if (tags.isNotEmpty()) append(tags.joinToString(",", "\n[", "]"))
        append("\n\n").append(text.trim())
        append("\n\n").append(message("sessionlink.message.footer", listOf(fromSession)))
    }
}

// CLI 可能直接截取第一条传话作为标题。只认消息头的开头，截断或切换语言后也能避免层层引用。
private val linkedHeaderStarts by lazy {
    PluginLanguage.entries.flatMap { language ->
        AgentType.entries.map { agent ->
            ImuxBundle.message(language, "sessionlink.message.header", agent.displayName, "\u0001").substringBefore('\u0001')
        }
    }
}

private fun isLinkedMessageTitle(title: String): Boolean {
    val raw = title.trimStart()
    val withoutOldPrefix = if (raw.startsWith('[')) raw.substringAfter("] ", raw) else raw
    return linkedHeaderStarts.any(withoutOldPrefix::startsWith)
}

/** 传话超过这么多字就不整段发，改为存成文件、发路径（见 [linkedFileText]）。 */
internal const val INLINE_TEXT_CHARS = 8000

/** 存成文件时，消息里照样带上开头这么多字：对方、终端里和手机上看一眼就知道说的是什么。 */
internal const val FILE_PREVIEW_CHARS = 300

/** 长内容存成文件后发给对方的正文：多少字、存在哪、先读全文再处理，再附上开头一段。 */
internal fun linkedFileText(text: String, file: Path, message: (String, List<Any>) -> String): String {
    // 表情占两个位置，正好切在中间时把剩下的半个也去掉
    val preview = text.trim().take(FILE_PREVIEW_CHARS).dropLastWhile(Char::isHighSurrogate).trimEnd()
    return message("sessionlink.message.file", listOf(text.length.toString(), file.toString(), "$preview…"))
}

/**
 * 把一段长内容存到工程的 `.imux/messages/<日期>/<时分秒>-<随机>.md`，返回完整路径。放在工程里，对方读它不会触发权限确认；
 * `.imux/` 不进 Git，过期的日期目录顺手清掉（与手机附件同一套规则）。写不进去就抛出，由调用方如实报告没送出。
 */
internal fun saveLinkedText(root: Path, text: String, now: LocalDateTime = LocalDateTime.now()): Path {
    val base = root.resolve(".imux").resolve("messages")
    val dir = Files.createDirectories(base.resolve(now.toLocalDate().toString()))
    ensureImuxIgnored(root)
    val file = Files.createTempFile(dir, now.format(FILE_TIME) + "-", ".md")
    // 不用 writeString：文字里混进半个残缺字符时它会抛错，整条就发不出去；这样写只把那一个换成问号
    Files.write(file, text.toByteArray())
    cleanupDatedDirectories(base, now.toLocalDate())
    return file.toAbsolutePath()
}

private val FILE_TIME = DateTimeFormatter.ofPattern("HHmmss")

/**
 * 有审查菜单的 CLI（Codex 的 `/review`）菜单此刻开着：屏幕最后一行是菜单的按键提示。开着时送过去的字会落进菜单、可能选中某一项，
 * 所以不送。字面与手机桥接的 `CodexReviewMenu` 底栏同一份（桥接是旁路扩展，这里不能引用它）；Codex 改了底栏，两处一起改。
 */
internal fun reviewMenuOpen(screen: String): Boolean {
    val last = REVIEW_MENU_STYLE.replace(screen, "").lineSequence().map(String::trim).lastOrNull { it.isNotEmpty() } ?: return false
    return last in REVIEW_MENU_FOOTERS
}

private val REVIEW_MENU_STYLE = Regex("""\x1b\[[0-9;:]*m""")
private val REVIEW_MENU_FOOTERS = setOf("enter select · esc back", "enter submit · esc back")
