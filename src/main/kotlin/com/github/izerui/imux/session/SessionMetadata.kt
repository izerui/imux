package com.github.izerui.imux.session

import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project

enum class TagOperation { ADD, REMOVE, REPLACE, CLEAR }

internal const val MAX_SESSION_TAGS = 3

internal fun normalizeTags(values: List<String>): List<String>? =
    values.map(String::trim).distinct().takeIf { tags ->
        tags.size <= MAX_SESSION_TAGS && tags.all { tag ->
            tag.length in 1..64 && tag.none { it.isISOControl() || it in ",，\u2028\u2029" }
        }
    }

/** 沿用已有工作区存储名，升级后保留标签。临时编号下次启动会重复使用，只能留在内存。 */
@Service(Service.Level.PROJECT)
@State(name = "ImuxSessionTags", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class SessionMetadata : SerializablePersistentStateComponent<SessionMetadata.State>(State()) {
    data class State(
        @JvmField val tags: Map<String, String> = emptyMap(),
        @JvmField val titles: Map<String, String> = emptyMap(),
        /** 首次收信前已有的 CLI 标题只供显示，可能是旧消息摘要，不能拿来署名。 */
        @JvmField val originalTitles: Map<String, String> = emptyMap(),
    )

    // 编辑器可能在后台线程读取标签页标题，写入仍集中在 EDT。
    private val pending = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val pendingTitles = mutableMapOf<String, String>()

    fun taskTitle(key: String): String? = pendingTitles[key] ?: state.titles[key]

    fun title(key: String): String? = taskTitle(key) ?: state.originalTitles[key]

    fun setTitle(key: String, title: String) {
        if (key.startsWith("pending-")) pendingTitles[key] = title
        else updateState { it.copy(titles = it.titles + (key to title), originalTitles = it.originalTitles - key) }
    }

    /** 只在交付成功后调用。换任务用新名称，普通传话保留原名，空会话才用首条任务命名。 */
    internal fun receiveTask(key: String, assigned: String?, previousTitle: String?, firstLine: String): String {
        if (assigned != null) {
            setTitle(key, assigned)
            return assigned
        }
        title(key)?.let { return it }
        if (previousTitle != null) {
            updateState { it.copy(originalTitles = it.originalTitles + (key to previousTitle)) }
            return previousTitle
        }
        setTitle(key, firstLine)
        return firstLine
    }

    fun delete(key: String) {
        closed(key)
        updateState { it.copy(tags = it.tags - key, titles = it.titles - key, originalTitles = it.originalTitles - key) }
    }

    operator fun get(key: String): List<String> =
        pending[key] ?: state.tags[key]?.split(',')?.take(MAX_SESSION_TAGS).orEmpty()

    fun edit(key: String, operation: TagOperation, values: List<String>): List<String>? {
        val current = get(key)
        val next = when (operation) {
            TagOperation.ADD -> normalizeTags(current + values) ?: return null
            TagOperation.REMOVE -> current - values.toSet()
            TagOperation.REPLACE -> normalizeTags(values) ?: return null
            TagOperation.CLEAR -> emptyList()
        }
        if (current == next) return current
        if (key.startsWith("pending-")) {
            if (next.isEmpty()) pending.remove(key) else pending[key] = next
        } else {
            updateState { old ->
                old.copy(tags = if (next.isEmpty()) old.tags - key else old.tags + (key to next.joinToString(",")))
            }
        }
        return next
    }

    fun bind(from: String, to: String) {
        // /clear 切到另一段正式会话时，旧记录保留自己的标签。
        pending.remove(from)?.let { edit(to, TagOperation.REPLACE, it) }
        pendingTitles.remove(from)?.let { setTitle(to, it) }
    }

    fun closed(key: String) {
        pending.remove(key)
        pendingTitles.remove(key)
    }

    companion object {
        fun getInstance(project: Project): SessionMetadata = project.getService(SessionMetadata::class.java)
    }
}
