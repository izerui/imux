package com.github.izerui.imux.session

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path

/**
 * 这个 Claude Code 会话的模型上下文窗口：先看 Claude Code 自己的配置，再按模型名推算（[claudeContextWindow]）。不依赖任何插件。
 *
 * 会话记录里写的模型名不带窗口后缀（`claude-opus-5-5`），但配置里常把模型映射成带 `[1m]` 的名字，
 * 例如 `env.ANTHROPIC_DEFAULT_OPUS_MODEL = claude-opus-5-5[1M]`，或 `model = opus[1m]`。配置里这个模型（或它的家族别名）
 * 带了 `[1m]`，就按 100 万算。读的是这个会话自己的配置目录（会话记录在 `<配置目录>/projects/…` 下，自然找得到，
 * 另设了 CLAUDE_CONFIG_DIR 也一样）里的 settings.json、settings.local.json，以及工作目录下项目自己 `.claude/` 里的这两个文件。
 */
internal fun claudeSessionWindow(transcript: Path, model: String?, cwd: String?): Long? =
    claudeConfiguredWindow(transcript, model, cwd) ?: claudeContextWindow(model)

internal fun claudeConfiguredWindow(transcript: Path, model: String?, cwd: String?, track: (Path) -> Unit = {}): Long? {
    val name = model?.trim()?.lowercase() ?: return null
    val home = transcript.toAbsolutePath().parent?.parent?.takeIf { it.fileName?.toString() == "projects" }?.parent
    val settings = claudeSettingsObjects(home, cwd, track)
    val disabled = settings.mapNotNull { json ->
        json.get("env")?.takeIf { it.isJsonObject }?.asJsonObject?.get(DISABLE_1M)
            ?.takeIf { it.isJsonPrimitive }?.asString
    }.lastOrNull() ?: System.getenv(DISABLE_1M)
    if (disabled == "1" || disabled.equals("true", ignoreCase = true)) {
        return TWO_HUNDRED_THOUSAND.takeIf { claudeContextWindow(name.substringAfterLast('/')) == ONE_MILLION }
    }
    if (name.endsWith(ONE_M_SUFFIX) || name.endsWith("-1m")) return ONE_MILLION
    return ONE_MILLION.takeIf { configuredOneMillion(settings).any { it.matches(name) } }
}

/** 配置里带 `[1m]` 的模型：完整模型名（`claude-opus-5-5`）或家族别名（`opus`）。 */
private class ConfiguredModel(private val base: String) {
    fun matches(model: String): Boolean =
        if (base in ALIASES) model.startsWith("claude-$base-") else model == base || model.startsWith("$base-")
}

private fun configuredOneMillion(settings: List<JsonObject>): List<ConfiguredModel> {
    return settings
        .flatMap(::modelsIn)
        .mapNotNull { value ->
            val lower = value.trim().lowercase()
            if (!lower.endsWith(ONE_M_SUFFIX)) return@mapNotNull null
            ConfiguredModel(lower.removeSuffix(ONE_M_SUFFIX).trim())
        }
}

/**
 * Claude Code 的配置文件，按读取顺序：配置目录 [home]（`~/.claude` 或 CLAUDE_CONFIG_DIR）下的 settings.json、settings.local.json，
 * 再是工作目录 [cwd] 下项目 `.claude/` 里的这两个。后读的覆盖先读的。不存在、读不了、不是 JSON 对象的跳过。
 */
internal fun claudeSettingsObjects(home: Path?, cwd: String?, track: (Path) -> Unit = {}): List<JsonObject> {
    val project = cwd?.takeIf(String::isNotBlank)?.let { runCatching { Path.of(it).resolve(".claude") }.getOrNull() }
    return listOfNotNull(home, project)
        .flatMap { dir -> listOf(dir.resolve("settings.json"), dir.resolve("settings.local.json")) }
        .onEach(track)
        .mapNotNull(::settingsObject)
}

private fun settingsObject(file: Path): JsonObject? = try {
    if (!Files.isRegularFile(file)) null
    else Files.newBufferedReader(file).use { JsonParser.parseReader(it) }.takeIf { it.isJsonObject }?.asJsonObject
} catch (_: Exception) {
    null
}

/** settings 里会写模型名的地方：顶层 `model`，以及 `env` 里的 ANTHROPIC_MODEL、ANTHROPIC_DEFAULT_*_MODEL。 */
private fun modelsIn(json: JsonObject): List<String> {
    fun JsonObject.str(key: String) = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    val env = json.get("env")?.takeIf { it.isJsonObject }?.asJsonObject
    val fromEnv = env?.keySet()?.filter { it == "ANTHROPIC_MODEL" || MODEL_ENV.matches(it) }?.mapNotNull(env::str).orEmpty()
    return listOfNotNull(json.str("model")) + fromEnv
}

/**
 * 按 Claude Code 会话记录里的模型名推算上下文窗口（Token 数）；认不出的模型返回 null（不显示占比，不乱猜）。
 *
 * 依据 Anthropic 官方模型表（2026-11）：Fable、Mythos 全系，Opus / Sonnet 4.6 及以后，Haiku 5 及以后都是 100 万；
 * Haiku 4.5 以及更早的 Opus / Sonnet（4.5、4.1、4、3.x）是 20 万。旧型号开了 100 万扩展时模型名带 `[1m]` 后缀。
 * Claude Code 也可能经中转接别家的模型（模型名不以 claude 开头），这时认不出，返回 null。
 */
internal fun claudeContextWindow(model: String?): Long? {
    val name = model?.trim()?.lowercase()?.takeIf { it.startsWith("claude") } ?: return null
    if (name.endsWith(ONE_M_SUFFIX) || name.endsWith("-1m")) return ONE_MILLION
    // 旧式「claude-版本-家族」（claude-3-5-sonnet-20241022）都是 3.x，20 万。
    if (OLD_STYLE.containsMatchIn(name)) return TWO_HUNDRED_THOUSAND
    val match = NEW_STYLE.find(name) ?: return null
    val family = match.groupValues[1]
    if (family == "fable" || family == "mythos") return ONE_MILLION
    val major = match.groupValues[2].toInt()
    // 次版本只认一两位数；八位的是日期（claude-sonnet-4-20250514），不是次版本。
    val minor = match.groupValues[3].takeIf { it.length in 1..2 }?.toInt() ?: 0
    val oneMillion = if (family == "haiku") major >= 5 else major >= 5 || (major == 4 && minor >= 6)
    return if (oneMillion) ONE_MILLION else TWO_HUNDRED_THOUSAND
}

/** 新式模型名：`claude-opus-5-5`、`claude-sonnet-4-6`、`claude-haiku-4-5-20251001`、`claude-fable-5-2`。 */
private val NEW_STYLE = Regex("^claude-(fable|mythos|opus|sonnet|haiku)-(\\d+)(?:-(\\d+))?")

/** 旧式模型名：`claude-3-5-sonnet-20241022`、`claude-3-opus-20240229`。 */
private val OLD_STYLE = Regex("^claude-\\d")

private val ALIASES = setOf("opus", "sonnet", "haiku", "fable", "mythos")
private val MODEL_ENV = Regex("ANTHROPIC_DEFAULT_[A-Z]+_MODEL")
private const val ONE_M_SUFFIX = "[1m]"
private const val DISABLE_1M = "CLAUDE_CODE_DISABLE_1M_CONTEXT"
private const val ONE_MILLION = 1_000_000L
private const val TWO_HUNDRED_THOUSAND = 200_000L
