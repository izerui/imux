package com.github.izerui.imux.keepalive

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.session.AgentHomes
import com.github.izerui.imux.session.freehandJournalOf
import com.github.izerui.imux.terminal.TerminalLaunchContribution
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * 一家智能体怎么接上 imux 的会话保温。
 *
 * 保温的规则各家共用，不在这里：什么时候续、续到几点、按钮、倒计时、截止时间按轮顺延，见 KeepaliveRules.kt 与 [CacheKeepaliveService]。
 * 这里只放各家不同的六件事：启动时怎么带上续问器、怎么认出用户自己装的别的保温插件、有没有会吃掉缓存的空闲压缩、去哪找会话记录、
 * 一轮结束后是不是还有后台任务在跑、按钮上点名这家的两句话（[texts]）。
 *
 * 续问器（Claude 是随 `--plugin-dir` 加载的 mod）各家要做的事一样，接入新智能体时照这个约定写它自己的那一份：
 * - 经 imux 会话入口报告（复用会话工具注入的 `IMUX_SESSION_URL`、`IMUX_SESSION_TOKEN`），每次都报自己眼下的**完整状态**，
 *   报文格式见 [parseKeepaliveReport]：当前会话、有没有一轮在进行、是否停在确认上等人（从几点起）、最近一轮结束的时刻、缓存作废了几次（压缩、换模型）、
 *   当前缓存里最后做完的那次请求、正在生成的请求、最近一次续的结果；种类分报状态 `state`、到点来问 `ask`（续的结果也是状态里的一项，随 `state` 报）。
 *   状态一变（会话开始或结束、主对话的一次请求做完、一轮结束、压缩、换模型、接口换了）就报一份；
 * - 每份报告带这次运行的实例标识和只增不减的编号，在取状态的那一刻编好；imux 只认更新的那份，所以不必担心报告乱序；
 * - 回复带对应报告的编号（格式见 `KeepaliveReply.toJson`），续问器只认它最后发出的那份的回复；按回复的 `wakeAt` 定时来问，
 *   `warm` 为真时重放最后一次请求续上缓存，不进对话。联系不上时过一会儿再报一份当时的完整状态，不重发旧的。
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

    /**
     * 续问器能在两轮之间压缩对话：设置里开了「保温到期前压缩对话」时，最后一次续改为压缩（见 [KeepaliveEnv.compactAtEnd]）。
     * 做不到的家为 false，开着设置也照常续到期。
     */
    val compactsAtEnd: Boolean

    /** 按「工程目录 + 续问器报来的会话 id」直接算出的会话记录位置；还没写出来时为 null，调用方再查会话列表。 */
    fun transcriptOf(homes: AgentHomes, projectPath: String?, sessionId: String): Path?

    /**
     * 会话 [sessionId] 此刻回答已打完、但还有后台任务在跑，跑完会自动开始新的一轮：这期间一直保温，不倒计时。
     * 和标签图标转圈用同一个来源。一轮不会因后台任务提前结束的智能体返回 false。
     */
    fun awaitingBackground(project: Project, sessionId: String): Boolean

    /** 按钮上点名这家的两句话；其余文案各家共用。 */
    val texts: KeepaliveTexts

    companion object {
        /** 这家的保温接法；不支持保温的返回 null。 */
        fun forAgent(agent: AgentType): KeepaliveFormat? = when (agent) {
            AgentType.CLAUDE -> ClaudeKeepalive
            AgentType.FREEHAND -> FreehandKeepalive
            AgentType.CODEX, AgentType.PI -> null
        }
    }
}

/**
 * 按钮上要点名这家的两句话的文案键：[description] 是说明（在哪里续、进不进对话），[notLoaded] 是续问器没报到时的原因（版本、怎么恢复）。
 * 其余文案（剩余时间、停止原因、不能开的其他原因）各家共用。
 */
internal data class KeepaliveTexts(val description: String, val notLoaded: String)

/** Claude Code：续问器是 imux 打包的 mod，用 `--plugin-dir` 带上；别的保温插件、空闲压缩、会话记录都按 Claude 的配置目录读。 */
private object ClaudeKeepalive : KeepaliveFormat {
    override fun otherWarmer(homes: AgentHomes, projectPath: String?): String? = otherWarmer(homes.claude, projectPath)

    override fun warmerLaunch(otherWarmer: String?, release: () -> Unit): TerminalLaunchContribution =
        TerminalLaunchContribution(claudePluginDirs = keepaliveModDirs(keepaliveModDir(), otherWarmer), release = release)

    override fun idleCompaction(homes: AgentHomes, projectPath: String?): Boolean = idleCompactionEnabled(homes.claude, projectPath)

    /** mod 用 `$.session.compact` 压缩，和 `/compact` 同一个调用。 */
    override val compactsAtEnd = true

    override fun transcriptOf(homes: AgentHomes, projectPath: String?, sessionId: String): Path? =
        claudeTranscriptOf(homes.claude, projectPath, sessionId)

    /** Claude 的后台命令（run_in_background、按 Ctrl+B 转到后台）跑着时，这一轮先结束，运行状态文件写 `shell`（见 [SessionMonitor.runtime]）。 */
    override fun awaitingBackground(project: Project, sessionId: String): Boolean =
        // 工程关闭后迟到的报告：不再取会话监控，按没有后台任务算。
        !project.isDisposed && SessionMonitor.getInstance(project).runtime[sessionId]?.isAwaitingBackground == true

    override val texts = KeepaliveTexts(description = "keepalive.description", notLoaded = "keepalive.hint.notLoaded")
}

/**
 * Freehand：续问器是注入目录里的 `imux_keepalive.py`，注入脚本本来每次都带（见 FreehandLaunchFormat）；这里只给它一个变量，
 * 让它知道这个标签要装（后台调用不经终端、不带这个变量，就不装）。只有 anthropic 接口续得了，续法与 Claude 的 mod 相同（重放最后一次请求、只让模型回一个词），别的接口它报 `warmable: false`。
 * freehand 没有插件体系，没有别的保温插件可认；它也没有空闲压缩（只在上下文快满时压缩）。
 * 它自带的长命令保温照常工作，续问器把它的结果报给 imux，两边不会各续一次。
 */
private object FreehandKeepalive : KeepaliveFormat {
    /** 注入脚本读到它才装续问器（`imux_keepalive.ENABLE_ENV`），读完就从环境里拿掉。 */
    private const val ENABLE_ENV = "IMUX_FREEHAND_KEEPALIVE"

    override fun otherWarmer(homes: AgentHomes, projectPath: String?): String? = null

    override fun warmerLaunch(otherWarmer: String?, release: () -> Unit): TerminalLaunchContribution =
        TerminalLaunchContribution(environment = mapOf(ENABLE_ENV to "1"), release = release)

    override fun idleCompaction(homes: AgentHomes, projectPath: String?): Boolean = false

    /**
     * 续问器调 freehand 自己的压缩函数（`compact_context`，上下文快满时它自己也用这个），先拿 freehand 的会话锁：
     * 一轮正在进行就不压。压缩期间用户发话会被 freehand 拒绝（提示会话被占用），要重发。
     */
    override val compactsAtEnd = true

    /** 会话 id 是会话文件夹名，记录在 `<FREEHAND_HOME>/sessions/<id>/log/journal.jsonl`；还没写出来为 null。 */
    override fun transcriptOf(homes: AgentHomes, projectPath: String?, sessionId: String): Path? =
        freehandJournalOf(homes.freehand.resolve("sessions").resolve(sessionId)).takeIf { java.nio.file.Files.isRegularFile(it) }

    /** Freehand 执行长命令期间这一轮不结束（它自己也在续），没有「一轮结束、后台还在跑」的情形。 */
    override fun awaitingBackground(project: Project, sessionId: String): Boolean = false

    override val texts = KeepaliveTexts(description = "keepalive.description.freehand", notLoaded = "keepalive.hint.notLoaded.freehand")
}
