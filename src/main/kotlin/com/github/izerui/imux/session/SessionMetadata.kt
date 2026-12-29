package com.github.izerui.imux.session

import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project

/** null 保留当前值，空列表清除标签。只在入口归一化，避免交付消息后才发现参数不合法。 */
data class SessionUpdate(val title: String? = null, val tags: List<String>? = null)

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
        @JvmField val creators: Map<String, String> = emptyMap(),
    )

    // 编辑器可能在后台线程读取标签页标题，写入仍集中在 EDT。
    private val pending = java.util.concurrent.ConcurrentHashMap<String, SessionUpdate>()
    private val pendingCreators = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun createdBy(key: String): String? = pendingCreators[key] ?: state.creators[key]

    /** 仅在新建时记录。创建者和新会话可能以任意顺序取得正式编号。 */
    internal fun recordCreator(key: String, creator: String) {
        if (key == creator || createdBy(key) != null) return
        if (key.startsWith("pending-") || creator.startsWith("imux-")) {
            pendingCreators[key] = creator
        } else {
            updateState { it.copy(creators = it.creators + (key to creator)) }
        }
    }

    fun taskTitle(key: String): String? = pending[key]?.title ?: state.titles[key]

    fun title(key: String): String? = taskTitle(key) ?: state.originalTitles[key]

    fun setTitle(key: String, title: String) = update(key, SessionUpdate(title = title))

    /** 空会话才用正文命名。已有的 CLI 标题只保留作显示，不能把它当作独立任务名发回去。 */
    internal fun receiveTask(key: String, change: SessionUpdate, previousTitle: String?, firstLine: String): String {
        val existing = title(key)
        val name = change.title ?: existing ?: previousTitle ?: firstLine
        if (change.title == null && existing == null && previousTitle != null) {
            update(key, change, original = previousTitle)
        } else {
            update(key, if (existing == null) change.copy(title = name) else change)
        }
        return name
    }

    internal fun update(key: String, change: SessionUpdate, original: String? = null) {
        val newTitle = change.title
        val newTags = change.tags
        if (newTitle == null && newTags == null && original == null) return
        if (key.startsWith("pending-")) {
            val old = pending[key]
            pending[key] = SessionUpdate(newTitle ?: old?.title, newTags ?: old?.tags)
            return
        }
        updateState { old ->
            old.copy(
                tags = when {
                    newTags == null -> old.tags
                    newTags.isEmpty() -> old.tags - key
                    else -> old.tags + (key to newTags.joinToString(","))
                },
                titles = if (newTitle == null) old.titles else old.titles + (key to newTitle),
                originalTitles = when {
                    newTitle != null -> old.originalTitles - key
                    original != null -> old.originalTitles + (key to original)
                    else -> old.originalTitles
                },
            )
        }
    }

    fun delete(key: String) {
        closed(key)
        pendingCreators.remove(key)
        updateState {
            it.copy(tags = it.tags - key, titles = it.titles - key, originalTitles = it.originalTitles - key,
                creators = it.creators - key)
        }
    }

    operator fun get(key: String): List<String> =
        pending[key]?.tags ?: state.tags[key]?.split(',')?.take(MAX_SESSION_TAGS).orEmpty()

    fun bind(from: String, to: String, tabId: String? = null) {
        // /clear 切到另一段正式会话时，旧记录保留自己的标签。
        if (!from.startsWith("pending-")) return
        pending.remove(from)?.let { update(to, it) }
        pendingCreators.remove(from)?.let { recordCreator(to, it) }
        if (tabId != null) {
            for ((child, creator) in pendingCreators) {
                if (creator == tabId) {
                    pendingCreators.remove(child)
                    recordCreator(child, to)
                }
            }
        }
    }

    fun closed(key: String) {
        pending.remove(key)
        if (key.startsWith("pending-")) pendingCreators.remove(key)
    }

    companion object {
        fun getInstance(project: Project): SessionMetadata = project.getService(SessionMetadata::class.java)
    }
}
