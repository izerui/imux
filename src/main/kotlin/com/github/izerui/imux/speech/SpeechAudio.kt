package com.github.izerui.imux.speech

import com.github.izerui.imux.ImuxBundle
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.Header
import javazoom.jl.decoder.JavaLayerException
import javazoom.jl.decoder.SampleBuffer
import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.SourceDataLine

/** 把一段 MP3 放出来。阻塞到放完或 `stopped` 变为 true；勿在 EDT 调用。 */
fun interface SpeechAudioOut {
    @Throws(SpeechFailure::class)
    fun play(
        mp3: ByteArray,
        stopped: () -> Boolean,
    )
}

/**
 * JLayer 逐帧解码 MP3 → 16 位 PCM → 系统默认输出设备。三个平台都走 javax.sound，不调外部播放器。
 *
 * 每帧（约 24ms）检查一次 `stopped`，按下停止后立即丢掉声卡缓冲里剩下的声音，不等它放完。
 * 没有可用的音频设备（无声卡的 Linux、远程桌面）时抛 [SpeechFailure]，由调用方如实提示。
 */
class Mp3AudioOut : SpeechAudioOut {
    override fun play(
        mp3: ByteArray,
        stopped: () -> Boolean,
    ) {
        val bitstream = Bitstream(ByteArrayInputStream(mp3))
        val decoder = Decoder()
        var line: SourceDataLine? = null
        try {
            while (!stopped()) {
                val header: Header = bitstream.readFrame() ?: break
                val samples = decoder.decodeFrame(header, bitstream) as SampleBuffer
                bitstream.closeFrame()
                val output = line ?: openLine(samples.sampleFrequency, samples.channelCount).also { line = it }
                val bytes = toLittleEndian(samples.buffer, samples.bufferLength)
                output.write(bytes, 0, bytes.size)
            }
            // 一帧也没解出来：服务回的不是 MP3（填错地址、网关回了网页仍是 200）。如实报错，
            // 否则只是没声音，试听还会显示「播放成功」
            if (line == null && !stopped()) throw SpeechFailure(ImuxBundle.message("speech.error.decode", "not MP3 data"))
            line?.let { if (stopped()) it.flush() else it.drain() }
        } catch (e: JavaLayerException) {
            throw SpeechFailure(ImuxBundle.message("speech.error.decode", e.message ?: ""), e)
        } finally {
            line?.let {
                it.stop()
                it.close()
            }
            runCatching { bitstream.close() }
        }
    }

    private fun openLine(
        sampleRate: Int,
        channels: Int,
    ): SourceDataLine {
        val format = AudioFormat(sampleRate.toFloat(), 16, channels, true, false)
        return try {
            AudioSystem.getSourceDataLine(format).apply {
                open(format)
                start()
            }
        } catch (e: LineUnavailableException) {
            throw SpeechFailure(ImuxBundle.message("speech.error.no.audio.device"), e)
        } catch (e: IllegalArgumentException) {
            // 系统没有任何混音器能接这个格式（常见于没有声卡的机器）
            throw SpeechFailure(ImuxBundle.message("speech.error.no.audio.device"), e)
        } catch (e: SecurityException) {
            throw SpeechFailure(ImuxBundle.message("speech.error.no.audio.device"), e)
        }
    }
}

/** JLayer 给的是 short 样本；javax.sound 要小端字节。 */
internal fun toLittleEndian(
    samples: ShortArray,
    length: Int,
): ByteArray {
    val bytes = ByteArray(length * 2)
    for (i in 0 until length) {
        val s = samples[i].toInt()
        bytes[2 * i] = (s and 0xFF).toByte()
        bytes[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
    }
    return bytes
}
