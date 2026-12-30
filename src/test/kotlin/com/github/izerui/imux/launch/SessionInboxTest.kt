package com.github.izerui.imux.launch

import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionInboxTest {
    @Test fun `重载后的首次取信接管仍在等待的旧连接`() = runBlocking {
        val inbox = SessionInbox()
        val old = async(start = CoroutineStart.UNDISPATCHED) { inbox.poll(JsonObject(), 500) }
        val fresh = async(start = CoroutineStart.UNDISPATCHED) { inbox.poll(JsonObject(), 500) }
        val sent = async { inbox.send(null, "第一条") }
        assertTrue(old.await()["stop"]?.asBoolean == true)
        val message = fresh.await()
        assertEquals("第一条", message["text"].asString)
        inbox.poll(ack(message, "accepted"), 0)
        assertEquals(BackgroundDelivery.ACCEPTED, sent.await())
        inbox.close()
    }

    private fun ack(message: JsonObject, status: String) = JsonObject().apply {
        add("id", message["id"])
        addProperty("status", status)
    }

    @Test fun `取信立即唤醒，确认后才算成功，重复回执不影响下一条`() = runBlocking {
        val inbox = SessionInbox()
        val poll = async(start = CoroutineStart.UNDISPATCHED) { inbox.poll(JsonObject()) }
        val first = async { inbox.send(null, "消息") }
        val second = async { inbox.send(null, "反馈") }
        val one = poll.await()
        assertEquals("消息", one["text"].asString)
        assertFalse(first.isCompleted)
        val two = inbox.poll(ack(one, "accepted"))
        assertEquals(BackgroundDelivery.ACCEPTED, first.await())
        assertEquals("反馈", two["text"].asString)
        inbox.poll(ack(one, "accepted"), 0)
        assertFalse(second.isCompleted)
        inbox.poll(ack(two, "rejected"), 0)
        assertEquals(BackgroundDelivery.UNAVAILABLE, second.await())
        inbox.close()
    }

    @Test fun `收件端没连接时失败，不会在以后补发`() = runBlocking {
        val inbox = SessionInbox(handoffMillis = 20)
        assertEquals(BackgroundDelivery.UNAVAILABLE, inbox.send(null, "无连接"))
        assertEquals(JsonObject(), inbox.poll(JsonObject(), 20))
        inbox.close()
        assertTrue(inbox.poll(JsonObject())["stop"].asBoolean)
    }

    @Test fun `关闭时未取走的消息不能再交付`() = runBlocking {
        val inbox = SessionInbox()
        val sent = async(start = CoroutineStart.UNDISPATCHED) { inbox.send(null, "未取") }
        inbox.close()
        assertTrue(inbox.poll(JsonObject())["stop"].asBoolean)
        assertEquals(BackgroundDelivery.UNAVAILABLE, sent.await())
        assertEquals(BackgroundDelivery.UNAVAILABLE, inbox.send(null, "关闭后"))
    }

    @Test fun `取走后断开或没回执时结果未知，不重复投递`() = runBlocking {
        for (close in listOf(false, true)) {
            val inbox = SessionInbox(acknowledgementMillis = 100)
            val sent = async { inbox.send(null, "已取") }
            assertEquals("已取", inbox.poll(JsonObject())["text"].asString)
            if (close) inbox.close()
            assertEquals(BackgroundDelivery.UNKNOWN, sent.await())
            assertFalse(inbox.poll(JsonObject(), 10).has("text"))
            inbox.close()
        }
    }
}
