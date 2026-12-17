package com.github.izerui.imux.icons

import com.github.izerui.imux.model.AgentType
import com.intellij.ui.JBColor
import java.awt.Color

/**
 * 各智能体的品牌色：选中行的底色、预览头部和会话信息弹窗的斜切色带、活动条、主按钮都用它。
 *
 * `AllIcons` 和平台 Named Color 里没有第三方品牌色，只能在这里定义；每个颜色都给了亮 / 暗两套
 * （[JBColor]），随 IDE 主题切换。主按钮底色比品牌色深一档，保证白字对比度 ≥ 4.5:1；Pi 的品牌色是银灰，
 * 暗色主题下按钮用浅底深字。
 */
object AgentBrand {
    /** 一种颜色的亮 / 暗两套取值。IDE 里包成 [JBColor]；会话报告页（网页）直接用这两个十六进制值，保证两边同一张色表。 */
    data class Shade(val light: Int, val dark: Int) {
        fun color(): Color = JBColor(light, dark)

        fun lightHex(): String = "#%06X".format(light)

        fun darkHex(): String = "#%06X".format(dark)
    }

    fun accentShade(agent: AgentType): Shade =
        when (agent) {
            AgentType.CLAUDE -> Shade(0xC96442, 0xD97757)
            AgentType.CODEX -> Shade(0x0E8A6C, 0x10A37F)
            AgentType.PI -> Shade(0x5B606B, 0xC9CCD6)
            // freehand 的 logo 以橙色为主（favicon.svg 的 #FF8A2A），浅色主题压深一点保证对比
            AgentType.FREEHAND -> Shade(0xD9631E, 0xFF8A2A)
        }

    fun accent(agent: AgentType): Color = accentShade(agent).color()

    /** 斜切色带的渐变两端：左上浅、右下深。 */
    fun gradientShades(agent: AgentType): Pair<Shade, Shade> =
        when (agent) {
            AgentType.CLAUDE -> Shade(0xE8916F, 0xE8916F) to Shade(0xA9503A, 0x9C4A35)
            AgentType.CODEX -> Shade(0x5BC7A6, 0x5BC7A6) to Shade(0x0B6B53, 0x0B5E4B)
            AgentType.PI -> Shade(0x9AA0AB, 0xE9EBF0) to Shade(0x3C404A, 0x6F7480)
            // logo 的暖色段：黄（#FFC42E）到玫红（#FF4D8D）
            AgentType.FREEHAND -> Shade(0xFFC42E, 0xFFC42E) to Shade(0xD93A75, 0xC7346A)
        }

    fun gradient(agent: AgentType): Pair<Color, Color> = gradientShades(agent).let { (from, to) -> from.color() to to.color() }

    fun buttonBackground(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xA9503A, 0xA9503A)
            AgentType.CODEX -> JBColor(0x0B7A5F, 0x0B7A5F)
            AgentType.PI -> JBColor(0x4A4F5A, 0xC9CCD6)
            AgentType.FREEHAND -> JBColor(0xC2551A, 0xC2551A)
        }

    fun buttonForeground(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE, AgentType.CODEX, AgentType.FREEHAND -> JBColor(0xFFFFFF, 0xFFFFFF)
            // 暗色主题下 Pi 的按钮底是浅灰，字要反过来用深色
            AgentType.PI -> JBColor(0xFFFFFF, 0x1E1F22)
        }
}
