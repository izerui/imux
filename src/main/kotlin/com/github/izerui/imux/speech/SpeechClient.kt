package com.github.izerui.imux.speech

import com.github.izerui.imux.ImuxBundle
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** 语音合成失败；[message] 直接给用户看。 */
class SpeechFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 把一小段文字合成为 MP3。实现可能阻塞，勿在 EDT 调用。 */
fun interface SpeechSynthesizer {
    @Throws(SpeechFailure::class)
    fun synthesize(text: String): ByteArray
}

data class SpeechRequest(
    val endpoint: String,
    val apiKey: String,
    val voice: String,
    val speed: Double,
)

/**
 * 用户填的服务地址补全成 `.../v1/audio/speech`。
 * 接受 `https://host`、`https://host/v1`，或已经写全的 `.../audio/speech`；末尾斜杠忽略。
 */
fun speechUrl(endpoint: String): String {
    val base = endpoint.trim().trimEnd('/')
    return when {
        base.endsWith("/audio/speech") -> base
        base.endsWith("/v1") -> "$base/audio/speech"
        else -> "$base/v1/audio/speech"
    }
}

/** 请求体，OpenAI `audio.speech.create` 的字段。 */
internal fun speechBody(
    text: String,
    voice: String,
    speed: Double,
): String =
    JsonObject().apply {
        addProperty("model", "tts-1")
        addProperty("input", text)
        addProperty("voice", voice)
        addProperty("speed", speed)
        addProperty("response_format", "mp3")
    }.toString()

/** 服务端返回的错误说明：OpenAI 风格的 `{"error":{"message":...}}`，取不到就用状态码。 */
internal fun errorMessageOf(
    status: Int,
    body: String,
): String {
    val message =
        runCatching {
            JsonParser.parseString(body).asJsonObject.getAsJsonObject("error")?.get("message")?.asString
        }.getOrNull()?.takeIf { it.isNotBlank() }
    return if (message != null) "HTTP $status: $message" else "HTTP $status"
}

/** OpenAI 兼容的 `/v1/audio/speech`（open-tts、OpenAI 等）。 */
class OpenAiSpeechSynthesizer(
    private val request: () -> SpeechRequest,
    private val client: HttpClient = sharedClient,
) : SpeechSynthesizer {
    override fun synthesize(text: String): ByteArray {
        val req = request()
        if (req.endpoint.isBlank()) throw SpeechFailure(ImuxBundle.message("speech.error.no.endpoint"))
        val uri =
            runCatching { URI.create(speechUrl(req.endpoint)) }.getOrElse {
                throw SpeechFailure(ImuxBundle.message("speech.error.bad.endpoint", req.endpoint), it)
            }
        val http =
            HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .apply { if (req.apiKey.isNotBlank()) header("Authorization", "Bearer ${req.apiKey}") }
                .POST(HttpRequest.BodyPublishers.ofString(speechBody(text, req.voice, req.speed)))
                .build()
        val response =
            try {
                client.send(http, HttpResponse.BodyHandlers.ofByteArray())
            } catch (e: IOException) {
                throw SpeechFailure(ImuxBundle.message("speech.error.network", e.message ?: e.javaClass.simpleName), e)
            } catch (e: IllegalArgumentException) {
                throw SpeechFailure(ImuxBundle.message("speech.error.bad.endpoint", req.endpoint), e)
            }
        val status = response.statusCode()
        val body = response.body() ?: ByteArray(0)
        if (status !in 200..299) {
            throw SpeechFailure(ImuxBundle.message("speech.error.server", errorMessageOf(status, String(body, Charsets.UTF_8))))
        }
        if (body.isEmpty()) throw SpeechFailure(ImuxBundle.message("speech.error.server", "HTTP $status (empty)"))
        return body
    }

    companion object {
        private val sharedClient: HttpClient =
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
    }
}
