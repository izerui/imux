package com.github.izerui.imux.session

import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal enum class WindowSource(val estimated: Boolean, val tip: String) {
    REPORTED(false, "meter.source.report"),
    CONFIG(false, "meter.source.config"),
    SHARED(true, "meter.source.shared"),
    PROVIDER(true, "meter.source.provider"),
    PUBLISHER(true, "meter.source.publisher"),
    CATALOG(true, "meter.context.estimated"),
    INFERRED(true, "meter.source.inferred"),
}

internal data class WindowLimit(val size: Long, val source: WindowSource)

/** Only public provider/model identifiers and context limits. Never send a local model name to the directory. */
internal class ModelWindows private constructor(private val providers: Map<String, Map<String, Long>>) {
    private val unambiguous = providers.values.flatMap { it.entries }.groupBy({ it.key }, { it.value })
        .mapValues { (_, sizes) -> sizes.distinct().singleOrNull() }

    fun lookup(provider: String?, model: String): WindowLimit? {
        providers[provider]?.get(model)?.let { return WindowLimit(it, WindowSource.PROVIDER) }
        if ('/' in model) providers[model.substringBefore('/')]?.get(model.substringAfter('/'))?.let {
            return WindowLimit(it, WindowSource.PROVIDER)
        }
        // Compatible gateways may publish different limits. Prefer the publisher over an arbitrary gateway.
        val publisher = when {
            model.startsWith("gpt-") -> "openai"
            model.startsWith("claude-") -> "anthropic"
            else -> null
        }
        return providers[publisher]?.get(model)?.let { WindowLimit(it, WindowSource.PUBLISHER) }
            ?: unambiguous[model]?.let { WindowLimit(it, WindowSource.CATALOG) }
    }

    companion object {
        fun parse(json: String, compact: Boolean = false): ModelWindows {
            val providers = buildMap {
                for ((name, entry) in JsonParser.parseString(json).asJsonObject.entrySet()) {
                    val models = if (compact) entry.asJsonObject else entry.asJsonObject.getAsJsonObject("models") ?: continue
                    val sizes = buildMap {
                        for ((id, model) in models.entrySet()) {
                            val value = if (compact) model else model.asJsonObject.getAsJsonObject("limit")?.get("context")
                            if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) continue
                            val size = value.asString.toLongOrNull() ?: continue
                            if (size > 0) put(id, size)
                        }
                    }
                    if (sizes.isNotEmpty()) put(name, sizes)
                }
            }
            require(providers.isNotEmpty())
            return ModelWindows(providers)
        }
    }
}

internal object WindowCatalog {
    private val bundled by lazy {
        val resource = checkNotNull(javaClass.getResourceAsStream("/model-windows.json"))
        resource.bufferedReader().use { ModelWindows.parse(it.readText(), compact = true) }
    }
    @Volatile var current: ModelWindows? = null
        private set

    fun lookup(provider: String?, model: String): WindowLimit? =
        (current ?: bundled).lookup(provider, model)

    private val day = Duration.ofDays(1).toMillis()
    private var nextCheck = 0L

    fun watch(scope: CoroutineScope) = scope.launch(Dispatchers.IO) {
        while (true) {
            val wait = synchronized(WindowCatalog) {
                val now = System.currentTimeMillis()
                if (now >= nextCheck) {
                    nextCheck = now + day
                    0L
                } else nextCheck - now
            }
            if (wait > 0) {
                delay(wait.milliseconds)
                continue
            }
            val file = Path.of(PathManager.getSystemPath(), "imux", "models-dev.json")
            val modified = runCatching {
                val timestamp = Files.getLastModifiedTime(file).toMillis()
                if (current == null) current = load(file)
                timestamp
            }.getOrNull()
            if (modified != null) {
                if (System.currentTimeMillis() - modified in 0 until day) {
                    synchronized(WindowCatalog) { nextCheck = modified + day }
                    continue
                }
            }
            runCatching { refresh(file, ::download) }.onSuccess { current = it }
        }
    }

    private const val MAX_BYTES = 24 * 1024 * 1024

    private fun load(file: Path): ModelWindows {
        require(Files.size(file) <= MAX_BYTES)
        return ModelWindows.parse(Files.readString(file))
    }

    internal fun refresh(file: Path, fetch: () -> ByteArray): ModelWindows {
        val data = fetch()
        require(data.size <= MAX_BYTES)
        val catalog = ModelWindows.parse(data.decodeToString())
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, "models", ".tmp")
        try {
            Files.write(temp, data)
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        return catalog
    }

    private fun download(): ByteArray {
        val connection = URI("https://models.dev/api.json").toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000
            connection.readTimeout = 15000
            require(connection.responseCode == 200)
            return connection.inputStream.use { it.readNBytes(MAX_BYTES + 1) }
        } finally {
            connection.disconnect()
        }
    }
}
