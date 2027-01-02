package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.CodexToolRow
import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import java.awt.Graphics
import java.awt.Rectangle
import javax.swing.SwingUtilities

/** 普通终端只读。用编辑器的块嵌入在对话与运行提示之间留一行，不写入终端缓冲区。仅在 EDT 使用。 */
internal class CodexToolLine : EditorCustomElementRenderer, DocumentListener {
    private var editor: Editor? = null
    private var listener: Disposable? = null
    private var inlay: Inlay<*>? = null
    private val label = JBLabel()
    private var row: CodexToolRow? = null
    private var queued = false

    fun bind(next: Editor?) {
        if (editor === next) return
        listener?.let(Disposer::dispose)
        removeLine()
        editor = next
        listener = next?.let {
            val binding = Disposer.newDisposable("Codex tool line")
            it.document.addDocumentListener(this, binding)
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

    override fun documentChanged(event: DocumentEvent) {
        // 工具通知可能先于原生运行提示到达。只在还没找到位置时等下一帧。
        if (row == null || queued || inlay?.isValid == true) return
        queued = true
        SwingUtilities.invokeLater {
            queued = false
            if (row != null) place()
        }
    }

    private fun place() {
        val current = editor?.takeUnless { it.isDisposed } ?: return
        val doc = current.document
        val text = doc.charsSequence
        val row = codexActivityRow(doc.lineCount) { index ->
            text.subSequence(doc.getLineStartOffset(index), doc.getLineEndOffset(index))
        } ?: return
        val offset = doc.getLineStartOffset(row)
        if (inlay?.isValid == true && inlay?.offset == offset) {
            inlay?.repaint()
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
        label.foreground = scheme.defaultForeground
        val width = (editor.scrollingModel.visibleArea.width - targetRegion.x).coerceAtLeast(1)
        label.text = "• " + value.fit(width, g.getFontMetrics(label.font)::stringWidth)
        label.setSize(width, targetRegion.height)
        val copy = g.create(targetRegion.x, targetRegion.y, width, targetRegion.height)
        try { label.paint(copy) } finally { copy.dispose() }
    }
}

/** 从终端尾部定位 Codex 的活动行，不依赖对话内容或用户输入的行数。 */
internal fun codexActivityRow(count: Int, line: (Int) -> CharSequence): Int? =
    (count - 1 downTo maxOf(0, count - 120)).firstOrNull { index ->
        val row = line(index).trimStart()
        (row.startsWith("• ") || row.startsWith("◦ ")) &&
            (row.startsWith("Working (", 2) || row.contains("esc to interrupt"))
    }
