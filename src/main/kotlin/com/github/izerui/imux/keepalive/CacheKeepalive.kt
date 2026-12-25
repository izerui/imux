package com.github.izerui.imux.keepalive

import com.github.izerui.imux.session.PromptCacheEstimate
import com.github.izerui.imux.session.claudeSettingsObjects
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * 会话保温（只有 Claude Code）：imux 随 Claude Code 加载的 mod（`src/main/claude-mods/imux-cache-keepalive`）在缓存快到期时
 * 重放最后一次请求，续上缓存，不进对话。这里是不碰平台的辅助判断：档位、时长选项、空闲压缩、别的保温插件、自动时长、会话记录位置。
 * 规则见 KeepaliveRules.kt；设计见 docs/superpowers/specs/2026-12-16-cache-keepalive-redesign.md。
 */

/** 缓存档位，跟随 CLI 自己的配置，imux 从会话记录读出来用。[ttl] 缓存保留多久；[poll] 关着时 mod 多久来问一次。 */
internal enum class KeepaliveTier(val code: String, val ttl: Duration, val poll: Duration) {
    FIVE_MINUTES("5m", Duration.ofMinutes(5), Duration.ofSeconds(30)),
    ONE_HOUR("1h", Duration.ofHours(1), Duration.ofMinutes(5)),
}

/** 会话当前的档位；还没有请求时为 null。 */
internal fun keepaliveTierOf(estimate: PromptCacheEstimate?): KeepaliveTier? = when {
    estimate == null -> null
    estimate.ttl >= Duration.ofHours(1) -> KeepaliveTier.ONE_HOUR
    else -> KeepaliveTier.FIVE_MINUTES
}

/** 保温时长的候选（最后一轮结束后再保温多久）。 */
internal val KEEPALIVE_SPANS: List<Duration> = listOf(
    Duration.ofMinutes(15), Duration.ofMinutes(30), Duration.ofHours(1), Duration.ofHours(2), Duration.ofHours(3), Duration.ofHours(5),
)

/** 保温时长比缓存本身的保留时间（档位）更长才有用；档位不知道时按 5 分钟算。 */
internal fun keepaliveSpanUseful(span: Duration, tier: KeepaliveTier?): Boolean = span > (tier ?: KeepaliveTier.FIVE_MINUTES).ttl

/**
 * 下拉里的时长：比缓存档位更长、又不超过这一档划算的上限（5 分钟档 15 分钟到 2 小时，1 小时档 2、3、5 小时）。
 * 上限按续命花费追平一次重建来定：5 分钟档每 4 分半续一次，以 Opus 5.5 读缓存 0.05 倍、重建 1.25 倍算，约 1 小时 50 分追平，
 * 再长白等的花费就超过回来重建；1 小时档每 54 分钟才续一次、重建 2 倍，几十小时才追平，5 小时仍划算。
 */
internal fun keepaliveOptions(tier: KeepaliveTier): List<Duration> =
    KEEPALIVE_SPANS.filter { keepaliveSpanUseful(it, tier) && it <= tier.maxSpan() }

/**
 * 选的时长 [span] 在档位 [tier] 上实际按多久保温：不比档位长的没用（null）；超过这一档划算上限的按上限算。
 * 时长记在会话上，档位却可能中途变（例如 1 小时档选了 5 小时，换模型后成了 5 分钟档）：每轮结束、每次收尾都按当下的档位重算，
 * 不会按 5 分钟档续满 5 小时；档位变回来，又按原来选的时长。档位不知道时按 5 分钟档算。
 */
internal fun keepaliveEffectiveSpan(span: Duration, tier: KeepaliveTier?): Duration? =
    span.takeIf { keepaliveSpanUseful(it, tier) }?.let { minOf(it, (tier ?: KeepaliveTier.FIVE_MINUTES).maxSpan()) }

/** 这一档下拉里最长的保温时长。 */
private fun KeepaliveTier.maxSpan(): Duration = when (this) {
    KeepaliveTier.FIVE_MINUTES -> Duration.ofHours(2)
    KeepaliveTier.ONE_HOUR -> Duration.ofHours(5)
}

/**
 * Claude Code 的空闲自动压缩开没开：配置目录 [home] 与项目 [cwd] 的 settings 里 `idleCompaction`，后读的覆盖先读的；都没写就是开着
 * （Claude Code 的默认）。只是「设置开着」，起不起作用还要看档位，见 [keepaliveBlock]。
 */
internal fun idleCompactionEnabled(home: Path?, cwd: String?): Boolean =
    claudeSettingsObjects(home, cwd)
        .mapNotNull { it.get("idleCompaction")?.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isBoolean }?.asBoolean }
        .lastOrNull() ?: true

/** 已知的 Claude Code 保温插件（插件名，不含 `@市场名`）。 */
internal val OTHER_WARMERS = listOf("cache-warmer", "cache-refresher", "cache-tax", "cachebeat")

/**
 * 用户自己装了并启用的保温插件名；没有返回 null。已装看配置目录 [home] 下 `plugins/installed_plugins.json`，
 * 启用看用户目录和项目 [cwd] 的 settings 里 `enabledPlugins` 的 `插件名@市场名: true`（后读的覆盖先读的）。读不了就当没有。
 */
internal fun otherWarmer(home: Path, cwd: String?): String? {
    val installed = runCatching {
        val file = home.resolve("plugins").resolve("installed_plugins.json")
        if (!Files.isRegularFile(file)) return null
        Files.newBufferedReader(file).use { JsonParser.parseReader(it) }.asJsonObject.getAsJsonObject("plugins").keySet()
    }.getOrNull() ?: return null
    val enabled = claudeSettingsObjects(home, cwd)
        .mapNotNull { it.get("enabledPlugins")?.takeIf { value -> value.isJsonObject }?.asJsonObject }
        .fold(mutableMapOf<String, Boolean>()) { all, plugins ->
            plugins.entrySet().forEach { (key, value) ->
                if (value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) all[key] = value.asBoolean
            }
            all
        }
    return installed.firstNotNullOfOrNull { key ->
        key.substringBefore('@').takeIf { it in OTHER_WARMERS && enabled[key] == true }
    }
}

/** 起步上下文可选的值（Token）：上下文少于它不保温；0 为不限。 */
internal val KEEPALIVE_MIN_TOKENS = listOf(0, 30_000, 50_000, 100_000, 200_000)

/** 起步上下文的默认值：10 万 Token。 */
internal const val KEEPALIVE_DEFAULT_MIN_TOKENS = 100_000

/** 设置里的起步上下文；设置值不在可选范围内时按默认的 10 万。 */
internal fun keepaliveMinTokens(
    tokens: Int = com.github.izerui.imux.settings.ImuxSettings.getInstance().state.cacheKeepaliveMinTokens,
): Long = (tokens.takeIf { it in KEEPALIVE_MIN_TOKENS } ?: KEEPALIVE_DEFAULT_MIN_TOKENS).toLong()

/** 设置里起步上下文的写法：0 是「不限」，其余按千写（10 万 → 100K）。 */
internal fun keepaliveMinTokensText(tokens: Int): String =
    if (tokens <= 0) com.github.izerui.imux.ImuxBundle.message("settings.keepalive.minTokens.none")
    else com.github.izerui.imux.ImuxBundle.message("settings.keepalive.minTokens.value", tokens / 1000)

/** 设置里开了「保温到期前压缩对话」（默认关）。 */
internal fun keepaliveCompactAtEnd(
    enabled: Boolean = com.github.izerui.imux.settings.ImuxSettings.getInstance().state.cacheKeepaliveCompactAtEnd,
): Boolean = enabled

/** 自动保温可选的时长（分钟）。 */
internal val KEEPALIVE_AUTO_MINUTES = listOf(15, 30, 60)

/** 设置里的自动保温时长；关着时为 null。设置值不在可选范围内时按 30 分钟。 */
internal fun keepaliveAutoDuration(
    enabled: Boolean = com.github.izerui.imux.settings.ImuxSettings.getInstance().state.cacheKeepaliveAutoEnabled,
    minutes: Int = com.github.izerui.imux.settings.ImuxSettings.getInstance().state.cacheKeepaliveAutoMinutes,
): Duration? = if (!enabled) null else Duration.ofMinutes((minutes.takeIf { it in KEEPALIVE_AUTO_MINUTES } ?: 30).toLong())

/**
 * 这个工程里某个 Claude 会话的记录文件：`<claudeHome>/projects/<工程目录编码>/<会话 id>.jsonl`，还没写出来时为 null。
 * 直接按位置算，不等会话列表扫到新文件（新会话第一轮结束时列表常常还没刷新）。会话 id 来自 mod 的 HTTP 请求，只认字母、数字和连字符。
 */
internal fun claudeTranscriptOf(claudeHome: Path, projectPath: String?, sessionId: String): Path? {
    if (projectPath == null || !SESSION_ID.matches(sessionId)) return null
    val dir = com.github.izerui.imux.session.ClaudeSessionReader(claudeHome).projectDirName(projectPath)
    return claudeHome.resolve("projects").resolve(dir).resolve("$sessionId.jsonl").takeIf { Files.isRegularFile(it) }
}

private val SESSION_ID = Regex("[A-Za-z0-9-]+")
