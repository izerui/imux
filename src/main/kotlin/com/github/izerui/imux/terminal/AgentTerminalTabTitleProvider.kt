package com.github.izerui.imux.terminal

import com.github.izerui.imux.session.SessionMetadata
import com.intellij.openapi.fileEditor.impl.EditorTabTitleProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.HtmlChunk
import com.intellij.openapi.vfs.VirtualFile

class AgentTerminalTabTitleProvider : EditorTabTitleProvider {

    override fun getEditorTabTitle(project: Project, file: VirtualFile): String? =
        (file as? AgentTerminalVirtualFile)?.let {
            val tags = SessionMetadata.getInstance(project)[it.tagKey].joinToString(",")
            fitTaggedTitle(it.tabTitle, tags, MAX_TAB_TITLE_LENGTH, { s -> s.codePointCount(0, s.length) }, ::ellipsizeTabTitle)
        }

    override fun getEditorTabTooltipHtml(
        project: Project,
        virtualFile: VirtualFile,
    ): HtmlChunk? =
        (virtualFile as? AgentTerminalVirtualFile)?.let {
            val tags = SessionMetadata.getInstance(project)[it.tagKey]
            if (tags.isEmpty()) HtmlChunk.text(it.tabTitle)
            else HtmlChunk.text("[${tags.joinToString(",")}] ${it.tabTitle}")
        }
}

/** 标签页上最多显示多少个字符，超出的截掉。 */
internal const val MAX_TAB_TITLE_LENGTH = 20

/** 短标题把剩余空间让给标签，长标题至少保留一半空间。列表按像素量，标签页按字符数。 */
internal fun fitTaggedTitle(
    title: String,
    tags: String,
    budget: Int,
    width: (String) -> Int,
    truncate: (String, Int) -> String,
): String {
    fun fit(text: String, room: Int) = if (width(text) <= room) text else truncate(text, room)
    val room = budget - minOf(width(title), budget / 2) - width("[] ")
    if (tags.isEmpty() || room < width("…")) return fit(title, budget)
    val prefix = "[${fit(tags, room)}] "
    return prefix + fit(title, budget - width(prefix))
}

/**
 * 标签页上要显示的标题：太长的截断补省略号。
 *
 * 会话标题由 CLI 生成，长短完全不受控，一句话摘要动辄二三十字，标签页会被撑得占满
 * 整条标签栏，把别的会话挤出可视区。只在这里截：窗口标题、会话列表用的仍是
 * [AgentTerminalVirtualFile.tabTitle] 里那份完整标题。
 */
internal fun ellipsizeTabTitle(title: String, max: Int = MAX_TAB_TITLE_LENGTH): String {
    if (title.codePointCount(0, title.length) <= max) return title
    // 按 code point 而不是 char 切：emoji 是代理对，从中间切开会显示成乱码方块。
    val end = title.offsetByCodePoints(0, max - 1)
    return title.substring(0, end).trimEnd() + "…"
}
