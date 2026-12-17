package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.util.SystemInfo

/**
 * 一家智能体怎么认出「它的进程此刻在跑哪个会话」：先找出这家活着的进程，再逐个问它在跑哪个会话。
 *
 * [LiveSessionProbe] 只负责按各家的认领方式去问、再按终端身份（[IMUX_TAB_ENV]）对号入座，不认是哪一家；
 * 各家不同的找法和认法都在这里。新增智能体时 [forAgent] 的 `when` 逼着表态；改一家只动它自己的那份。
 */
interface LiveSessionLookup {
    /** 这家此刻活着的进程号。 */
    fun pids(): List<Long>

    /** 进程 [pid] 此刻在跑的会话 id；认不出返回 null——宁可这一轮不认领，也不能认错。 */
    fun sessionOf(pid: Long): String?

    companion object {
        /**
         * 这家的认领方式，每次探测现取一份（运行态之类的快照在这一刻读）；启动时就定下会话编号的
         * （[AgentType.preassignsSessionId]，即 Pi）没有可探测的漂移，返回 null，连进程表都不翻。
         */
        fun forAgent(agent: AgentType, homes: AgentHomes, projectPath: String): LiveSessionLookup? = when (agent) {
            AgentType.CLAUDE -> ClaudeLiveSessionLookup.load(ClaudeRuntimeIndex(homes.claude), projectPath)
            AgentType.CODEX -> CodexLiveSessionLookup()
            AgentType.PI -> null
            AgentType.FREEHAND -> FreehandLiveSessionLookup()
        }
    }
}

/**
 * Claude：运行态文件（`~/.claude/sessions/<pid>.json`）是 CLI 自己维护的一手信息，写着每个进程在跑的会话，
 * `/clear` 后原地更新为新 id。进程号与会话都从这一次读到的运行态快照取，见 [claudeDriftPids]。
 */
internal class ClaudeLiveSessionLookup(
    private val pids: List<Long>,
    private val sessionOfPid: (Long) -> String?,
) : LiveSessionLookup {
    override fun pids(): List<Long> = pids

    override fun sessionOf(pid: Long): String? = sessionOfPid(pid)

    companion object {
        fun load(index: ClaudeRuntimeIndex, projectPath: String): ClaudeLiveSessionLookup {
            val runtimeSessions = index.load(projectPath).values
            val byPid = runtimeSessions.associateBy { it.pid }
            return ClaudeLiveSessionLookup(claudeDriftPids(runtimeSessions)) { pid -> byPid[pid]?.sessionId }
        }
    }
}

/**
 * Codex：按可执行文件名在进程表里找（见 [codexPids]），再看进程持有的 rollout 文件（macOS、Linux 读打开的文件，
 * Windows 读 Codex 自己的运行态库，见 [readHeldRollouts]）。
 */
internal class CodexLiveSessionLookup(
    private val pidsOf: () -> List<Long> = ::codexPids,
    /** 该进程正持有的 rollout 文件路径。 */
    private val rolloutsHeldBy: (Long) -> List<String> = { pid -> readHeldRollouts(pid) },
    /**
     * rollout 路径用的是哪个平台的分隔符。
     *
     * 与 [executableMatches] 同一条理由：POSIX 上 `\` 是合法文件名字符，无条件切它
     * 会改坏 macOS 上正在工作的行为。默认取 `SystemInfo`，测试显式传两侧。
     */
    private val isWindows: Boolean = SystemInfo.isWindows,
    /** 同一个进程会持有并行子任务的文件；只从交互会话中选当前终端。 */
    private val interactiveRollout: (String) -> Boolean = ::isInteractiveCodexRollout,
) : LiveSessionLookup {
    override fun pids(): List<Long> = pidsOf()

    override fun sessionOf(pid: Long): String? = currentThreadOf(rolloutsHeldBy(pid))

    /**
     * 进程可能同时持有新旧两个 rollout——`/new` 之后旧句柄未必立刻关闭。
     * 子任务也在同一进程中持有文件，必须先排除，不能把新建子任务当作 `/new`。
     * 交互会话文件名里的时间戳是零填充的 `YYYY-MM-DDThh-mm-ss`，字典序即时间序。
     */
    private fun currentThreadOf(rollouts: List<String>): String? =
        rollouts.filter { threadIdOfRollout(it, isWindows) != null && interactiveRollout(it) }
            .maxByOrNull { fileNameOf(it, isWindows) }
            ?.let { threadIdOfRollout(it, isWindows) }
}

/**
 * freehand：进程表里是 Python 解释器，按启动参数里的 `freehand` 脚本找（见 [scriptPids]）；它在一轮进行中占着
 * `sessions/<编号>/.state/session.lock`，看进程打开着哪个会话的锁文件就知道在跑哪个会话（见 [readHeldFiles]）。
 * 空闲时它不占任何会话文件，认不出——所以名单上 [AgentType.claimableOnlyWhileWorking] 为真，由 [WorkingOnlyClaims] 补探。
 * 同一参数也会找到它自己起的工具子进程、网页服务进程：它们要么没有 imux 的标签标记、要么不占会话锁，按「认不出就跳过」略过。
 */
internal class FreehandLiveSessionLookup(
    private val pidsOf: () -> List<Long> = { scriptPids(FREEHAND_SCRIPT) },
    /** 该进程打开着的、[accept] 认的文件。 */
    private val heldFiles: (pid: Long, accept: (String) -> Boolean) -> List<String> = { pid, accept -> readHeldFiles(pid, accept) },
) : LiveSessionLookup {
    override fun pids(): List<Long> = pidsOf()

    override fun sessionOf(pid: Long): String? =
        heldFiles(pid, ::isSessionLock).map { freehandSessionOfLock(it) }.distinct().singleOrNull()

    private companion object {
        const val FREEHAND_SCRIPT = "freehand"
    }
}

/** 是不是某个 freehand 会话的锁文件：`…/sessions/<编号>/.state/session.lock`。 */
internal fun isSessionLock(path: String): Boolean {
    val parts = path.split('/')
    return parts.size >= 5 && parts[parts.size - 1] == "session.lock" && parts[parts.size - 2] == ".state" &&
        parts[parts.size - 4] == "sessions" && parts[parts.size - 3].isNotEmpty()
}

/** 锁文件所在的会话编号（锁文件在 `<编号>/.state/` 下）。 */
internal fun freehandSessionOfLock(path: String): String = path.split('/').let { it[it.size - 3] }
