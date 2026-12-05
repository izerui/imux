package com.github.izerui.imux.icons

/**
 * 提示与按钮的色调，图标上色（[AgentIcons.tinted]）与终端提示条共用。
 *
 * 严重程度：黄 > 蓝 > 绿，叠放时严重的在上。
 * [LIVE] 是红色，只给右上角正在录音、出声的麦克风与喇叭当按钮底色用，不表示出错，提示条不用它（排最后）。
 */
enum class NoticeTone(internal val rank: Int) { WARNING(3), INFO(2), SUCCESS(1), LIVE(0) }
