package com.github.izerui.imux.settings

import com.github.izerui.imux.model.AgentType
import com.intellij.DynamicBundle
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.EventDispatcher
import java.util.EventListener
import java.util.Locale

internal const val DEFAULT_IDEA_MCP_PORT = 64342
/**
 * 「最终回复说人话」的默认引导词。
 *
 * 刻意只写一句，贴近用户平时口头说的「直白点说」：规矩列得越细，模型越会照格式填空，
 * 反而偏离它本来想表达的内容。三个分句都是实测留下的：
 * - 「少用类名、函数名」：Codex 自带的回复格式偏爱把代码名放进反引号，只说「直白点」时
 *   它照样满屏类名；Claude 只说「直白点」就够。
 * - 「先把事情本身说清楚……比方不能代替原意」：用户最初提的诉求是「打个比方」，但只写
 *   「可以打个比方」时，回复有时只剩比方，原本要说的事反倒没讲。所以要先讲清本体，
 *   比方只能跟在后面帮忙理解。
 * - 「没做完的、没验证的、失败的、有风险的照实说」：防止为了简短把坏消息一起略掉。「没验证的」是后补的：
 *   做了但没验证过，和做完了不是一回事，原来的三项里漏了这一种——它也是用户最难自己发现的一种。
 *
 * 只注入 imux 打开的会话终端；副驾驶审查、需求澄清这类由程序解析输出的一次性调用不加，
 * 否则会打乱它们约定的输出格式。
 */
internal val DEFAULT_PLAIN_REPLY_GUIDANCE_EN =
    "Write the final reply plainly so someone who doesn't read code can follow it: use few class or function names. " +
        "Explain the actual point first; add an analogy after it where things get complicated, never in place of it. " +
        "State anything unfinished, unverified, failed, or risky; don't leave it out."

internal val DEFAULT_PLAIN_REPLY_GUIDANCE_ZH =
    "最终回复请直白点说，让不懂代码的人也能看明白：少用类名、函数名这类代码里的名字；" +
        "先把事情本身说清楚，复杂的地方再补个比方，比方不能代替原意。" +
        "没做完的、没验证的、失败的、有风险的照实说，不要省略。"

/**
 * 「修问题先找根因」的默认引导词：干活的智能体修 bug、处理审查意见时用。
 *
 * 要防的是「哪里报错堵哪里」：每次只在症状上加一个特例、标志位或多一处同步，单看每次都修好了，
 * 合起来补丁越堆越多，同类问题换个地方又冒出来。智能体很少主动说「这是设计问题」，
 * 因为悄悄补上看起来最快、最像把活干完了。所以这里要求：
 * - 先说清为什么会出现，再决定怎么改；根因就在这一处的照常修，不把每个 bug 都升级成重构。
 * - 根子在设计上时，点明缺陷并从设计上改掉，回复里讲清缺陷在哪、怎么调整的——直接改是用户明确要的，
 *   只要求「暴露出来」而不让改，会把每个设计问题都变成一次来回询问。
 * - 只有牵涉太大、会改动用户已定的行为、或超出这次要做的事时，才先把两条路的代价摆给用户选；
 *   用户选了补丁，回复里写明是补丁、还留着什么隐患。
 * 列出的几个信号（别处也会出、只能靠特例和多处同步来堵、同一块反复返工）都是补丁式修法最常见的样子，
 * 给模型一个能自己对照的判据，比只说「要考虑设计」管用。
 *
 * 末尾几句管「什么时候可以不修」：审查方总能再挑出一种更偏的情况，干活方条条照改，每次修法又带出新的情况，
 * 曾为一个估算的缓存倒计时连审连改 29 轮。副驾驶提示词里有对应的两条（极端情况只告知一次、不催着改，连着几轮打转就收手），
 * 只管住一边，另一边还会把循环续上。可以不改，但必须告诉用户：取舍是智能体做的，用户得知道留下了什么。
 *
 * 与 [DEFAULT_PLAIN_REPLY_GUIDANCE_ZH] 同一条注入通道，只给 imux 打开的会话终端；副驾驶审查有自己的提示词
 * （见 PeerCoordinator 的默认提示词），在那边从审查者的角度提同一件事。
 */
internal val DEFAULT_ROOT_CAUSE_GUIDANCE_EN =
    "When fixing a bug or acting on review feedback, first work out why the problem happens, then decide how to change it; don't just plug the spot that broke. " +
        "If the cause is local, fix it there. If the cause is in the design (the same kind of problem can show up elsewhere, " +
        "the fix only works by adding special cases, flags, or keeping several places in sync, or this area keeps needing rework), " +
        "name the design flaw and fix it in the design instead of adding another patch, and say in your reply where the flaw was and how you restructured it. " +
        "If the restructuring is too large, would change behavior the user has settled, or goes beyond this task, first tell the user the root cause and what each option would cost, and let them decide; " +
        "if they choose a patch, say in your reply that it is a patch and what risk remains. " +
        "Not every review comment has to be acted on; verify it, then decide for yourself. An extreme case that takes several coincidences and costs the user little is not something you must fix; if fixing it would make the code clearly more complex for little gain, cover it with one simple rule the user can understand, or leave it. Either way, tell the user in your reply when it happens, what they would see, what you did about it, and why; don't quietly drop it. This does not cover a likely data loss, permission bypass, or anything that can't be undone. If the same spot keeps drawing comments round after round about ever rarer cases, stop and collapse it into one simple rule, accepting that extreme cases won't be perfect, instead of patching case by case."

internal val DEFAULT_ROOT_CAUSE_GUIDANCE_ZH =
    "修 bug 或处理审查意见时，先弄清问题为什么会出现，再决定怎么改，不要哪里报错堵哪里。根因就在这一处的，直接修好。" +
        "根子在设计上的（同类问题在别处也会冒出来、只能靠加特例、标志位或多处同步来堵、同一块反复返工），要把设计缺陷说出来，从设计上改掉，而不是再加一个补丁；回复里讲清缺陷在哪、怎么调整的。" +
        "重构牵涉太大、会改动用户已定的行为、或超出这次要做的事时，先把根因和两种改法的代价告诉用户，由用户定；用户选了打补丁，就在回复里写明这是补丁、还留着什么隐患。" +
        "审查意见不必条条照改，核实后改不改由你判断：要好几个巧合凑到一起才出现、后果又轻的极端情况，不是非改不可；改起来会让代码明显变复杂、效果却提升不大的，用一条用户能理解的简单规则一刀切，或者不改。但不管改没改，都要在回复里告诉用户：什么情况下会出现、会怎样、你怎么处理的、为什么，不能自己压下不说。可能丢数据、绕过权限或没法挽回的不算在内。同一处被连着提了几轮、越修越偏时，停下来收成一条简单规则，接受极端情况下不完美，不要一种情形一种情形地补。"

enum class ToolCallDisplay { ORIGINAL, FOLD, HIDE }

/**
 * 插件的全局偏好。
 *
 * 应用级而非项目级：这是操作手感，不是项目配置，换个项目还要重设一遍很别扭。
 * 关掉漫游是同样的道理——手感跟着这台机器的输入设备走，不该跟着账号跑到别的机器上。
 */
@Service(Service.Level.APP)
@State(
    name = "ImuxSettings",
    storages = [Storage("imux.xml", roamingType = RoamingType.DISABLED)],
)
class ImuxSettings : SimplePersistentStateComponent<ImuxSettings.State>(State()) {
    private val languageListeners = EventDispatcher.create(LanguageListener::class.java)
    private val enabledAgentsListeners = EventDispatcher.create(EnabledAgentsListener::class.java)
    private var ideaMcpPortDefaultInitialized = false

    override fun loadState(state: State) {
        if (!state.foldToolCalls) {
            state.toolCallDisplay = ToolCallDisplay.ORIGINAL
            state.foldToolCalls = true
        }
        super.loadState(state)
    }

    class State : BaseState() {
        /** 单击即打开会话；false 表示需要双击。 */
        var openWithSingleClick: Boolean by property(false)

        /** 关闭仍在运行的会话标签前显示确认。 */
        var confirmBeforeClosingSession: Boolean by property(true)

        /**
         * 插件界面语言；使用稳定 id，避免枚举重命名破坏已有配置。
         *
         * 默认 null 表示「尚未显式选择」，此时跟随 IDE 语言，装完插件不必先去设置里改语言。
         */
        var languageId: String? by string(null)

        /** 在 Project 工具窗口的“新建”菜单中显示 AI 智能体入口。 */
        var showProjectNewAgentMenu: Boolean by property(true)

        /** 只给 imux 启动的会话临时注入 IDEA MCP，不修改各 CLI 的全局配置。 */
        var injectIdeaMcp: Boolean by property(true)

        /** JetBrains MCP Server 的 HTTP Stream 端口。 */
        var ideaMcpPort: Int by property(DEFAULT_IDEA_MCP_PORT)

        /** 用户是否明确修改过端口；明确值不得再被自动检测覆盖。 */
        var ideaMcpPortCustomized: Boolean by property(false)

        /**
         * 是否给 imux 启动的会话挂上查用法、查调用链工具（imux_code）。不依赖 IDEA MCP；
         * 使用引导没有单独开关，随挂上的工具自动注入（见 agentGuidance）。
         */
        var injectCodeTools: Boolean by property(true)

        /** 是否要求 imux 打开的会话用大白话写最终回复；与 IDEA MCP 无关，和「修问题先找根因」拼成同一段会话引导注入（见 sessionGuidanceOf）。 */
        var plainReplyEnabled: Boolean by property(true)

        /** 是否要求 imux 打开的会话修问题先找根因，设计上的毛病点明并从设计上改，而不是悄悄打补丁；与回复引导拼成同一段会话引导注入。 */
        var rootCauseFixEnabled: Boolean by property(true)

        /**
         * 是否在该上报进度的时刻（刚开工、子任务返回、久未上报）悄悄提醒 AI 一句「上报一下当前工作进度」。
         * 关闭后钩子仍在、照常计数，只是不再返回提醒、也不占提醒额度，正在运行的会话立即生效。Codex 不做提醒。
         */
        var progressNudgeEnabled: Boolean by property(true)

        /** 在浮动图标组一直显示上下文占比和缓存倒计时（执行中也随请求更新），停下后缓存快到期时在终端顶部倒数；关掉后一秒内收起。会话信息弹窗不受影响。 */
        var promptCacheReminderEnabled: Boolean by property(true)

        /** 仅用于读取旧版关闭折叠的偏好，加载后恢复默认值。 */
        var foldToolCalls: Boolean by property(true)

        var toolCallDisplay: ToolCallDisplay by enum(ToolCallDisplay.FOLD)

        /** Claude Code 会话每轮对话结束后自动保温（会话保温）；默认开：常常等缓存失效了才想起来接着做。 */
        var cacheKeepaliveAutoEnabled: Boolean by property(true)

        /** 5 分钟档缓存（档位还没读到时也按它）的自动保温时长（分钟），从每轮结束时算起；可选 15、30、60。 */
        var cacheKeepaliveAutoMinutes: Int by property(30)

        /** 1 小时档缓存的自动保温时长（小时），从每轮结束时算起；可选 3、5、7、10。开关与 5 分钟档共用 [cacheKeepaliveAutoEnabled]。 */
        var cacheKeepaliveAutoHours: Int by property(3)

        /** 起步上下文（Token）：会话上下文少于它不保温（自动的和按钮上选的都一样）；可选 0（不限）、3 万、5 万、10 万、20 万。 */
        var cacheKeepaliveMinTokens: Int by property(100_000)

        /** 保温到期时压缩对话（Claude Code、Freehand，见 KeepaliveFormat.compactsAtEnd）；默认关：压缩会丢细节。 */
        var cacheKeepaliveCompactAtEnd: Boolean by property(false)

        /** Agent 开关使用显式字段持久化；枚举名不是配置文件契约。 */
        var claudeEnabled: Boolean by property(true)
        var codexEnabled: Boolean by property(true)
        var piEnabled: Boolean by property(true)
        var freehandEnabled: Boolean by property(true)

        /** 结对编程：副驾驶最大交互轮次。 */
        var peerMaxRounds: Int by property(50)

        /** 结对编程：会话通过 MCP 开启结对且未指定伙伴时用的伙伴（cli 名）；null 表示自动选择。 */
        var peerDefaultPartner: String? by string(null)
    }

    /**
     * IDE 语言优先于 JVM 默认语言：用户在 IDE 里装了语言包时 [Locale.getDefault] 仍是系统语言。
     * [DynamicBundle.getLocale] 依赖应用服务，单元测试等无应用环境下退回系统语言。
     *
     * 缓存结果：IDE 切换语言需要重启，而 [ImuxBundle.message] 是渲染路径上的高频调用。
     */
    private val detectedLanguage: PluginLanguage by lazy {
        val locale = runCatching { DynamicBundle.getLocale() }.getOrNull() ?: Locale.getDefault()
        PluginLanguage.fromLocale(locale)
    }

    val language: PluginLanguage
        get() = state.languageId?.let(PluginLanguage::fromId) ?: detectedLanguage

    /**
     * 设置对话框里尚未 Apply 的语言选择。
     *
     * 主设置页切换下拉框时写入，MCP 子页面读取 [effectiveLanguage] 即可看到待应用的语言，
     * 不必等到 Apply 落盘后 [language] 才变化。对话框关闭或重置时清除。
     */
    @Volatile
    var pendingLanguage: PluginLanguage? = null
        private set

    val effectiveLanguage: PluginLanguage
        get() = pendingLanguage ?: language

    fun setPreviewLanguage(lang: PluginLanguage) {
        val oldEffective = effectiveLanguage
        pendingLanguage = lang
        if (effectiveLanguage != oldEffective) {
            languageListeners.multicaster.languageChanged()
        }
    }

    fun clearPreviewLanguage() {
        val oldEffective = effectiveLanguage
        pendingLanguage = null
        if (effectiveLanguage != oldEffective) {
            languageListeners.multicaster.languageChanged()
        }
    }

    /** 按这次挂上的工具组合拼出的引导词；两组都没挂时为 null。内容不开放编辑，见 [agentGuidance]。 */
    fun agentGuidance(
        ideaMcp: Boolean,
        capabilities: Set<GuidanceCapability>,
        role: GuidanceRole = GuidanceRole.WORKER,
        listing: com.github.izerui.imux.model.McpToolListing = com.github.izerui.imux.model.McpToolListing.EVERY_TOOL,
    ): String? = listOfNotNull(
        agentGuidanceForLanguage(language, ideaMcp, codeTools = GuidanceCapability.CODE_TOOLS in capabilities, role, listing),
        if (GuidanceCapability.TURN_PROGRESS in capabilities && role == GuidanceRole.WORKER) {
            turnProgressGuidance(language.isChinese(), listing)
        } else null,
    ).takeIf { it.isNotEmpty() }?.joinToString("\n\n")

    val plainReplyGuidance: String
        get() = defaultPlainReplyGuidanceForLanguage(language)

    val rootCauseGuidance: String
        get() = if (language.isChinese()) DEFAULT_ROOT_CAUSE_GUIDANCE_ZH else DEFAULT_ROOT_CAUSE_GUIDANCE_EN

    /** 当前平台。测试换成另一个平台，验证不支持的智能体被挡在可选范围之外。 */
    internal var onWindows: Boolean = com.intellij.openapi.util.SystemInfo.isWindows

    /** 哪家能在 Windows 上用；默认读名单，测试换成别的（现有三家都能，没有一家会被挡）。 */
    internal var runsOnWindows: (AgentType) -> Boolean = { it.runsOnWindows }

    /** 这家在当前平台上能不能用（[AgentType.runsOnWindows]）。不能用的不出现在可选的智能体里，设置页置灰。 */
    fun availableHere(agentType: AgentType): Boolean = !onWindows || runsOnWindows(agentType)

    /**
     * 可选的智能体：设置里勾上、且当前平台能用的。新建、交接、结对、先聊再做都从这里取。
     * 当前平台不能用的家，勾选状态原样保留（设置同步到别的机器时还在），只是这里不给。
     */
    val enabledAgentTypes: List<AgentType>
        get() = AgentType.entries.filter { availableHere(it) && enabledFlag(it).get() }
            // 勾上的全是当前平台不能用的家（例如设置从别的机器同步过来）：退回当前平台能用的，保证总有可选的
            .ifEmpty { AgentType.entries.filter(::availableHere) }

    /**
     * 每家「启用」勾选存在哪个字段。读和写都经这里：新增智能体时这个 `when` 逼着给它配字段，
     * 不会出现读得到、存不住（设置页勾了，重开又没了）。
     */
    private fun enabledFlag(agentType: AgentType): kotlin.reflect.KMutableProperty0<Boolean> = when (agentType) {
        AgentType.CLAUDE -> state::claudeEnabled
        AgentType.CODEX -> state::codexEnabled
        AgentType.PI -> state::piEnabled
        AgentType.FREEHAND -> state::freehandEnabled
    }

    fun setLanguage(language: PluginLanguage) {
        val changed = this.language != language
        // 即使与自动推断结果一致也要落盘：显式选择后不应再跟随 IDE 语言变化。
        state.languageId = language.id
        if (changed) languageListeners.multicaster.languageChanged()
    }

    fun setEnabledAgentTypes(agentTypes: Set<AgentType>) {
        require(agentTypes.isNotEmpty()) { "At least one agent must be enabled" }
        if (enabledAgentTypes.toSet() == agentTypes) return
        // 只改当前平台能用的家；不能用的家在设置页里置灰、勾不了，它原来的勾选不动
        AgentType.entries.filter(::availableHere).forEach { enabledFlag(it).set(it in agentTypes) }
        enabledAgentsListeners.multicaster.enabledAgentsChanged()
    }

    fun initializeIdeaMcpPortDefault(detectedPort: Int?) {
        if (state.ideaMcpPortCustomized || ideaMcpPortDefaultInitialized) return
        val validPort = detectedPort?.takeIf { it in 1..65535 } ?: return
        state.ideaMcpPort = validPort
        ideaMcpPortDefaultInitialized = true
    }

    fun setIdeaMcpPort(port: Int) {
        state.ideaMcpPort = port
        state.ideaMcpPortCustomized = true
    }

    fun addLanguageListener(
        parentDisposable: Disposable,
        listener: () -> Unit,
    ) {
        languageListeners.addListener(LanguageListener(listener), parentDisposable)
    }

    fun addEnabledAgentsListener(
        parentDisposable: Disposable,
        listener: () -> Unit,
    ) {
        enabledAgentsListeners.addListener(EnabledAgentsListener(listener), parentDisposable)
    }

    fun interface LanguageListener : EventListener {
        fun languageChanged()
    }

    fun interface EnabledAgentsListener : EventListener {
        fun enabledAgentsChanged()
    }

    companion object {
        fun getInstance(): ImuxSettings =
            service<ImuxSettings>().also {
                it.initializeIdeaMcpPortDefault(readIdeaMcpPlatformPort())
            }

        fun getInstanceOrNull(): ImuxSettings? {
            val application = ApplicationManager.getApplication() ?: return null
            if (application.isDisposed) return null
            return application.getService(ImuxSettings::class.java)
        }
    }
}

/**
 * 挂了进度上报工具时，给干活的主会话的那一段：只讲什么时候报、为什么报，参数怎么填留给工具说明（同 [agentGuidance] 的分工）。
 *
 * 不写「先搜索加载」：三个 CLI 上 `imux_session` 都是一开始就加载的（Claude `alwaysLoad`、Codex `omit_tools_from`、
 * Pi `exposure: "direct"`）。旧版写了「工具尚未加载时先搜索加载」，实测 Claude 读成「得先搜一次」，工具明明在列表里
 * 还是多走一轮工具搜索。只在列表里确实没有（用户配置改掉了提前加载）时才搜。
 */
internal fun turnProgressGuidance(
    chinese: Boolean,
    /**
     * Freehand（[com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND]）的 `imux_session` 由注入脚本在启动后补进列表，补不上时只能在 bash 里用命令调，
     * 所以不说「已在列表里」，两种情况都给出路。另外三家都是一开始就加载，照原来的说法。
     */
    listing: com.github.izerui.imux.model.McpToolListing = com.github.izerui.imux.model.McpToolListing.EVERY_TOOL,
): String {
    val command = listing == com.github.izerui.imux.model.McpToolListing.COMMON_THEN_COMMAND
    return if (chinese) {
        "## 进度\n\n用 imux_session 的 report_progress 让用户在 IDE 里看到你做到哪里：开始任务时报一次，有实质进展、开始耗时操作或收到子任务结果时更新，完成时报 100。" +
            "可以简短，但别一直不报；如实估计，没有变化不重复报。" +
            (if (command) "工具列表里有 `mcp__imux_session__report_progress` 就直接调用，没有就在 bash 里用命令调用；调用失败就继续工作。"
            else "它已在你的工具列表里，直接调用；调用失败就继续工作。")
    } else {
        "## Progress\n\nUse report_progress from imux_session so the user can see in the IDE how far you have got: report once when you start a task, update on meaningful progress, a long operation, or subtask results, and report 100 when done. " +
            "Brief is fine; silent is not. Estimate honestly and skip it when nothing has changed. " +
            (if (command) "If `mcp__imux_session__report_progress` is in your tool list, call it directly; otherwise call it from bash with the command; if a call fails, keep working."
            else "It is already in your tool list, so call it directly; if a call fails, keep working.")
    }
}

internal fun defaultPlainReplyGuidanceForLanguage(language: PluginLanguage): String =
    if (language in setOf(PluginLanguage.SIMPLIFIED_CHINESE, PluginLanguage.TRADITIONAL_CHINESE)) {
        DEFAULT_PLAIN_REPLY_GUIDANCE_ZH
    } else {
        DEFAULT_PLAIN_REPLY_GUIDANCE_EN
    }
