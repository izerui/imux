package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import java.nio.file.Path
import java.time.LocalDate

/**
 * 把各家智能体的会话库合并成一份列表。
 *
 * 无状态：每次 scan 都重新读文件系统。条数截断不在此处，属于 UI 关注点。
 */
class SessionRepository(private val stores: List<AgentSessionStore>) {

    /** 按界面展示的最后活动时间倒序，保证列表顺序与「多久以前」一致。 */
    fun scan(projectPath: String): List<AgentSession> =
        stores.flatMap { it.read(projectPath) }.sortedByDescending { it.lastActiveAt }

    /** 各家会话库里本项目要盯的目录，给会话库的变化监听用。 */
    fun watchedDirs(projectPath: String, today: LocalDate): List<Path> =
        stores.flatMap { it.watchedDirs(projectPath, today) }

    companion object {
        fun of(homes: AgentHomes): SessionRepository = SessionRepository(AgentSessionStore.all(homes))
    }
}
