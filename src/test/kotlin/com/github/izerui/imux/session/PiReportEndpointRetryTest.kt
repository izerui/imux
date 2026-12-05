package com.github.izerui.imux.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 上报端点第一次没算出来（内置 HTTP 服务那一刻还没起来、端口异常）时，此前缓存永久为 null：之后打开的
 * Pi 标签一律拿不到上报凭据，`/new` 跟随、进度收口都失效，而且没有任何提示。要在后台继续重试。
 */
class PiReportEndpointRetryTest {
    private val ready = PiReportEndpoint("http://127.0.0.1:1/imux/pi-session", "token")

    @Test
    fun `第一次没算出来时在后台重试，算出来后之后打开的标签就能拿到`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = AtomicInteger()
        try {
            val cache = RetryingEndpoint(scope, { if (calls.incrementAndGet() < 3) null else ready }, retryDelayMillis = 10)
            assertNull("启动恢复照旧只等第一次计算，不被重试拖住", runBlocking { cache.computation.await() })
            val deadline = System.currentTimeMillis() + 5_000
            while (cache.latest == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(ready, cache.latest)
            assertEquals(3, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `第一次就算出来时不再重算`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = AtomicInteger()
        try {
            val cache = RetryingEndpoint(scope, { calls.incrementAndGet(); ready }, retryDelayMillis = 10)
            assertEquals(ready, runBlocking { cache.computation.await() })
            Thread.sleep(100)
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }
}
