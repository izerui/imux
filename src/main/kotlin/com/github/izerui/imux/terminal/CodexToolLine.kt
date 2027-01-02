package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.CodexToolRow
import com.intellij.execution.process.ConsoleHighlighter
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Graphics
import java.awt.Point
import java.awt.Rectangle
import javax.swing.SwingUtilities

/** 普通终端只读。用编辑器的块嵌入在对话与运行提示之间留一行，不写入终端缓冲区。仅在 EDT 使用。 */
internal class CodexToolLine(private val foldedStatuses: Map<String, String>? = null) : EditorCustomElementRenderer, DocumentListener {
    private var editor: Editor? = null
    private var listener: Disposable? = null
    private var inlay: Inlay<*>? = null
    private val label by lazy {
        SimpleColoredComponent().apply {
            isOpaque = false
            ipad = JBUI.emptyInsets()
        }
    }
    private data class Span(val start: Int, val end: Int, val color: Color)
    private val marks = mutableMapOf<Span, RangeHighlighter>()
    private var row: CodexToolRow? = null
    private var queued = false

    fun bind(next: Editor?) {
        if (editor === next) return
        listener?.let(Disposer::dispose)
        marks.values.forEach { it.dispose() }
        marks.clear()
        removeLine()
        editor = next
        listener = next?.let {
            val binding = Disposer.newDisposable("Codex tool line")
            it.document.addDocumentListener(this, binding)
            if (foldedStatuses != null) {
                it.scrollingModel.addVisibleAreaListener({ refresh() }, binding)
                ApplicationManager.getApplication().messageBus.connect(binding).subscribe(
                    EditorColorsManager.TOPIC, EditorColorsListener { refresh() },
                )
                refresh()
            }
            binding
        }
        if (row != null) place()
    }

    fun show(value: CodexToolRow?) {
        row = value
        if (value == null) removeLine() else place()
    }

    private fun removeLine() {
        val old = inlay
        inlay = null
        if (old?.isValid == true) old.dispose()
    }

    override fun documentChanged(event: DocumentEvent) = refresh()

    private fun refresh() {
        // 终端重画时原嵌入点可以仍然有效，但已经不在当前对话末尾。
        if (queued || (row == null && foldedStatuses.isNullOrEmpty() && marks.isEmpty())) return
        queued = true
        SwingUtilities.invokeLater {
            queued = false
            if (row != null) place(redraw = false)
            val current = editor?.takeUnless { it.isDisposed } ?: return@invokeLater
            if (!foldedStatuses.isNullOrEmpty()) colorVisibleRows(current, foldedStatuses)
        }
    }

    // 只维护可见区域的高亮。滚动、终端重绘和主题切换时复用仍然匹配的范围。
    private fun colorVisibleRows(current: Editor, statuses: Map<String, String>) {
        val view = current.scrollingModel.visibleArea
        val doc = current.document
        val first = current.xyToLogicalPosition(Point(0, view.y)).line
        val last = current.xyToLogicalPosition(Point(0, view.y + view.height)).line
        val wanted = mutableSetOf<Span>()
        val text = doc.charsSequence
        for (i in first..minOf(last, doc.lineCount - 1)) {
            val start = doc.getLineStartOffset(i)
            val line = text.subSequence(start, doc.getLineEndOffset(i)).trimEnd()
            if (!line.startsWith("• ")) continue
            val summary = line.substring(2).trimStart()
            val status = statuses[summary] ?: continue
            var offset = start
            toolFragments(current.colorsScheme, line.toString(), status) { part, color ->
                wanted.add(Span(offset, offset + part.length, color))
                offset += part.length
            }
        }
        marks.entries.removeIf { (span, mark) ->
            val remove = !mark.isValid || span !in wanted || mark.startOffset != span.start || mark.endOffset != span.end
            if (remove) mark.dispose()
            remove
        }
        for (span in wanted) marks.getOrPut(span) {
            current.markupModel.addRangeHighlighter(
                span.start, span.end, HighlighterLayer.SELECTION - 1,
                TextAttributes(span.color, null, null, null, 0), HighlighterTargetArea.EXACT_RANGE,
            )
        }
    }

    private fun place(redraw: Boolean = true) {
        val current = editor?.takeUnless { it.isDisposed } ?: return
        val doc = current.document
        val text = doc.charsSequence
        val previous = inlay?.takeIf { it.isValid }
        val anchor = codexActivityRow(doc.lineCount, keepPosition = previous != null) { index ->
            text.subSequence(doc.getLineStartOffset(index), doc.getLineEndOffset(index))
        }
        val offset = anchor?.let(doc::getLineStartOffset)
        if (offset == null || previous?.offset == offset) {
            if (redraw) previous?.repaint()
            return
        }
        removeLine()
        inlay = current.inlayModel.addBlockElement(offset, true, true, 0, this)
    }

    override fun calcWidthInPixels(inlay: Inlay<*>) = inlay.editor.scrollingModel.visibleArea.width.coerceAtLeast(1)
    override fun calcHeightInPixels(inlay: Inlay<*>) = inlay.editor.lineHeight

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        val value = row ?: return
        val editor = inlay.editor
        val scheme = editor.colorsScheme
        label.font = scheme.getFont(EditorFontType.CONSOLE_PLAIN)
        val width = (editor.scrollingModel.visibleArea.width - targetRegion.x).coerceAtLeast(1)
        label.clear()
        val text = "• " + value.fit(width, g.getFontMetrics(label.font)::stringWidth)
        toolFragments(scheme, text, value.status) { part, color ->
            label.append(part, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color))
        }
        label.setSize(width, targetRegion.height)
        val copy = g.create(targetRegion.x, targetRegion.y, width, targetRegion.height)
        try { label.paint(copy) } finally { copy.dispose() }
    }
}

internal fun toolFragments(scheme: EditorColorsScheme, text: String, status: String, append: (String, Color) -> Unit) {
    val muted = ColorUtil.mix(scheme.defaultForeground, scheme.defaultBackground, 0.30)
    val accent = when (status.firstOrNull()) {
        '✓' -> scheme.getAttributes(ConsoleHighlighter.GREEN)?.foregroundColor ?: JBColor.GREEN
        '✗' -> scheme.getAttributes(ConsoleHighlighter.RED)?.foregroundColor ?: JBColor.RED
        '…' -> muted
        else -> scheme.getAttributes(ConsoleHighlighter.YELLOW)?.foregroundColor ?: JBColor.ORANGE
    }
    val mark = when (status.firstOrNull()) {
        '✓' -> "✓"
        '✗' -> status.substringBefore(" · ")
        else -> ""
    }
    val split = text.length - status.length
    append(text.take(1), accent)
    append(text.substring(1, split), muted)
    if (mark.isNotEmpty()) append(mark, accent)
    if (status.length > mark.length) append(status.drop(mark.length), muted)
}

/** 以输入框上沿为对话边界。流式回复会撤掉运行提示，此时原位更新，首次绘制用输入框前的空行。 */
internal fun codexActivityRow(count: Int, keepPosition: Boolean = false, line: (Int) -> CharSequence): Int? {
    val first = maxOf(0, count - 120)
    for (index in count - 1 downTo first) {
        val row = line(index).trim()
        if (row.startsWith("›") || row.startsWith("❯")) {
            if (index == 0) continue
            val border = line(index - 1).trim()
            if (border.length < 3 || !border.all { it == '─' }) continue
            val above = (index - 2 downTo first).firstOrNull { line(it).isNotBlank() }
            if (above != null && isActivity(line(above).trim())) return above
            if (keepPosition) return null
            return if (index >= 2 && line(index - 2).isBlank()) index - 2 else index - 1
        }
        if (isActivity(row)) return index
    }
    return null
}

private fun isActivity(row: CharSequence): Boolean =
    (row.startsWith("• ") || row.startsWith("◦ ")) &&
        (row.startsWith("Working (", 2) || row.contains("esc to interrupt"))
