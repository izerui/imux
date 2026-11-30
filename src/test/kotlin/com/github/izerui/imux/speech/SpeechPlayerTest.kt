package com.github.izerui.imux.speech

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SpeechPlayerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val idle = CountDownLatch(1)

    private val listener =
        object : SpeechPlayerListener {
            override fun speaking(
                active: Boolean,
                generation: Long,
            ) {
                events += "speaking:$active"
                if (!active) idle.countDown()
            }

            override fun failed(
                text: String,
                failure: SpeechFailure,
                generation: Long,
            ) {
                events += "failed:$text:${failure.message}"
                idle.countDown()
            }
        }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `按入队顺序一段接一段念完，合成的是原文`() {
        val played = Collections.synchronizedList(mutableListOf<String>())
        val player =
            SpeechPlayer(
                scope,
                { text -> text.toByteArray() },
                { mp3, _ -> played += String(mp3) },
                listener,
            )
        player.enqueue(listOf("一", "二", "三"))
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("一", "二", "三"), played)
        assertEquals(listOf("speaking:true", "speaking:false"), events)
        assertFalse(player.busy)
    }

    @Test
    fun `清空后立刻停声，旧的一批不再出声也不再回调`() {
        val started = CountDownLatch(1)
        val played = Collections.synchronizedList(mutableListOf<String>())
        val ended = CountDownLatch(1)
        val player =
            SpeechPlayer(
                scope,
                { text -> text.toByteArray() },
                { mp3, stopped ->
                    played += String(mp3)
                    started.countDown()
                    // 模拟一段很长的音频：直到被叫停（停止标记或线程中断，哪种先到都算）
                    try {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!stopped() && System.nanoTime() < deadline) Thread.sleep(5)
                    } finally {
                        ended.countDown()
                    }
                },
                listener,
            )
        player.enqueue(listOf("长的一段", "后面的"))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val clearedAt = System.nanoTime()
        player.clear()
        assertTrue("正在放的这段要被叫停", ended.await(1, TimeUnit.SECONDS))
        assertTrue("要立刻停，不能等这段放完", System.nanoTime() - clearedAt < TimeUnit.MILLISECONDS.toNanos(500))
        Thread.sleep(200)
        assertEquals("排着的不再念", listOf("长的一段"), played)
        assertEquals(listOf("speaking:true", "speaking:false"), events)
        assertFalse(player.busy)
    }

    @Test
    fun `合成失败报告没念出来的那段，后面排着的一并丢掉`() {
        val played = Collections.synchronizedList(mutableListOf<String>())
        val player =
            SpeechPlayer(
                scope,
                { text -> if (text == "坏") throw SpeechFailure("HTTP 500") else text.toByteArray() },
                { mp3, _ -> played += String(mp3) },
                listener,
                prefetch = 1,
            )
        player.enqueue(listOf("好", "坏", "也好"))
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertEquals(listOf("好"), played)
        assertTrue(events.toString(), events.contains("failed:坏:HTTP 500"))
        assertFalse(player.busy)
    }

    @Test
    fun `清空之后，旧的一批合成才失败也不会被当成当前失败`() {
        val synthStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failures = Collections.synchronizedList(mutableListOf<Long>())
        lateinit var player: SpeechPlayer
        player =
            SpeechPlayer(
                scope,
                { _ ->
                    synthStarted.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw SpeechFailure("late")
                },
                { _, _ -> },
                object : SpeechPlayerListener {
                    override fun speaking(active: Boolean, generation: Long) {}

                    override fun failed(text: String, failure: SpeechFailure, generation: Long) {
                        failures += generation
                    }
                },
            )
        player.enqueue(listOf("一句"))
        assertTrue(synthStarted.await(5, TimeUnit.SECONDS))
        player.clear()
        release.countDown()
        Thread.sleep(300)
        assertTrue("被清空的那一批不再回调失败：$failures", failures.none(player::isCurrent))
        assertFalse(player.busy)
    }

    @Test
    fun `合成失败不会让播放协程以异常结束（否则 IDE 会报内部错误）`() {
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val guarded =
            CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> uncaught += e })
        try {
            val player =
                SpeechPlayer(guarded, { throw SpeechFailure("HTTP 500") }, { _, _ -> }, listener)
            player.enqueue(listOf("一", "二", "三"))
            assertTrue(idle.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)
            assertEquals(emptyList<Throwable>(), uncaught)
            assertTrue(events.toString(), events.contains("failed:一:HTTP 500"))
        } finally {
            guarded.cancel()
        }
    }

    @Test
    fun `播放失败（没有音频设备）同样如实报告`() {
        val player =
            SpeechPlayer(
                scope,
                { text -> text.toByteArray() },
                { _, _ -> throw SpeechFailure("no device") },
                listener,
            )
        player.enqueue(listOf("一句"))
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        assertTrue(events.toString(), events.contains("failed:一句:no device"))
    }
}
