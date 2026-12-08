package com.github.izerui.imux.desktop

import com.github.izerui.imux.progress.ProgressEndReason
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 桌面监视器（`desktop/macos/` 下的独立 macOS 应用）与插件之间的协议。
 *
 * 插件只对外**只读**地报出打开着的会话标签，并提供「只选中已开标签」的跳转；
 * 不改变插件任何既有行为。设计见 `docs/superpowers/specs/2026-12-08-desktop-monitor-design.md`。
 * 字段名与取值同时被 Swift 端解析，改动须两端一起改并提升 [DESKTOP_PROTOCOL]。
 */
internal const val DESKTOP_SESSIONS_PATH = "/api/imux/desktop/sessions"
internal const val DESKTOP_FOCUS_PATH = "/api/imux/desktop/focus"
internal const val DESKTOP_TOKEN_HEADER = "x-imux-token"
internal const val DESKTOP_PROTOCOL = 1

internal enum class DesktopRoute { SESSIONS, FOCUS }

/** 只认 GET sessions 与 POST focus；其它一律 null，留给扩展点链上的别的 handler。 */
internal fun desktopRouteOf(uri: String, method: String): DesktopRoute? =
    when (uri.substringBefore('?')) {
        DESKTOP_SESSIONS_PATH -> DesktopRoute.SESSIONS.takeIf { method == "GET" }
        DESKTOP_FOCUS_PATH -> DesktopRoute.FOCUS.takeIf { method == "POST" }
        else -> null
    }

/** 令牌必须逐字相等：平台在这一层不做校验，本机任意进程都能打进来。 */
internal fun desktopTokenMatches(actual: String?, expected: String): Boolean =
    actual != null && actual == expected

internal enum class DesktopState(val wire: String) { WORKING("working"), WAITING("waiting"), IDLE("idle") }

/** 等确认优先：那时 CLI 已停下等人，显示成「干活中」用户就不会去点它。 */
internal fun desktopStateOf(waiting: Boolean, running: Boolean): DesktopState = when {
    waiting -> DesktopState.WAITING
    running -> DesktopState.WORKING
    else -> DesktopState.IDLE
}

internal fun lastTurnWire(reason: ProgressEndReason?): String? = when (reason) {
    ProgressEndReason.NORMAL -> "normal"
    ProgressEndReason.INTERRUPTED -> "interrupted"
    ProgressEndReason.FAILED -> "failed"
    ProgressEndReason.UNKNOWN, null -> null
}

internal data class DesktopSessionView(
    val tabId: String,
    val key: String,
    val agent: String,
    val title: String,
    val state: DesktopState,
    val lastTurn: String?,
    val percent: Int?,
    val message: String?,
    val reportedAt: Long?,
    val unread: Boolean,
)

internal data class DesktopProjectView(
    val id: String,
    val name: String,
    val path: String?,
    val sessions: List<DesktopSessionView>,
)

internal fun sessionsJson(idePid: Long, ideName: String, projects: List<DesktopProjectView>): String {
    val root = JsonObject()
    root.addProperty("protocol", DESKTOP_PROTOCOL)
    root.add("ide", JsonObject().apply {
        addProperty("pid", idePid)
        addProperty("name", ideName)
    })
    root.add("projects", JsonArray().apply {
        projects.forEach { project ->
            add(JsonObject().apply {
                addProperty("id", project.id)
                addProperty("name", project.name)
                addProperty("path", project.path)
                add("sessions", JsonArray().apply { project.sessions.forEach { add(sessionJson(it)) } })
            })
        }
    })
    return root.toString()
}

private fun sessionJson(s: DesktopSessionView): JsonObject = JsonObject().apply {
    addProperty("tabId", s.tabId)
    addProperty("key", s.key)
    addProperty("agent", s.agent)
    addProperty("title", s.title)
    addProperty("state", s.state.wire)
    addProperty("lastTurn", s.lastTurn)
    add(
        "progress",
        if (s.percent == null) JsonNull.INSTANCE else JsonObject().apply {
            addProperty("percent", s.percent)
            addProperty("message", s.message)
            addProperty("reportedAt", s.reportedAt)
        },
    )
    addProperty("unread", s.unread)
}

internal data class FocusRequest(val projectId: String, val tabId: String)

internal fun parseFocusRequest(body: String): FocusRequest? = runCatching {
    val obj = JsonParser.parseString(body).asJsonObject
    val projectId = obj["projectId"]?.takeIf { it.isJsonPrimitive }?.asString
    val tabId = obj["tabId"]?.takeIf { it.isJsonPrimitive }?.asString
    if (projectId.isNullOrEmpty() || tabId.isNullOrEmpty()) null else FocusRequest(projectId, tabId)
}.getOrNull()

/**
 * 同一时刻只放行一个计算；正在算时再来的直接被拒（调用方回 503）。
 *
 * 为什么要它：读状态要等 EDT，IDE 卡住（例如索引）时桌面端每秒仍来问一次，
 * 不拦就一秒压住一个池线程，EDT 恢复后还要连算几十遍——这会拖累 IDE 本身。
 */
internal class SingleFlight {
    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 放行时执行 [block] 并返回 true；已有计算在跑时不执行，返回 false。 */
    fun tryRun(block: () -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            block()
        } finally {
            running.set(false)
        }
        return true
    }
}

internal enum class FocusGate { ALLOWED, BUSY }

/** 弹着模态框时不跳转：在模态框背后切编辑器、抢焦点会打断用户正在做的事（调用方回 409）。 */
internal fun focusGate(modalShowing: Boolean): FocusGate = if (modalShowing) FocusGate.BUSY else FocusGate.ALLOWED
