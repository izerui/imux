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
    fun accent(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xC96442, 0xD97757)
            AgentType.CODEX -> JBColor(0x0E8A6C, 0x10A37F)
            AgentType.PI -> JBColor(0x5B606B, 0xC9CCD6)
        }

    /** 斜切色带的渐变两端：左上浅、右下深。 */
    fun gradient(agent: AgentType): Pair<Color, Color> =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xE8916F, 0xE8916F) to JBColor(0xA9503A, 0x9C4A35)
            AgentType.CODEX -> JBColor(0x5BC7A6, 0x5BC7A6) to JBColor(0x0B6B53, 0x0B5E4B)
            AgentType.PI -> JBColor(0x9AA0AB, 0xE9EBF0) to JBColor(0x3C404A, 0x6F7480)
        }

    fun buttonBackground(agent: AgentType): Color =
        when (agent) {
            AgentType.CLAUDE -> JBColor(0xA9503A, 0xA9503A)
            AgentType.CODEX -> JBColor(0x0B7A5F, 0x0B7A5F)
            AgentType.PI -> JBColor(0x4A4F5A, 0xC9CCD6)
        }

    fun buttonForeground(agent: AgentType): Color =
        when (agent) {
            AgentType.PI -> JBColor(0xFFFFFF, 0x1E1F22)
            else -> JBColor(0xFFFFFF, 0xFFFFFF)
        }
}
