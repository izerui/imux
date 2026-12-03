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
    fun `入队时锁内检查不通过就整批丢掉，通过才念`() {
        val played = Collections.synchronizedList(mutableListOf<String>())
        val player = SpeechPlayer(scope, { it.toByteArray() }, { mp3, _ -> played += String(mp3) }, listener)
        player.enqueue(listOf("已关掉后才到的")) { false }
        Thread.sleep(150)
        assertEquals(emptyList<String>(), played)
        assertFalse(player.busy)
        player.enqueue(listOf("正常的")) { true }
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("正常的"), played)
    }

    @Test
    fun `没有正在跑的批次时清空也报一次没在出声，状态不会卡在正在念`() {
        val reported = Collections.synchronizedList(mutableListOf<Pair<Boolean, Long>>())
        val player =
            SpeechPlayer(
                scope, { it.toByteArray() }, { _, _ -> },
                object : SpeechPlayerListener {
                    override fun speaking(active: Boolean, generation: Long) {
                        reported += active to generation
                    }

                    override fun failed(text: String, failure: SpeechFailure, generation: Long) {}
                },
            )
        player.clear()
        assertEquals(1, reported.size)
        assertFalse(reported.single().first)
        assertTrue("这条是当前代次的，不会被当成过期丢掉", player.isCurrent(reported.single().second))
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

    @Test
    fun `正在念与刚念完的一会儿内能拿到原文，过了这段时间就算没在念`() {
        var clock = 0L
        val playing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val player =
            SpeechPlayer(
                scope,
                { it.toByteArray() },
                { _, _ ->
                    playing.countDown()
                    release.await(5, TimeUnit.SECONDS)
                },
                listener,
                now = { clock },
            )
        assertEquals("没念过", null, player.echoReference())
        player.enqueue(listOf("正在念的这句"))
        assertTrue(playing.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("正在念的这句"), player.echoReference())
        release.countDown()
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        clock += SpeechPlayer.ECHO_TAIL_MS
        assertEquals("刚念完：识别比出声慢，仍要比对", listOf("正在念的这句"), player.echoReference())
        clock += 1
        assertEquals("过了余量：不再当成回声", null, player.echoReference())
    }

    @Test
    fun `连着念的好几段都留着比对，停下超过余量才整批清掉`() {
        var clock = 0L
        val player = SpeechPlayer(scope, { it.toByteArray() }, { _, _ -> clock += 10_000 }, listener, now = { clock })
        player.enqueue(listOf("第一段", "第二段", "第三段"))
        assertTrue(idle.await(5, TimeUnit.SECONDS))
        // 第一段结束已过去 20 秒，但这一阵是连着念的：识别引擎可能把三段合成一句才给出
        assertEquals(listOf("第一段", "第二段", "第三段"), player.echoReference())
        clock += SpeechPlayer.ECHO_TAIL_MS + 1
        assertEquals(null, player.echoReference())
    }

    @Test
    fun `朗读整个关掉时连刚念过的也忘掉，用户马上说的话不再按朗读时段处理`() {
        val playing = CountDownLatch(1)
        val player =
            SpeechPlayer(
                scope,
                { it.toByteArray() },
                { _, stopped ->
                    playing.countDown()
                    while (!stopped()) Thread.sleep(5)
                },
                listener,
            )
        player.enqueue(listOf("念到一半"))
        assertTrue(playing.await(5, TimeUnit.SECONDS))
        player.clear(forget = true)
        assertEquals(null, player.echoReference())
    }

    @Test
    fun `被打断的那一段已经出了声，清空后仍算刚念过`() {
        val playing = CountDownLatch(1)
        val player =
            SpeechPlayer(
                scope,
                { it.toByteArray() },
                { _, stopped ->
                    playing.countDown()
                    while (!stopped()) Thread.sleep(5)
                },
                listener,
            )
        player.enqueue(listOf("念到一半"))
        assertTrue(playing.await(5, TimeUnit.SECONDS))
        player.clear()
        assertEquals(listOf("念到一半"), player.echoReference())
    }
}

