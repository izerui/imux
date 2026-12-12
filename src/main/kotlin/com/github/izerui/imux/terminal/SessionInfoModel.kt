package com.github.izerui.imux.terminal

import javax.swing.Icon

/** MCP 服务的调用次数：主对话与子代理分开计，画成一根两段的横条。 */
internal data class InfoCalls(val main: Int, val sub: Int = 0)

internal data class InfoRow(
    val title: String,
    val detail: String = "",
    val status: String = "",
    val failed: Boolean = false,
    val location: String? = null,
    val calls: InfoCalls? = null,
    /** 服务下的工具清单；null 表示普通行，清单未知用 children.reported = false。 */
    val children: InfoPage? = null,
    val label: String? = null,
)

/**
 * 会话信息里的一个可折叠分组（MCP、技能、工具）。
 *
 * [reported] 为 false 表示 CLI 还没报上来这类清单，此时显示 [emptyKey] 对应的「尚未取得」，标题旁不写数量；
 * [initiallyOpen] 设置产品中的默认展开状态，用户的选择优先。
 */
internal data class InfoPage(
    val name: String,
    val rows: List<InfoRow>,
    val reported: Boolean = true,
    val emptyKey: String = "session.info.noData",
    val description: String? = null,
    val initiallyOpen: Boolean? = null,
    val showCalls: Boolean = false,
    val historyOnly: Boolean = false,
    val hasSubagents: Boolean = true,
)

/** 头部的一个协作状态图标：结对编程、审查一次、手机。 */
internal data class InfoStatus(
    val icon: Icon,
    val label: String,
    val value: String,
    val on: Boolean,
)

/**
 * 头部与上下文油表要显示的全部内容。[contextFraction] 为 null 表示 CLI 没报占比、也算不出来，
 * 油表只显示 [context] 里的「未上报占比」，进度条留空。
 */
internal data class InfoHeader(
    val cwd: String,
    val branch: String?,
    val model: String?,
    val tokens: String,
    val context: String,
    val contextFraction: Double?,
    val lastRequest: String?,
    val window: String?,
    val statuses: List<InfoStatus>,
    /** 会话终端正在运行，可以往里发 `/compact`；否则「压缩上下文」置灰。 */
    val compactable: Boolean = false,
)
