package com.github.izerui.imux.terminal

import javax.swing.Icon

/** 调用次数：会话记录里主对话与子代理分开计，界面上只显示合计 [total]。 */
internal data class InfoCalls(val main: Int, val sub: Int = 0) {
    val total: Int get() = main + sub
}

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
 * 会话信息里的一个分段（MCP、技能、其他工具），或某个 MCP 服务下的工具清单。
 *
 * [reported] 为 false 表示 CLI 还没报上来这类清单：列表显示 [emptyKey] 对应的「尚未取得」，分段上不写数量。
 */
internal data class InfoPage(
    val name: String,
    val rows: List<InfoRow>,
    val reported: Boolean = true,
    val emptyKey: String = "session.info.noData",
    val showCalls: Boolean = false,
    /** 仅从调用记录补出的条目，不代表服务目录或 CLI 上报的清单。 */
    val historyOnly: Boolean = false,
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
 * 仍显示已知的用量，进度条留空。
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
    /** 估算的上下文缓存失效时刻；null 时不显示这一行。 */
    val cache: com.github.izerui.imux.session.PromptCacheEstimate? = null,
    /** 整个会话（含子代理）累计的缓存命中拆分；null 时上下文条单色、不显示图例。 */
    val sessionHit: com.github.izerui.imux.session.CacheHit? = null,
    val windowSource: com.github.izerui.imux.session.WindowSource? = null,
)
