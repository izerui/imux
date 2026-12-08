package com.github.izerui.imux.desktop

import com.github.izerui.imux.monitor.SessionMonitor
import com.github.izerui.imux.terminal.TerminalHost
import com.intellij.ide.impl.ProjectUtil
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpHeaderNames
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpUtil
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.QueryStringDecoder
import io.netty.util.CharsetUtil
import org.jetbrains.ide.HttpRequestHandler
import org.jetbrains.io.send

/**
 * 桌面监视器的两个接口：`GET sessions` 只读报出打开着的标签，`POST focus` 只选中已开标签。
 *
 * **令牌是唯一门禁**：loopback 限制由父类 `isAccessible` 保证，但本机任意进程都能打进来。
 * 读取与跳转都要上 EDT，所以先在 Netty 线程读完请求体（返回后平台会释放 ByteBuf），
 * 再转到池线程等 EDT，不占住 Netty 的事件循环。
 */
internal class DesktopHandler : HttpRequestHandler() {

    override fun isSupported(request: FullHttpRequest): Boolean =
        desktopRouteOf(request.uri(), request.method().name()) != null

    override fun process(
        urlDecoder: QueryStringDecoder,
        request: FullHttpRequest,
        context: ChannelHandlerContext,
    ): Boolean {
        val route = desktopRouteOf(request.uri(), request.method().name()) ?: return false
        val channel = context.channel()
        val version = request.protocolVersion()
        val keepAlive = HttpUtil.isKeepAlive(request)
        if (!desktopTokenMatches(request.headers().get(DESKTOP_TOKEN_HEADER), service<DesktopRegistry>().token)) {
            LOG.warn("拒绝令牌不匹配的桌面监视器请求")
            respond(channel, version, keepAlive, HttpResponseStatus.FORBIDDEN, "{}")
            return true
        }
        val body = request.content().toString(CharsetUtil.UTF_8)
        val flight = if (route == DesktopRoute.SESSIONS) sessionsFlight else focusFlight
        ApplicationManager.getApplication().executeOnPooledThread {
            val accepted = flight.tryRun {
                val (status, json) = try {
                    when (route) {
                        DesktopRoute.SESSIONS -> HttpResponseStatus.OK to onEdt { sessionsJsonNow() }
                        DesktopRoute.FOCUS -> focus(body)
                    }
                } catch (e: Exception) {
                    LOG.warn("桌面监视器请求处理失败", e)
                    HttpResponseStatus.INTERNAL_SERVER_ERROR to "{}"
                }
                respond(channel, version, keepAlive, status, json)
            }
            // 上一个还在等 EDT（IDE 卡住）：不再排队，让桌面端下一拍再来
            if (!accepted) respond(channel, version, keepAlive, HttpResponseStatus.SERVICE_UNAVAILABLE, "{}")
        }
        return true
    }

    private val sessionsFlight = SingleFlight()
    private val focusFlight = SingleFlight()

    private fun focus(body: String): Pair<HttpResponseStatus, String> {
        val request = parseFocusRequest(body) ?: return HttpResponseStatus.BAD_REQUEST to "{}"
        val found = onEdt {
            // any() 只为读状态；跳转要动编辑器和焦点，弹着模态框时不做
            if (focusGate(ModalityState.current() != ModalityState.nonModal()) == FocusGate.BUSY) return@onEdt null
            val project = openProjects().firstOrNull { it.locationHash == request.projectId } ?: return@onEdt false
            val host = TerminalHost.getInstance(project)
            val key = host.openTabsByTabId()[request.tabId] ?: return@onEdt false
            ProjectUtil.focusProjectWindow(project, true)
            if (!host.focusOpenTab(request.tabId)) return@onEdt false
            SessionMonitor.getInstance(project).clearUnread(key)
            true
        }
        return when (found) {
            null -> HttpResponseStatus.CONFLICT to "{}"
            true -> HttpResponseStatus.OK to "{}"
            false -> HttpResponseStatus.NOT_FOUND to "{}"
        }
    }

    private fun sessionsJsonNow(): String = sessionsJson(
        idePid = ProcessHandle.current().pid(),
        ideName = "${ApplicationNamesInfo.getInstance().fullProductNameWithEdition} ${ApplicationInfo.getInstance().fullVersion}",
        projects = openProjects().map(::collectProject),
    )

    private fun openProjects(): List<Project> =
        ProjectManager.getInstance().openProjects.filter { !it.isDisposed && !it.isDefault }

    /** 在 EDT 上算出结果；`any()` 让弹着模态框时也能回答，读状态与选中标签都不受模态限制。 */
    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait({ result = runCatching(block) }, ModalityState.any())
        return result!!.getOrThrow()
    }

    private fun respond(channel: Channel, version: HttpVersion, keepAlive: Boolean, status: HttpResponseStatus, body: String) {
        if (!channel.isActive) return
        val response = DefaultFullHttpResponse(version, status, Unpooled.copiedBuffer(body, Charsets.UTF_8))
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=utf-8")
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes())
        response.send(channel, keepAlive)
    }
}

private val LOG = logger<DesktopHandler>()
