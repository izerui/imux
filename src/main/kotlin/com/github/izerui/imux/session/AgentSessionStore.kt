package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.model.AgentType
import com.intellij.openapi.util.SystemInfo
import java.nio.file.Path
import java.time.LocalDate

/**
 * 一家智能体在本机的会话库：本项目有哪些会话、盯哪些目录能看到新会话落盘。
 *
 * 会话面板的列表（[SessionRepository]）和会话库的变化监听（`SessionStoreWatcher`）都按 [all] 取，不点名哪一家：
 * 新增智能体时 [forAgent] 的 `when` 不写 `else`，编译器逼着给它配一份会话库，不会出现「接进来了、面板上看不到它的会话」。
 */
interface AgentSessionStore {
    /** 本项目的全部会话。 */
    fun read(projectPath: String): List<AgentSession>

    /**
     * 新会话、续聊写入一定会落在的目录，监听每轮重新求值（目录名可能随设置或磁盘状态变）。
     * 只列本项目相关的少数几个，不列整个会话库：监听靠定时比对，目录越多越费。
     */
    fun watchedDirs(projectPath: String, today: LocalDate): List<Path>

    companion object {
        fun forAgent(agent: AgentType, homes: AgentHomes): AgentSessionStore = when (agent) {
            AgentType.CLAUDE -> ClaudeSessionReader(homes.claude)
            AgentType.CODEX -> CodexSessionReader(homes.codex, isWindows = SystemInfo.isWindows, sqliteHome = homes.codexSqlite)
            AgentType.PI -> PiSessionReader(homes.piAgent, homes.piSessions)
            AgentType.FREEHAND -> FreehandSessionReader(homes.freehand)
        }

        /** 每家一份，顺序同 [AgentType.entries]。 */
        fun all(homes: AgentHomes): List<AgentSessionStore> = AgentType.entries.map { forAgent(it, homes) }
    }
}
