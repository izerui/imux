package com.github.izerui.imux.terminal

import com.github.izerui.imux.launch.CodexToolRow

import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.InlayModel
import com.intellij.execution.process.ConsoleHighlighter
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.markup.TextAttributes
import java.awt.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.lang.reflect.Proxy
import javax.swing.SwingUtilities

class CodexToolLineTest {
    private inline fun <reified T> stub(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T

    @Test fun `深浅主题随背景减淡工具文字，状态按终端配色，耗时保持次要色`() {
        fun checkTheme(fg: Color, bg: Color) {
            val palette = mapOf(ConsoleHighlighter.GREEN to Color.GREEN, ConsoleHighlighter.RED to Color.RED,
                ConsoleHighlighter.YELLOW to Color.YELLOW)
            val scheme = stub<EditorColorsScheme> { method, args ->
                when (method) {
                    "getDefaultForeground" -> fg
                    "getDefaultBackground" -> bg
                    "getAttributes" -> TextAttributes().apply { foregroundColor = palette[args[0]] }
                    else -> error(method)
                }
            }
            fun colors(status: String) = buildMap<String, Color> {
                toolFragments(scheme, "• echo ✓  $status", status) { part, color -> put(part, color) }
            }
            val success = colors("✓ 20ms")
            val muted = success.getValue(" echo ✓  ")
            assertEquals(true, muted.red in 1..254 && kotlin.math.abs(muted.red - fg.red) < 128)
            assertEquals(muted, success[" 20ms"])
            assertEquals(Color.GREEN, success["•"])
            assertEquals(Color.GREEN, success["✓"])
            val failure = colors("✗ exit 2 · 1.2s")
            assertEquals(Color.RED, failure["✗ exit 2"])
            assertEquals(muted, failure[" · 1.2s"])
            assertEquals(muted, colors("…")["…"])
            assertEquals(Color.YELLOW, colors("interrupted")["•"])
        }
        checkTheme(Color.WHITE, Color.BLACK)
        checkTheme(Color.BLACK, Color.WHITE)
    }

    @Test fun `替换工具只重画一行，流式回答期间保留，结束时释放`() {
        SwingUtilities.invokeAndWait {
            var text = "• Working (1s • esc to interrupt)"
            var created = 0
            var repainted = 0
            var disposed = 0
            val row = stub<Inlay<*>> { name, _ ->
                when (name) {
                    "getOffset" -> 0
                    "isValid" -> disposed == 0
                    "repaint" -> repainted++
                    "dispose" -> disposed++
                    else -> error(name)
                }
            }
            val model = stub<InlayModel> { name, args ->
                assertEquals("addBlockElement", name)
                assertEquals(true, args[2])
                created++
                row
            }
            val document = stub<Document> { name, _ ->
                when (name) {
                    "getCharsSequence" -> text
                    "getLineCount" -> 1
                    "getLineStartOffset" -> 0
                    "getLineEndOffset" -> text.length
                    "addDocumentListener" -> null
                    else -> error(name)
                }
            }
            val editor = stub<Editor> { name, _ ->
                when (name) {
                    "getDocument" -> document
                    "getInlayModel" -> model
                    "isDisposed" -> false
                    else -> error(name)
                }
            }
            val line = CodexToolLine()
            line.bind(editor)
            line.show(CodexToolRow("first", "…"))
            line.show(CodexToolRow("first", "✓ 10ms"))
            line.show(CodexToolRow("second", "…"))
            line.show(CodexToolRow("second", "✗ 55ms"))
            assertEquals(1, created)
            assertEquals(3, repainted)
            text = "• partial answer"
            line.show(CodexToolRow("third", "…"))
            assertEquals(4, repainted)
            assertEquals(0, disposed)
            line.show(null)
            line.bind(null)
            assertEquals(1, disposed)
        }
    }

    @Test fun `工具行跟着对话末尾的运行提示移动，输入框和状态栏不参与定位`() {
        val screen = mutableListOf("› TEST_QUERY", "", "◦ Working (1s • esc to interrupt)", "", "─────", "› draft", "─────", "gpt")
        assertEquals(2, codexActivityRow(screen.size, line = screen::get))
        screen.addAll(2, listOf("• echo one  ✓ 71ms", "", "• idea.build  ✓ 82ms", ""))
        screen[6] = "• Working (3s • esc to interrupt)"
        assertEquals(6, codexActivityRow(screen.size, line = screen::get))
        screen[6] = "◦ Working (3s • esc to …"
        assertEquals(6, codexActivityRow(screen.size, line = screen::get))
        screen[6] = "• FINAL_ANSWER"
        assertNull(codexActivityRow(screen.size, keepPosition = true, line = screen::get))
        assertEquals(7, codexActivityRow(screen.size, line = screen::get))
    }

    @Test fun `没有英文运行提示时在当前输入框上方显示，不回到旧的运行提示`() {
        val screen = listOf("• Working (1s • esc to interrupt)", "› earlier", "• 准备检查", "",
            "─────", "› draft", "second line", "─────", "shortcuts")
        assertEquals(3, codexActivityRow(screen.size, line = screen::get))
        assertNull(codexActivityRow(screen.size, keepPosition = true, line = screen::get))
    }
}
