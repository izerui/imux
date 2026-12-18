package com.github.izerui.imux.session

import com.github.izerui.imux.model.AgentSession
import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.quoteNativeArgument
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/*
 * freehand 会话记录（`log/journal.jsonl`）的各种读法。每行一条记录，`kind` 区分种类（freehand 0.1.5，本机记录与源码核实）：
 * - `user`：`text` 是用户说的话（第一条前面附带 `<context>…</context>`，见 [stripFreehandContext]）、`turn` 是当时的轮数；
 * - `assistant`：`text` 是回复；`reasoning` 是思考过程；
 * - `tool_call`：`tool` 工具名、`args` 参数（JSON 文本）；`tool_result`：`tool`、`exit_code`、`output`；
 * - `model_call`：一次模型调用的用量。`input_tokens` 已含缓存读取（`cached_tokens`）与缓存写入（`cache_write_tokens`），
 *   `output_tokens` 已含思考（`reasoning_tokens`）——都是它按 OpenAI Responses 的口径归一过的；
 * - `cache_keepalive`：它自己在长命令期间续缓存的请求，也带用量；`interrupt`、`turn_end`（只在出错时写）等。
 * 写出来的 JSON 冒号后面带空格（`"kind": "user"`），按字面认行时要照这个写法。
 */

/** 以会话窗口为准。Freehand 的模型表缺项时，只采用同一 Responses 服务明确配置的同名模型窗口。 */
internal fun freehandContextWindow(journal: Path): Long? = runCatching {
    val config = freehandSessionDirOf(journal).resolve("config.json")
    val cfg = JsonParser.parseString(Files.readString(config)).asJsonObject
    cfg.long("context_window").takeIf { it > 0 }
        ?: cfg.getAsJsonObject("model_defaults")?.long("context_window")?.takeIf { it > 0 }
        ?: sharedModelWindow(cfg, Path.of(System.getenv("CODEX_HOME") ?: Path.of(System.getProperty("user.home"), ".codex").toString()))
}.getOrNull()

// 只认简单的 TOML 字符串和表头；不解析插值、转义或多行值，无法确认来源就不推测。
private val catalogSetting = Regex("""([a-z_]+)\s*=\s*"([^"\\]+)"\s*(?:#.*)?""")

internal fun sharedModelWindow(cfg: JsonObject, codex: Path): Long? {
    if (cfg.text("provider") != "openai-responses") return null
    val endpoint = cfg.text("api_base")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
    val model = cfg.text("model") ?: return null
    var section = ""
    var provider: String? = null
    var catalog: String? = null
    var base: String? = null
    for (raw in Files.readAllLines(codex.resolve("config.toml"))) {
        val line = raw.trim()
        if (line.startsWith('[')) section = line.substringBefore('#').trim()
        val (key, value) = catalogSetting.matchEntire(line)?.destructured ?: continue
        when {
            section.isEmpty() && key == "model_provider" -> provider = value
            section.isEmpty() && key == "model_catalog_json" -> catalog = value
            provider != null && section == "[model_providers.$provider]" && key == "base_url" -> base = value
        }
    }
    if (base?.trimEnd('/') != endpoint) return null
    val path = Path.of(catalog ?: return null)
    if (!path.isAbsolute || !Files.isRegularFile(path) || Files.size(path) > 4_000_000) return null
    val models = JsonParser.parseString(Files.readString(path)).asJsonObject.getAsJsonArray("models") ?: return null
    return models.singleOrNull { it.isJsonObject && it.asJsonObject.text("slug") == model }
        ?.asJsonObject?.long("context_window")?.takeIf { it > 0 }
}

/** 摘要请求不代表主对话；压缩落盘后先用估值，下一条正常请求再换回实测值。 */
internal fun freehandContextTokens(row: JsonObject): Long? = when (row.text("kind")) {
    "transcript_edit" -> row.long("tokens_after_est")
    "compaction" -> row.long("estimated_tokens_after")
    "model_call" -> if (row.text("purpose") == "compaction") null else row.long("input_tokens")
    else -> null
}?.takeIf { it > 0 }

private fun JsonObject.text(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private fun JsonObject.long(key: String): Long = get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: 0

/** 一次模型调用的去重键：时刻加这一轮里第几次请求（同一份记录被抄到分叉出来的会话里时键不变）。 */
private fun JsonObject.callKey(): String = "${get("ts")}:${get("request")}"

/** 对话正文：没有 message 对象，按 `kind` 合成 role 与 content；第一条用户消息去掉附带的环境信息。 */
internal object FreehandConversationFormat : ConversationRecordFormat {
    override fun messageOf(root: JsonObject): JsonObject? {
        val role = when (root.text("kind")) {
            "user" -> "user"
            "assistant" -> "assistant"
            else -> return null
        }
        val text = root.text("text") ?: return null
        return JsonObject().apply {
            addProperty("role", role)
            addProperty("content", if (role == "user") stripFreehandContext(text) else text)
        }
    }

    override fun isInjectedUserText(text: String): Boolean = false

    override fun hiddenFromTerminal(root: JsonObject, role: String): Boolean = false

    override fun isCompactSummary(root: JsonObject, role: String): Boolean = false

    override val treeKeys: TreeKeys? = null

    override fun isLinearRecordType(type: String?): Boolean = false

    /** 工具调用是独立的一行（同 Codex）。 */
    override fun isToolCallLine(line: String): Boolean = line.contains(TOOL_CALL_MARKER)

    private const val TOOL_CALL_MARKER = "\"kind\": \"tool_call\""
}

/**
 * bash 命令里的 MCP 调用：freehand 告诉模型用 `<调用命令> mcp call <服务> <工具> '<JSON 参数>'` 调工具（`mcp.note`），
 * 调用命令是 `freehand`、`python -m freehand` 或 imux 换成的那一条，都以 ` mcp call ` 接服务名与工具名。
 * [args] 是 tool_call 记的参数（JSON 文本，`command` 是命令）；认不出返回空。只列出工具（`mcp tools …`）的不算调用。
 */
internal fun freehandMcpCalls(args: String?): List<Pair<String, String>> {
    val command = args?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }?.text("command") ?: return emptyList()
    return MCP_CALL.findAll(command).map { it.groupValues[1].trim('\'', '"') to it.groupValues[2].trim('\'', '"') }.toList()
}

private val MCP_CALL = Regex("""\bmcp\s+call\s+(['"]?[\w.-]+['"]?)\s+(['"]?[\w.-]+['"]?)""")

/**
 * 用量：每条 `model_call` 是一次请求，「最近一次请求」占的上下文是它的输入（已含缓存部分）；窗口取会话自己的配置。
 * 工具调用按 `tool_call` 的工具名计；在 bash 里调的 MCP 工具从命令里认出服务与工具名，按服务汇总（见 [freehandMcpCalls]）。
 */
internal object FreehandUsageFormat : UsageFormat {
    override fun contextFraction(used: Long, window: Long): Double = plainContextFraction(used, window)

    override fun withSessionWindow(usage: SessionUsage, transcript: Path): SessionUsage =
        if (usage.window != null) usage else usage.copy(window = freehandContextWindow(transcript))

    /** freehand 没有写进别的文件的子代理。 */
    override fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?) = Unit

    override fun accept(row: JsonObject, acc: UsageAccumulator) {
        freehandContextTokens(row)?.let { acc.last = it }
        when (row.text("kind")) {
            "user" -> row.text("text")?.takeIf { it.startsWith("<context>") }?.let { acceptSkills(it, acc) }
            "tool_call" -> {
                val name = row.text("tool")?.takeIf(String::isNotBlank) ?: return
                // 调 MCP 工具是在 bash 里跑 `<调用命令> mcp call <服务> <工具> '<参数>'`（它给模型的说明就是这个写法）：
                // 认出来的按「服务的工具」记（与另外三家同一种名字，按服务汇总），不再记在 bash 名下；一条命令里调了几个就记几个
                val mcpCalls = if (name == "bash") freehandMcpCalls(row.text("args")) else emptyList()
                val names = mcpCalls.map { (server, tool) -> "mcp__${server}__$tool" }.ifEmpty { listOf(name) }
                names.forEach { acc.countCall(JsonObject().apply { addProperty("name", it) }, false, "id", mcpNamespace = false, skillTool = null) }
            }
            "model_call" -> {
                val input = row.long("input_tokens")
                val count = (input + row.long("output_tokens")).takeIf { it > 0 } ?: return
                acc.messages[row.callKey()] = count
                if (row.text("purpose") != "compaction") acc.model = row.text("model")
            }
        }
    }

    override val countsSkillCalls = false

    override val hiddenToolNames = emptySet<String>()

    /**
     * 第一条用户消息附带的环境信息里有技能清单：`<skills>` 段落里每行 `- 名字: 说明 (SKILL.md 路径)`。
     * 有环境信息却没有这一段（没有技能，或文件夹不受信任时它不列工程技能）就是确认没有技能。
     */
    private fun acceptSkills(context: String, acc: UsageAccumulator) {
        acc.skillsReported = true
        val start = context.indexOf("<skills>")
        if (start < 0) {
            acc.skills = emptyList()
            return
        }
        val end = context.indexOf("</skills>", start).takeIf { it > 0 } ?: context.length
        val entries = context.substring(start, end).lineSequence().mapNotNull { SKILL_LINE.matchEntire(it.trim()) }.toList()
        acc.descriptions.clear()
        acc.skills = entries.map { it.groupValues[1] }
        acc.locations = entries.associate { it.groupValues[1] to it.groupValues[3] }
        entries.forEach { acc.descriptions[it.groupValues[1]] = it.groupValues[2] }
    }

    private val SKILL_LINE = Regex("""^- ([^:]+): (.*) \(([^()]+SKILL\.md)\)$""")
}

/**
 * Token 账本：`model_call` 与它自己续缓存的 `cache_keepalive` 都是真花掉的用量。换成账本的口径：
 * 未命中缓存的输入 = 输入 − 缓存读取 − 缓存写入（freehand 的输入里含这两样），输出已含思考。
 */
internal object FreehandTokenUsageFormat : TokenUsageFormat {
    override val lineMarker: ByteArray get() = INPUT_MARKER

    override fun parser(previousTotal: Long?): TokenUsageLineParser = StatelessTokenParser(::freehandTokenRecord)

    override fun sessionRoots(homes: AgentHomes): List<Path> = listOf(homes.freehand.resolve("sessions"))

    private val INPUT_MARKER = "\"input_tokens\"".toByteArray()
}

internal fun freehandTokenRecord(line: String): TokenRecord? {
    val kind = freehandKind(line)
    if (kind != "model_call" && kind != "cache_keepalive") return null
    val row = freehandRow(line) ?: return null
    val at = freehandTimestamp(row)?.toEpochMilli() ?: return null
    val cached = row.long("cached_tokens")
    val written = row.long("cache_write_tokens")
    return TokenRecord(
        "$kind:${row.callKey()}",
        at,
        TokenCounts(
            input = (row.long("input_tokens") - cached - written).coerceAtLeast(0),
            output = row.long("output_tokens"),
            cacheWrite = written,
            cacheRead = cached,
        ),
    )
}

/**
 * 标题：freehand 自己会起（第一轮后写进 `session.json` 的 `title`），`/rename` 也写这里；imux 改标题写同一个字段，
 * 写法与它的 `session.set_title` 一致（读出整份、只改 title、先写临时文件再原子替换）。写的是这个会话自己的数据，不是全局配置。
 * 起标题的命令：freehand 没有「不留会话」的选项，每次会在它的会话库里留下一个后台会话（`interactive` 为假，列表不显示）。
 */
internal object FreehandSessionTitleFormat : SessionTitleFormat {
    override fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String =
        "freehand -p ${quoteNativeArgument(dialect, prompt, "freehand")}"

    override fun storedTitle(session: AgentSession, homes: AgentHomes): String? =
        sessionJson(freehandSessionDirOf(session.filePath))?.text("title")?.takeIf(String::isNotBlank)

    override fun writeTitle(session: AgentSession, title: String, homes: AgentHomes) {
        val dir = freehandSessionDirOf(session.filePath)
        val data = sessionJson(dir) ?: return
        data.addProperty("title", title)
        val target = dir.resolve("session.json")
        val temp = Files.createTempFile(dir, ".session", ".json")
        try {
            Files.writeString(temp, com.google.gson.GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(data))
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
