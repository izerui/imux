package com.github.izerui.imux.session

import com.intellij.openapi.util.SystemInfo

/** 注入给 CLI 进程的标记，值是终端的 tabId。见 [LiveSessionProbe]。 */
const val IMUX_TAB_ENV: String = "IMUX_TAB"

/** tabId 的前缀，由 `TerminalHost.newTabId` 发出（`imux-<uuid>`）。 */
private const val TAB_ID_PREFIX = "imux-"

/**
 * 「这串东西是不是一个 imux tabId」——**三条读取通道共用的唯一判据**。
 *
 * 从前三条通道各有各的宽严，而它们认的是同一样东西：
 * - `/proc/&lt;pid&gt;/environ`：只要非空就照单全收
 * - `ps eww`：正则 `\S+`，不含空白即可
 * - Windows 的 pid 文件：文件名必须 `imux-*.pid`
 *
 * 三套判据意味着同一个畸形值在三个平台上有三种命运，而这一层的铁律是
 * **「认不出就跳过」——认错会把终端迁到别人的会话上，比不迁移更糟**。
 * 收成一条之后，最严的那一套（也就是唯一与 `newTabId` 的产出对得上的那一套）
 * 在三个平台上一致生效。
 *
 * 收紧对 macOS 没有可观察的影响：imux 发出的 tabId 一律是 `imux-<uuid>`，
 * 被这条挡掉的只可能是**别人**的 `IMUX_TAB`。
 */
internal fun isTabId(value: String): Boolean =
    value.startsWith(TAB_ID_PREFIX) &&
            value.length > TAB_ID_PREFIX.length &&
            value.none(Char::isWhitespace)

/** 某个 imux 终端此刻真正在跑的会话。 */
data class LiveTab(val tabId: String, val sessionId: String)

/** 终端记账的会话 id 与实际不符。[from] 是插件以为的，[to] 是实际的。 */
data class KeyDrift(val tabId: String, val from: String, val to: String)

/**
 * 探测每个 imux 终端此刻真正在跑哪个会话。
 *
 * **为什么需要它**：会话 id 不是终端的固有属性。用户在终端里敲 `/clear`（claude）
 * 或 `/new`（codex），CLI 会换一个会话 id 并另起会话文件，而**进程自始至终没变**。
 * 本机实测：pid 11814 启动于 17:26，它当前的会话文件却创建于 17:56——同一个进程，
 * 中途换了身份。
 *
 * 插件原先只在自己发起「新建」时才做 key 迁移（靠 pending 认领），从终端内部发起的
 * 换 id 完全不在视野内。后果是终端一直记在旧 id 下：标题停更、未读清不掉、
 * 完成通知盯着一个不再增长的文件，而用户在列表里点新会话时又会以真实 id 重开一个
 * `--resume` 终端，与仍在运行的原进程抢同一个会话，CLI 报
 * 「currently running as a background agent」。
 *
 * **怎么认出「这个进程属于哪个终端」**：终端启动时注入 [IMUX_TAB_ENV]，值是我们自己
 * 发的 tabId。env 会被 shell 原样传给 CLI 进程，读回来即可对号入座。用 tabId 而不用
 * pid 作为身份，是因为命令是 `shell -l -i -c "claude"`，CLI 是 shell 的子进程，
 * 而 shell 是否 exec 掉自己因 shell 与平台而异——tabId 不受这层影响。
 *
 * **怎么知道「这个进程此刻在跑哪个会话」**：两个 CLI 的可观测面恰好相反，各取一条：
 * - claude 把 `~/.claude/sessions/<pid>.json` 当运行态文件实时维护，换 id 时原地更新，
 *   是一手权威信息；但它**不持有**会话文件句柄（open-append-close，实测 lsof 为空）
 * - codex **有**运行态映射，只是不像 claude 那样是一个按 pid 命名的文件：
 *   `logs_&lt;n&gt;.sqlite` 的 `logs.process_uuid` 字面格式是 `pid:&lt;PID&gt;:&lt;uuid&gt;`，
 *   同一行带 `thread_id`（最新 `state_<n>.sqlite` 的 `threads` 表确实无 pid 列，
 *   当初只查了那张表才得出「codex 没有运行态文件」的错误结论）。
 *   它同时**长期持有** rollout 文件句柄（实测一个跑了一天多的进程仍持有）
 *
 * 于是 codex 这一侧按平台分两条：macOS 与 Linux 从打开的文件名取 thread id
 * （正在工作，不动），Windows 读不到别的进程的文件句柄，改读那个运行态 sqlite，
 * 见 [CodexRuntimeIndex]。
 *
 * 各家怎么找进程、怎么认会话在各家的 [LiveSessionLookup] 里，本类只按它们去问、再按终端身份对号入座。
 * 所有 IO 以函数注入，本类因此完全脱离进程表与文件系统，可直接测试。
 */
class LiveSessionProbe(
    /** 各家此刻要探测的认领方式，顺序即探测顺序；没有漂移可探测的家（Pi）不在其中，见 [LiveSessionLookup.forAgent]。 */
    private val lookups: List<LiveSessionLookup>,
    /** 该进程环境变量里的 [IMUX_TAB_ENV]；不是 imux 开的进程返回 null。 */
    private val tabIdOf: (Long) -> String?,
) {

    /**
     * 探测所有带 imux 标记的进程。
     *
     * 认不出当前会话的进程直接略过而不是猜——宁可这一轮不认领，也不能认错：
     * 认错会把终端迁到别人的会话上，比不迁移更糟。先认终端身份再问会话：不是 imux 开的进程不去查它持有的文件。
     */
    fun probe(): List<LiveTab> =
        lookups.flatMap { lookup ->
            lookup.pids().mapNotNull { pid ->
                val tabId = tabIdOf(pid) ?: return@mapNotNull null
                val sessionId = lookup.sessionOf(pid) ?: return@mapNotNull null
                LiveTab(tabId, sessionId)
            }
        }
}

/**
 * 从 codex 的 rollout 文件路径取 thread id。
 *
 * 文件名形如 `rollout-2026-08-06T13-59-47-<uuid>.jsonl`，uuid 在末尾。
 * 只认这个形状，别的文件（`history.jsonl` 等）一律返回 null——codex 进程会打开
 * 一大堆文件，不筛就会把无关路径当会话 id。
 */
internal fun threadIdOfRollout(
    path: String,
    isWindows: Boolean = SystemInfo.isWindows,
): String? {
    val name = fileNameOf(path, isWindows)
    if (!name.startsWith(ROLLOUT_PREFIX) || !name.endsWith(JSONL_SUFFIX)) return null
    val id = name.removeSuffix(JSONL_SUFFIX).takeLast(UUID_LENGTH)
    return id.takeIf(::looksLikeUuid)
}

/**
 * 终端记账与实际的差异。
 *
 * 两侧都取交集：探测不到的终端保持现状（CLI 可能还没起来），
 * 不属于任何已开标签页的探测结果丢弃（刚关掉的标签页进程可能还没退干净）。
 *
 * 同一个 tabId 报出多个**不同**会话时一条都不产出。claude 的后台 agent 会继承父进程
 * 的环境变量，于是带着同一个 IMUX_TAB 却报出它自己那个独立的会话 id；真去迁就可能
 * 迁到后台 agent 的会话上，且结果取决于遍历顺序。分不清就别动。
 */
internal fun driftOf(
    openTabs: Map<String, String>,
    live: List<LiveTab>,
): List<KeyDrift> = live.groupBy { it.tabId }
    .mapNotNull { (tabId, tabs) ->
        val sessionId = tabs.map { it.sessionId }.distinct().singleOrNull() ?: return@mapNotNull null
        val current = openTabs[tabId] ?: return@mapNotNull null
        if (current == sessionId) null else KeyDrift(tabId, from = current, to = sessionId)
    }

/**
 * 可用于漂移探测的 claude 进程。
 *
 * 不能按 `kind=bg` 一刀切：Claude Code 2.1.226 会把用户正在交互的终端自动交给
 * daemon，内部命令形态是 `--fork-session --resume <原会话>`，新进程同样标成 `bg`，
 * 但它持有真实的新会话 id 并继续接收用户输入。排除它会让终端永远记着旧 id：
 * 会话列表出现一条打不开的新记录，转移时也会把旧 id 交给目标 CLI。
 *
 * 真后台 agent 与前台进程同时继承同一个 IMUX_TAB 时也不在这里猜：[driftOf] 会看到
 * 同一 tabId 下两个不同 id 并拒绝迁移。只有像 daemon 接管那样只剩一个权威 id 时
 * 才会迁移，因此把全部运行态 pid 交下去仍保持「认不出就不动」。
 */
internal fun claudeDriftPids(runtime: Collection<ClaudeRuntimeSession>): List<Long> =
    runtime.map { it.pid }

/**
 * 探测是异步的，结果落地前世界可能已经变了。只保留仍然成立的那些：
 * 标签页还在（tabId 仍存在），且它仍然记着我们探测时看到的那个旧 id。
 *
 * 少了这道复核，「探测期间用户关掉标签页又双击了旧会话」就会出事：
 * 新终端的 sessionKey 与旧的一样，但它是另一个终端，把它迁走是张冠李戴。
 */
internal fun stillApplicable(
    drifts: List<KeyDrift>,
    currentTabs: Map<String, String>,
): List<KeyDrift> = drifts.filter { currentTabs[it.tabId] == it.from }

/**
 * 路径的最后一段。
 *
 * **反斜杠只在 Windows 上切。** POSIX 上 `\` 是合法的文件名字符，无条件切它就是在
 * 改一条 macOS 上正在工作的行为——`/tmp/a\b/rollout-…jsonl` 这种目录名会被切出
 * 一个错误的「文件名」。触发面窄，但这是「不得改动原有平台」这条硬约束下不该留的口子，
 * 与 [executableMatches] 的 POSIX 侧、[codexCwdKey] 的 POSIX 侧是同一条道理。
 *
 * [isWindows] 走默认实参而不是逐层穿透：本函数的调用点全在 rollout 解析链上，
 * 与 [readTabId] 的 `isLinux` 是同一种注入形状——生产走 `SystemInfo`，测试显式传。
 */
internal fun fileNameOf(
    path: String,
    isWindows: Boolean = SystemInfo.isWindows,
): String {
    val afterSlash = path.substringAfterLast('/')
    return if (isWindows) afterSlash.substringAfterLast('\\') else afterSlash
}

private fun looksLikeUuid(value: String): Boolean =
    value.length == UUID_LENGTH &&
            value.withIndex().all { (index, char) ->
                if (index in UUID_DASH_POSITIONS) char == '-' else char.isLetterOrDigit()
            }

private const val ROLLOUT_PREFIX = "rollout-"
private const val JSONL_SUFFIX = ".jsonl"
private const val UUID_LENGTH = 36
private val UUID_DASH_POSITIONS = setOf(8, 13, 18, 23)
