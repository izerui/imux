package com.github.izerui.imux.session

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

// 只认简单的 TOML 字符串和表头；无法确认模型和服务来源时不借用本地配置。
private val catalogSetting = Regex("""([a-z_]+)\s*=\s*"([^"\\]+)"\s*(?:#.*)?""")
private val windowSetting = Regex("""model_context_window\s*=\s*([0-9_]+)\s*(?:#.*)?""")

internal fun codexConfiguredWindow(codex: Path, model: String, providerId: String? = null, endpoint: String? = null, track: (Path) -> Unit = {}): Long? {
    var section = ""
    var provider: String? = null
    var catalog: String? = null
    var base: String? = null
    var configuredModel: String? = null
    var window: Long? = null
    for (raw in Files.readAllLines(codex.resolve("config.toml").also(track))) {
        val line = raw.trim()
        if (line.startsWith('[')) section = line.substringBefore('#').trim()
        if (section.isEmpty()) windowSetting.matchEntire(line)?.let {
            window = it.groupValues[1].replace("_", "").toLongOrNull()?.takeIf { size -> size > 0 }
        }
        val (key, value) = catalogSetting.matchEntire(line)?.destructured ?: continue
        when {
            section.isEmpty() && key == "model" -> configuredModel = value
            section.isEmpty() && key == "model_provider" -> provider = value
            section.isEmpty() && key == "model_catalog_json" -> catalog = value
            provider != null && section == "[model_providers.$provider]" && key == "base_url" -> base = value
        }
    }
    if (endpoint != null) {
        // Freehand 只借用同一地址的模型目录，Codex 自己的窗口覆盖值不跨 CLI。
        if (base?.trimEnd('/') != endpoint) return null
    } else {
        if (providerId != (provider ?: "openai")) return null
        if (model == configuredModel && window != null) return window
    }
    val path = Path.of(catalog ?: return null)
    if (!path.isAbsolute) return null
    track(path)
    return modelConfig(path)?.getAsJsonArray("models")?.windowFor("slug", model, "context_window")
}

internal fun piConfiguredWindow(home: Path, provider: String, model: String, track: (Path) -> Unit = {}): Long? {
    val config = modelConfig(home.resolve("models.json").also(track))?.getAsJsonObject("providers")?.getAsJsonObject(provider)
        ?: return null
    // Pi 合并自定义和扩展模型后，最后应用同一服务商的 modelOverrides。
    val override = config.get("modelOverrides")?.takeIf { it.isJsonObject }?.asJsonObject
        ?.get(model)?.takeIf { it.isJsonObject }?.asJsonObject?.get("contextWindow")
        ?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()?.takeIf { it > 0 }
    if (override != null) return override
    // Pi 的 provider-composer 只给 models 中显式定义的聊天模型补默认窗口。
    val chat = config.getAsJsonArray("models")?.singleOrNull {
        it.isJsonObject && it.asJsonObject.get("id")?.asString == model &&
            (it.asJsonObject.get("type")?.asString ?: "chat") == "chat"
    }?.asJsonObject ?: return null
    if (!chat.has("contextWindow")) return 128_000L
    return chat.get("contextWindow").asString.toLongOrNull()?.takeIf { it > 0 }
}

private fun modelConfig(path: Path) =
    if (Files.isRegularFile(path) && Files.size(path) <= 4_000_000) JsonParser.parseString(Files.readString(path)).asJsonObject else null

private fun JsonArray.windowFor(key: String, model: String, field: String): Long? =
    singleOrNull { it.isJsonObject && it.asJsonObject.get(key)?.asString == model }
        ?.asJsonObject?.get(field)?.asString?.toLongOrNull()?.takeIf { it > 0 }
