package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.AgentHomes
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import java.nio.file.Path

/**
 * 一家智能体怎么接上 imux 的会话保温。
 *
 * 保温的规则各家共用，不在这里：什么时候续、续到几点、按钮、倒计时、截止时间按轮顺延，见 KeepaliveRules.kt 与 [CacheKeepaliveService]。
 * 这里只放各家不同的四件事：启动时怎么带上续问器、怎么认出用户自己装的别的保温插件、有没有会吃掉缓存的空闲压缩、去哪找会话记录。
 *
 * 续问器（Claude 是随 `--plugin-dir` 加载的 mod）各家要做的事一样，接入新智能体时照这个约定写它自己的那一份：
 * - 经 imux 会话入口报告（复用会话工具注入的 `IMUX_SESSION_URL`、`IMUX_SESSION_TOKEN`），报文格式见 [parseKeepaliveEvent]：
 *   启动报到 `hello`、每轮结束 `turn`、定时来问 `ask`（模型正在生成时带 `busy`）、续的结果 `result`、会话结束或换掉 `ended`；
 * - 按回复的 `wakeAt` 定时再来问；回复 `warm` 为真时重放最后一次请求续上缓存，不进对话（回复格式见 `KeepaliveReply.toJson`）。
 *
 * 新增智能体时 [forAgent] 的 `when` 逼着表态；支持的那家同时把 [AgentType.supportsCacheKeepalive] 设为真
 * （终端层看开关决定有没有保温按钮，两者由测试钉成一致）。
 */
internal interface KeepaliveFormat {
    /** 用户自己装了并启用的别的保温插件名；有的话 imux 不带续问器、按钮置灰写明由它负责。没有返回 null。 */
    fun otherWarmer(homes: AgentHomes, projectPath: String?): String?

    /**
     * 启动时带上续问器的那份启动配置，[release] 在终端结束或关标签时调用。不管这次会不会开保温都带上：续问器只能在启动时加载，
     * 没开保温时它什么都不做。[otherWarmer] 不为 null 或找不到打包的续问器时不带，只留 [release]。
     */
    fun warmerLaunch(otherWarmer: String?, release: () -> Unit): TerminalLaunchContribution

    /** 这家的空闲自动压缩开着（开着时长档位的缓存会被它压掉，续了也白续）。没有这项的智能体返回 false。 */
    fun idleCompaction(homes: AgentHomes, projectPath: String?): Boolean

    /** 按「工程目录 + 续问器报来的会话 id」直接算出的会话记录位置；还没写出来时为 null，调用方再查会话列表。 */
    fun transcriptOf(homes: AgentHomes, projectPath: String?, sessionId: String): Path?

    companion object {
        /** 这家的保温接法；不支持保温的返回 null。 */
        fun forAgent(agent: AgentType): KeepaliveFormat? = when (agent) {
            AgentType.CLAUDE -> ClaudeKeepalive
            AgentType.CODEX, AgentType.PI, AgentType.FREEHAND -> null
        }
    }
}

/** Claude Code：续问器是 imux 打包的 mod，用 `--plugin-dir` 带上；别的保温插件、空闲压缩、会话记录都按 Claude 的配置目录读。 */
private object ClaudeKeepalive : KeepaliveFormat {
    override fun otherWarmer(homes: AgentHomes, projectPath: String?): String? = otherWarmer(homes.claude, projectPath)

    override fun warmerLaunch(otherWarmer: String?, release: () -> Unit): TerminalLaunchContribution =
        TerminalLaunchContribution(claudePluginDirs = keepaliveModDirs(keepaliveModDir(), otherWarmer), release = release)

    override fun idleCompaction(homes: AgentHomes, projectPath: String?): Boolean = idleCompactionEnabled(homes.claude, projectPath)

    override fun transcriptOf(homes: AgentHomes, projectPath: String?, sessionId: String): Path? =
        claudeTranscriptOf(homes.claude, projectPath, sessionId)
}
