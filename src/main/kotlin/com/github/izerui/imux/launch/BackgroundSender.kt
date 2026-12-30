package com.github.izerui.imux.launch

import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal enum class BackgroundDelivery { ACCEPTED, UNAVAILABLE, UNKNOWN }

internal interface BackgroundSender : AutoCloseable {
    suspend fun send(sessionId: String?, text: String): BackgroundDelivery
}

/** 每个标签一条长连接式取信通道。没有本地积压，收件端取到后在下一次请求里确认提交结果。 */
internal class SessionInbox(
    private val handoffMillis: Long = 2000,
    private val acknowledgementMillis: Long = 5000,
) : BackgroundSender {
    private class Message(val text: String) {
        val id = UUID.randomUUID().toString()
        val result = CompletableDeferred<BackgroundDelivery>()
    }

    private class InboxClosed : CancellationException("Inbox closed")
    private val channel = Channel<Message>(Channel.RENDEZVOUS)
    private val receiver = AtomicReference<CompletableDeferred<Unit>?>()
    private val order = Mutex()
    @Volatile private var current: Message? = null

    override suspend fun send(sessionId: String?, text: String): BackgroundDelivery = order.withLock {
        val message = Message(text)
        current = message
        try {
            withTimeoutOrNull(handoffMillis) { channel.send(message) } ?: return BackgroundDelivery.UNAVAILABLE
            withTimeoutOrNull(acknowledgementMillis) { message.result.await() } ?: BackgroundDelivery.UNKNOWN
        } catch (_: InboxClosed) {
            BackgroundDelivery.UNAVAILABLE
        } finally {
            current = null
        }
    }

    suspend fun poll(request: JsonObject, waitMillis: Long = 20_000): JsonObject {
        val id = request.get("id")?.takeIf { it.isJsonPrimitive }?.asString
        current?.takeIf { it.id == id }?.result?.complete(when (request.get("status")?.takeIf { it.isJsonPrimitive }?.asString) {
            "accepted" -> BackgroundDelivery.ACCEPTED
            "rejected" -> BackgroundDelivery.UNAVAILABLE
            else -> BackgroundDelivery.UNKNOWN
        })
        // 扩展重载时旧 HTTP 请求可能仍在服务端等待。新请求接管后旧请求只能退出。
        val replaced = CompletableDeferred<Unit>()
        receiver.getAndSet(replaced)?.complete(Unit)
        try {
            return withTimeoutOrNull(waitMillis) {
                val message = select<Message?> {
                    replaced.onAwait { null }
                    channel.onReceiveCatching { it.getOrNull() }
                }
                JsonObject().apply {
                    if (message == null) addProperty("stop", true)
                    else {
                        addProperty("id", message.id)
                        addProperty("text", message.text)
                    }
                }
            } ?: JsonObject()
        } finally {
            receiver.compareAndSet(replaced, null)
        }
    }

    override fun close() {
        // close() still allows a waiting sender to hand off its message.
        channel.cancel(InboxClosed())
        current?.result?.complete(BackgroundDelivery.UNKNOWN)
    }
}
