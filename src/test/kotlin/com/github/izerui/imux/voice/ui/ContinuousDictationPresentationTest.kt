package com.github.izerui.imux.voice.ui

import com.github.izerui.imux.voice.VoiceSettings
import com.intellij.icons.AllIcons
import com.intellij.ide.ui.laf.darcula.DarculaLaf
import com.intellij.mock.MockApplication
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.util.Disposer
import com.intellij.ui.IconManager
import com.intellij.ui.icons.CoreIconManager
import com.intellij.ui.plaf.beg.BegMenuItemUI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.UIManager

class ContinuousDictationPresentationTest {
    @Test
    fun `右键菜单刷新后开启和关闭状态都保留麦克风图标`() {
        SwingUtilities.invokeAndWait { verifyPresentation() }
    }

    private fun verifyPresentation() {
        val disposable = Disposer.newDisposable()
        val originalLaf = UIManager.getLookAndFeel()
        val icons = CoreIconManager()
        var activatedIcons = false
        try {
            // 与仓库的原生预览测试使用同一主题；字体、边距和图标槽宽均取平台默认值。
            UIManager.setLookAndFeel(DarculaLaf())
            IconManager.activate(icons)
            // activate 在已有管理器时是 no-op，不能把其它测试的管理器关掉。
            activatedIcons = IconManager.getInstance() === icons
            val app = MockApplication(disposable)
            ApplicationManager.setApplication(app, disposable)
            app.registerService(com.intellij.ui.ExperimentalUI::class.java, object : com.intellij.ui.ExperimentalUI() {
                override fun saveCurrentValueAndReapplyDefaultLaf() = Unit
            })
            val settings = VoiceSettings()
            app.registerService(VoiceSettings::class.java, settings)
            app.registerService(ActionManager::class.java, EventActionManager())
            val action: AnAction = ContinuousDictationAction()
            val presentation = Presentation().apply { icon = AllIcons.CodeWithMe.CwmMicOn }
            val event = AnActionEvent.createEvent(
                DataContext.EMPTY_CONTEXT, presentation, "ImuxSessionTreePopup", ActionUiKind.POPUP, null,
            )
            action.update(event)
            val off = presentation.icon
            assertNotNull("关闭时保留麦克风", off)
            settings.update { it.copy(stopAfterSend = false) }
            action.update(event)
            val on = presentation.icon
            assertFalse("设置页开启持续听写后发送不应停止", settings.state.stopAfterSend)
            assertNotNull("开启时保留带对号的麦克风", on)
            assertNotSame("开启时图标应出现对号", off, on)
            assertEquals("切换后宽度不能跳动", off!!.iconWidth, on!!.iconWidth)
            assertEquals("切换后高度不能跳动", off.iconHeight, on.iconHeight)
            assertEquals("不能撑宽菜单图标列", 16, on.iconWidth)
            assertEquals("不能撑高菜单行", 16, on.iconHeight)
            assertFalse("不能再让平台添加选中底框", action is Toggleable)
            assertFalse(Toggleable.isSelected(presentation))
            action.actionPerformed(event)
            action.update(event)
            assertTrue("再点一次关闭持续听写", settings.state.stopAfterSend)
            assertSame("关闭后恢复原图标", off, presentation.icon)
            assertTrue("模式切换不改变自动发送", settings.state.autoSubmit)

            // 对话和设置页写入同一配置后，菜单下一次刷新必须跟着变化。
            com.github.izerui.imux.voice.continuousDictationSettings(settings, true)
            action.update(event)
            assertSame(on, presentation.icon)
            verifyNativeMenuLayout(presentation.text, off, on)
            verifyRenderedIcons(off, on)
        } finally {
            try {
                Disposer.dispose(disposable)
            } finally {
                try {
                    if (activatedIcons) IconManager.deactivate()
                } finally {
                    UIManager.setLookAndFeel(originalLaf)
                }
            }
        }
    }

    private data class MenuRendering(val image: BufferedImage, val textBounds: Rectangle)

    private fun verifyNativeMenuLayout(text: String, off: Icon, on: Icon) {
        assertTrue("必须使用动作刷新后的真实文案", text.isNotBlank())
        val referenceIcon = AllIcons.CodeWithMe.CwmMicOn
        assertEquals("参考麦克风宽度", 16, referenceIcon.iconWidth)
        assertEquals("参考麦克风高度", 16, referenceIcon.iconHeight)
        val popup = JPopupMenu()
        fun render(icon: Icon): MenuRendering {
            val item = JMenuItem(text, icon).apply { setUI(BegMenuItemUI()) }
            popup.add(item)
            try {
                // 使用原生 preferredSize，不设置图标槽、文字间距或菜单宽度。
                item.setSize(item.preferredSize)
                item.doLayout()
                fun paint(): BufferedImage {
                    val image = BufferedImage(item.width, item.height, BufferedImage.TYPE_INT_ARGB)
                    val graphics = image.createGraphics()
                    try {
                        item.paint(graphics)
                    } finally {
                        graphics.dispose()
                    }
                    return image
                }
                val image = paint()
                val foreground = item.foreground
                val recolored = try {
                    // 仅改变文字颜色，两次真实绘制的差异就是字形像素，无需反射私有布局。
                    item.foreground = if (foreground.rgb == Color.MAGENTA.rgb) Color.CYAN else Color.MAGENTA
                    paint()
                } finally {
                    item.foreground = foreground
                }
                var left = image.width
                var right = -1
                var top = image.height
                var bottom = -1
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    if (image.getRGB(x, y) != recolored.getRGB(x, y)) {
                        left = minOf(left, x)
                        right = maxOf(right, x)
                        top = minOf(top, y)
                        bottom = maxOf(bottom, y)
                    }
                }
                assertTrue("原生菜单必须实际绘出文字，不能拿空白图片比较", right >= left && bottom >= top)
                return MenuRendering(image, Rectangle(left, top, right - left + 1, bottom - top + 1))
            } finally {
                popup.remove(item)
            }
        }

        val reference = render(referenceIcon)
        val offMenu = render(off)
        val onMenu = render(on)
        // 故意加宽图标作反例，确认原生布局和像素判据能发现额外图标列。
        val wideMenu = render(object : Icon {
            override fun getIconWidth() = referenceIcon.iconWidth + 20
            override fun getIconHeight() = referenceIcon.iconHeight
            override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) =
                referenceIcon.paintIcon(c, g, x, y)
        })

        val rows = listOf("Reference 16x16" to reference, "OFF" to offMenu, "ON" to onMenu, "Wide control" to wideMenu)
        val labels = rows.map { (label, menu) -> "$label (x=${menu.textBounds.x})" }
        val font = requireNotNull(UIManager.getFont("MenuItem.font")) { "原生菜单字体未初始化" }
        val metrics = popup.getFontMetrics(font)
        val labelWidth = labels.maxOf(metrics::stringWidth) + 16
        val rowHeight = maxOf(rows.maxOf { it.second.image.height }, metrics.height) + 16
        val preview = BufferedImage(labelWidth + rows.maxOf { it.second.image.width } + 16, rowHeight * rows.size, BufferedImage.TYPE_INT_RGB)
        val graphics = preview.createGraphics()
        try {
            graphics.color = Color(0x25262A)
            graphics.fillRect(0, 0, preview.width, preview.height)
            graphics.font = font
            rows.forEachIndexed { index, (_, menu) ->
                val y = index * rowHeight + 8
                graphics.color = Color.WHITE
                graphics.drawString(labels[index], 8, y + metrics.ascent)
                graphics.drawImage(menu.image, labelWidth, y, null)
            }
        } finally {
            graphics.dispose()
        }
        val output = File("build/reports/continuous-dictation-menu.png")
        java.nio.file.Files.createDirectories(output.toPath().parent)
        assertTrue("菜单预览 PNG 必须成功写出", ImageIO.write(preview, "png", output))

        for ((state, menu) in listOf("OFF" to offMenu, "ON" to onMenu)) {
            assertEquals("$state 文字不能被额外图标列推向右侧", reference.textBounds.x, menu.textBounds.x)
            assertEquals("$state 文字必须完整绘制", reference.textBounds.width, menu.textBounds.width)
            assertEquals("$state 文字高度不能改变", reference.textBounds.height, menu.textBounds.height)
            assertEquals("$state 原生菜单不能额外增宽", reference.image.width, menu.image.width)
            assertEquals("$state 原生菜单不能额外增高", reference.image.height, menu.image.height)
        }
        assertTrue("加宽对照必须触发原生菜单文字右移，否则本测试不能识别额外图标列", wideMenu.textBounds.x > reference.textBounds.x)
        assertTrue("加宽对照必须使原生菜单变宽", wideMenu.image.width > reference.image.width)
    }

    private fun verifyRenderedIcons(off: javax.swing.Icon, on: javax.swing.Icon) {
        val preview = java.awt.image.BufferedImage(440, 220, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val canvas = preview.createGraphics()
        try {
            for ((column, dark) in listOf(false, true).withIndex()) {
                canvas.color = if (dark) java.awt.Color(0x25262A) else java.awt.Color(0xF7F8FA)
                canvas.fillRect(column * 220, 0, 220, 220)
                canvas.color = if (dark) java.awt.Color.WHITE else java.awt.Color.DARK_GRAY
                canvas.drawString(if (dark) "Dark" else "Light", column * 220 + 16, 24)
                for (scale in listOf(1, 2)) {
                    fun render(icon: javax.swing.Icon): java.awt.image.BufferedImage {
                        val themed = com.intellij.openapi.util.IconLoader.getDarkIcon(icon, dark)
                        val image = java.awt.image.BufferedImage(
                            themed.iconWidth * scale, themed.iconHeight * scale, java.awt.image.BufferedImage.TYPE_INT_ARGB,
                        )
                        val graphics = image.createGraphics()
                        try {
                            graphics.scale(scale.toDouble(), scale.toDouble())
                            themed.paintIcon(null, graphics, 0, 0)
                        } finally {
                            graphics.dispose()
                        }
                        return image
                    }
                    val offImage = render(off)
                    val onImage = render(on)
                    fun greenPixels(image: java.awt.image.BufferedImage): Int =
                        (0 until image.height).sumOf { y ->
                            (0 until image.width).count { x ->
                                val color = java.awt.Color(image.getRGB(x, y), true)
                                color.alpha > 30 && color.green > color.red + 15 && color.green > color.blue + 15
                            }
                        }
                    assertEquals("关闭时没有绿色对号 dark=$dark scale=$scale", 0, greenPixels(offImage))
                    assertTrue("开启时必须实际画出绿色对号 dark=$dark scale=$scale", greenPixels(onImage) > 0)
                    assertTrue("麦克风不能空白", (0 until 8 * scale).any { x ->
                        (0 until offImage.height).any { y -> offImage.getRGB(x, y).ushr(24) > 0 }
                    })
                    for (x in 0 until 8 * scale) {
                        for (y in 0 until offImage.height) {
                            assertEquals("对号不能改变麦克风主体", offImage.getRGB(x, y), onImage.getRGB(x, y))
                        }
                    }
                    if (scale == 2) {
                        canvas.drawString("OFF", column * 220 + 16, 58)
                        canvas.drawString("ON", column * 220 + 118, 58)
                        canvas.drawImage(offImage, column * 220 + 16, 80, 80, 80, null)
                        canvas.drawImage(onImage, column * 220 + 118, 80, 80, 80, null)
                    }
                }
            }
        } finally {
            canvas.dispose()
        }
        val output = java.io.File("build/reports/continuous-dictation-icons.png")
        java.nio.file.Files.createDirectories(output.toPath().parent)
        assertTrue("图标预览 PNG 必须成功写出", javax.imageio.ImageIO.write(preview, "png", output))
    }

    /** 仅满足事件构造所需的服务；动作刷新、图标和选中状态均执行真实实现。 */
    private class EventActionManager : ActionManager() {
        override fun getId(action: AnAction): String? = null
        override fun getAction(id: String): AnAction? = null
        override fun getActionOrStub(id: String): AnAction? = null
        override fun getActionIds(prefix: String): Array<String> = emptyArray()
        override fun getActionIdList(prefix: String): List<String> = emptyList()
        override fun isGroup(id: String): Boolean = false
        override fun getKeyboardShortcut(id: String): KeyboardShortcut? = null
        override fun registerAction(id: String, action: AnAction) = error("Not used")
        override fun registerAction(id: String, action: AnAction, pluginId: PluginId?) = error("Not used")
        override fun unregisterAction(id: String) = error("Not used")
        override fun replaceAction(id: String, action: AnAction) = error("Not used")
        override fun createActionPopupMenu(place: String, group: ActionGroup): ActionPopupMenu = error("Not used")
        override fun createActionToolbar(place: String, group: ActionGroup, horizontal: Boolean): ActionToolbar = error("Not used")
        override fun addTimerListener(listener: TimerListener) = error("Not used")
        override fun removeTimerListener(listener: TimerListener) = error("Not used")
        override fun tryToExecute(
            action: AnAction, event: java.awt.event.InputEvent?, context: java.awt.Component?,
            place: String?, now: Boolean,
        ): com.intellij.openapi.util.ActionCallback = error("Not used")
    }
}
