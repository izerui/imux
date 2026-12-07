package com.github.izerui.imux.terminal

import com.intellij.util.ui.JBUI
import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JPanel
import javax.swing.SwingUtilities

class SessionProgressBarTest {
    /** 模拟里面那条不透明的通知条：底色固定，便于区分「提示条底色」和「进度线」。 */
    private val bannerBackground = Color(0x123456)

    private fun barWithBanner(): javax.swing.JProgressBar =
        sessionProgressBar().apply {
            add(JPanel().apply { isOpaque = true; background = bannerBackground }, BorderLayout.CENTER)
        }

    private fun render(bar: javax.swing.JProgressBar, width: Int): java.awt.image.BufferedImage {
        bar.setSize(width, 32)
        bar.doLayout()
        val image = java.awt.image.BufferedImage(width, 32, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { g -> try { bar.paint(g) } finally { g.dispose() } }
        return image
    }

    @Test
    fun `进度线在浅色和深色主题下分别使用手机提示条的绿色`() {
        SwingUtilities.invokeAndWait {
            val wasDark = !com.intellij.ui.JBColor.isBright()
            val bar = barWithBanner()
            bar.value = 50
            fun renderedColor(dark: Boolean): Int {
                com.intellij.ui.JBColor.setDark(dark)
                return render(bar, 200).getRGB(20, 31) and 0xFFFFFF
            }
            try {
                assertEquals("浅色主题绿色", 0x369650, renderedColor(false))
                assertEquals("深色主题绿色", 0x5FB865, renderedColor(true))
            } finally {
                com.intellij.ui.JBColor.setDark(wasDark)
            }
        }
    }

    @Test
    fun `确定进度画在提示条之上只占底部细线并随宽度变化`() {
        SwingUtilities.invokeAndWait {
            val bar = barWithBanner()
            bar.value = 40
            val image = render(bar, 200)
            val fill = StatusColors.ONLINE.rgb
            val track = bannerBackground.rgb
            val lineTop = 32 - JBUI.scale(2)
            for (y in 0 until lineTop) {
                for (x in 0 until image.width) {
                    assertEquals("提示条底色保持不变 ($x, $y)", track, image.getRGB(x, y))
                }
            }
            assertEquals(fill, image.getRGB(79, lineTop))
            assertEquals(fill, image.getRGB(79, 31))
            assertEquals(track, image.getRGB(80, 31))
            val resized = render(bar, 400)
            assertEquals(fill, resized.getRGB(159, 31))
            assertEquals(track, resized.getRGB(160, 31))
            bar.value = 0
            assertEquals(track, render(bar, 200).getRGB(1, 31))
            bar.value = 100
            assertEquals(fill, render(bar, 200).getRGB(199, 31))
        }
    }

    @Test
    fun `未知进度清除旧细线并在再次上报后恢复细线`() {
        SwingUtilities.invokeAndWait {
            val bar = barWithBanner()
            bar.value = 100
            val fill = StatusColors.ONLINE.rgb
            val track = bannerBackground.rgb
            assertEquals(fill, render(bar, 200).getRGB(100, 31))
            bar.isIndeterminate = true
            try {
                val image = render(bar, 200)
                for (y in 0 until image.height) {
                    for (x in 0 until image.width) {
                        assertEquals("未知进度只剩提示条底色 ($x, $y)", track, image.getRGB(x, y))
                    }
                }
            } finally {
                bar.isIndeterminate = false
            }
            bar.value = 40
            val image = render(bar, 200)
            assertEquals(fill, image.getRGB(79, 31))
            assertEquals(track, image.getRGB(80, 31))
        }
    }

    @Test
    fun `进度线在六百毫秒内从旧值过渡到新值`() {
        assertEquals(0.05, progressLineFraction(0.05, 0.8, 0), 1e-9)
        assertEquals(0.8, progressLineFraction(0.05, 0.8, 600), 1e-9)
        val middle = progressLineFraction(0.05, 0.8, 300)
        org.junit.Assert.assertTrue("先快后慢，中点应已越过线性中点：$middle", middle > (0.05 + 0.8) / 2 && middle < 0.8)
    }

    @Test
    fun `超出时长或负时长时夹在两端`() {
        assertEquals(0.05, progressLineFraction(0.05, 0.8, -5), 1e-9)
        assertEquals(0.8, progressLineFraction(0.05, 0.8, 10_000), 1e-9)
    }
}
