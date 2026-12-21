package com.github.izerui.imux.session

import com.google.gson.Gson
import com.google.gson.JsonElement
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
internal class ModelWindows private constructor(
    private val providers: Map<String, Map<String, Long>>,
    private val publishers: Map<String, Long>,
) {
    private val unambiguous = providers.values.flatMap { it.entries }.groupBy({ it.key }, { it.value })
        .mapValues { (_, sizes) -> sizes.distinct().singleOrNull() }

    fun lookup(provider: String?, model: String): WindowLimit? {
        providers[provider]?.get(model)?.let { return WindowLimit(it, WindowSource.PROVIDER) }
        if ('/' in model) providers[model.substringBefore('/')]?.get(model.substringAfter('/'))?.let {
            return WindowLimit(it, WindowSource.PROVIDER)
        }
        return publishers[model]?.let { WindowLimit(it, WindowSource.PUBLISHER) }
            ?: unambiguous[model]?.let { WindowLimit(it, WindowSource.CATALOG) }
    }

    fun compact(): String = Gson().toJson(mapOf("providers" to providers, "publishers" to publishers))

    companion object {
        private fun JsonElement.sizeValue() =
            takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()?.takeIf { it > 0 }

        private fun JsonElement.context() = asJsonObject.getAsJsonObject("limit")?.get("context")?.sizeValue()

        fun parse(json: String, models: String = "{}"): ModelWindows {
            val labs = JsonParser.parseString(models).asJsonObject.entrySet().mapNotNull { (id, model) ->
                model.context()?.let { id to it }
            }.toMap()
            // 不同厂商可能使用同一个简称。只有能唯一定位原厂时，才采用简称或中转站的别名。
            val aliases = mutableMapOf<String, MutableSet<String>>()
            for (id in labs.keys) aliases.getOrPut(id.substringAfter('/')) { mutableSetOf() }.add(id)
            val providers = mutableMapOf<String, Map<String, Long>>()
            for ((name, entry) in JsonParser.parseString(json).asJsonObject.entrySet()) {
                val sizes = mutableMapOf<String, Long>()
                for ((id, model) in entry.asJsonObject.getAsJsonObject("models")?.entrySet().orEmpty()) {
                    val type = model.asJsonObject.get("type")?.asString
                    if (type != null && type != "chat") continue
                    val canonical = model.asJsonObject.get("canonical_id")?.takeIf { it.isJsonPrimitive }?.asString
                    if (canonical != null) aliases.getOrPut(id) { mutableSetOf() }.add(canonical)
                    model.context()?.let { sizes[id] = it }
                }
                if (sizes.isNotEmpty()) providers[name] = sizes
            }
            require(providers.isNotEmpty())
            val publishers = labs.toMutableMap()
            aliases.forEach { (alias, ids) ->
                ids.singleOrNull()?.let(labs::get)?.let { publishers.putIfAbsent(alias, it) }
            }
            return ModelWindows(providers, publishers)
        }

        fun fromCompact(json: String): ModelWindows {
            val root = JsonParser.parseString(json).asJsonObject
            fun sizes(value: JsonElement) = value.asJsonObject.entrySet().associate { (key, n) ->
                key to requireNotNull(n.sizeValue())
            }
            val providers = root.getAsJsonObject("providers").entrySet().associate { (id, value) -> id to sizes(value) }
            return ModelWindows(providers, sizes(root.get("publishers"))).also { it.validate() }
        }

        private fun ModelWindows.validate() {
            require(publishers.isNotEmpty() && REQUIRED_PLANS.all { !providers[it].isNullOrEmpty() })
        }
    }
}

private val REQUIRED_PLANS = listOf("openai-codex", "openai-chatgpt", "google-ai-plan")

internal object WindowCatalog {
    private val bundled by lazy {
        val resource = checkNotNull(javaClass.getResourceAsStream("/model-windows.json"))
        resource.bufferedReader().use { ModelWindows.fromCompact(it.readText()) }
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
            val file = Path.of(PathManager.getSystemPath(), "imux", "model-windows-v2.json")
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
        return ModelWindows.fromCompact(Files.readString(file))
    }

    internal fun refresh(file: Path, fetch: (String) -> ByteArray): ModelWindows {
        fun get(path: String): String {
            val bytes = fetch("https://models.dev/$path")
            require(bytes.size <= MAX_BYTES)
            return bytes.decodeToString()
        }
        val providers = get("experimental/v2.0/api.json?include=${REQUIRED_PLANS.joinToString(",")}")
        val data = ModelWindows.parse(providers, get("models.json?type=all")).compact()
        val catalog = ModelWindows.fromCompact(data)
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, "models", ".tmp")
        try {
            Files.writeString(temp, data)
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        return catalog
    }

    internal fun download(url: String): ByteArray {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 5000
            connection.readTimeout = 15000
            connection.setRequestProperty("Accept-Encoding", "gzip")
            require(connection.responseCode == 200)
            return connection.inputStream.use { stream ->
                val decoded = if (connection.contentEncoding == "gzip") java.util.zip.GZIPInputStream(stream) else stream
                decoded.use { it.readNBytes(MAX_BYTES + 1) }
            }
        } finally {
            connection.disconnect()
        }
    }
}
