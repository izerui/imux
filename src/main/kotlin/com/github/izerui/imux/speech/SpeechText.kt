package com.github.izerui.imux.speech

/**
 * 把助手的 Markdown 正文变成适合念出来的话。纯函数，无 IO。
 *
 * 语音服务（open-tts）自己也会去掉 Markdown 标记，但它保留代码块里的代码，念出来是一串符号；
 * 表格、长链接同理。这些在这里先换成一句占位说明，其余格式符号去掉，公式（`$...$`）原样交给服务端转读法。
 */
object SpeechTextCleaner {
    private val FENCE = Regex("^\\s*(```|~~~)")
    private val TABLE_ROW = Regex("^\\s*\\|.*\\|\\s*$")
    private val HEADING = Regex("^\\s{0,3}#{1,6}\\s+")
    private val QUOTE = Regex("^\\s*>+\\s?")
    private val BULLET = Regex("^\\s*[-*+]\\s+")
    private val ORDERED = Regex("^\\s*(\\d+)[.)]\\s+")
    private val RULE = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    private val IMAGE = Regex("!\\[([^]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^]]+)]\\([^)]*\\)")
    private val URL = Regex("https?://[^\\s)\\]）」>]+")
    private val INLINE_CODE = Regex("`([^`]+)`")
    private val EMPHASIS = Regex("(\\*\\*|__|\\*|~~)")
    private val HTML_TAG = Regex("</?[a-zA-Z][^>]*>")
    private val SPACES = Regex("[ \\t]+")

    /** 行内代码超过这个长度（命令、路径）就不念内容。 */
    private const val INLINE_CODE_MAX = 40

    fun clean(
        markdown: String,
        placeholders: SpeechPlaceholders,
    ): String {
        val out = mutableListOf<String>()
        var inFence = false
        var inTable = false
        for (raw in markdown.lines()) {
            if (FENCE.containsMatchIn(raw)) {
                if (!inFence) out += placeholders.code
                inFence = !inFence
                inTable = false
                continue
            }
            if (inFence) continue
            if (TABLE_ROW.matches(raw)) {
                if (!inTable) out += placeholders.table
                inTable = true
                continue
            }
            inTable = false
            if (RULE.matches(raw)) continue
            val line = cleanLine(raw, placeholders)
            if (line.isNotBlank()) out += line
        }
        return out.joinToString("\n")
    }

    private fun cleanLine(
        raw: String,
        placeholders: SpeechPlaceholders,
    ): String {
        var line = raw
        line = HEADING.replace(line, "")
        line = QUOTE.replace(line, "")
        line = BULLET.replace(line, "")
        line = ORDERED.replace(line) { "${it.groupValues[1]}. " }
        line = IMAGE.replace(line) { it.groupValues[1] }
        line = LINK.replace(line) { it.groupValues[1] }
        line = URL.replace(line, placeholders.link)
        line = INLINE_CODE.replace(line) { m ->
            val code = m.groupValues[1]
            if (code.length > INLINE_CODE_MAX) placeholders.code else code
        }
        line = EMPHASIS.replace(line, "")
        line = HTML_TAG.replace(line, "")
        return SPACES.replace(line, " ").trim()
    }
}

/** 被略过的内容念成什么，随插件语言。 */
data class SpeechPlaceholders(
    val code: String,
    val table: String,
    val link: String,
)

/**
 * 把一段话切成依次合成的小段。第一段尽量短，让声音尽早出来；之后的段在句末合并到不超过 [max] 个字。
 * 纯函数，不丢字：所有输入字符（除去段首尾空白）都在输出里。
 */
object SpeechChunker {
    private val SENTENCE_END = setOf('。', '！', '？', '!', '?', '；', ';', '\n', '…')
    private val SOFT_BREAK = setOf('，', ',', '、', '：', ':', ' ')

    fun split(
        text: String,
        first: Int = 40,
        max: Int = 200,
    ): List<String> {
        require(first in 1..max) { "first=$first max=$max" }
        val sentences = sentences(text)
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        fun limit() = if (chunks.isEmpty()) first else max
        fun flush() {
            val chunk = current.toString().trim()
            if (chunk.isNotEmpty()) chunks += chunk
            current.setLength(0)
        }
        for (sentence in sentences) {
            if (current.isNotEmpty() && current.length + sentence.length > limit()) flush()
            if (sentence.length <= limit()) {
                current.append(sentence)
                // 第一段凑够一句就发，不等它长满
                if (chunks.isEmpty()) flush()
                continue
            }
            // 一句话本身太长：在逗号、空格处断开，实在没有就硬切
            var rest = sentence
            while (rest.length > limit()) {
                val cut = softCut(rest, limit())
                current.append(rest, 0, cut)
                flush()
                rest = rest.substring(cut)
            }
            current.append(rest)
        }
        flush()
        return chunks
    }

    private fun sentences(text: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for ((i, ch) in text.withIndex()) {
            current.append(ch)
            // 英文句号只在后面是空白或结尾时算句末，`v1.2`、`a.b` 这类不断开
            val englishStop = ch == '.' && (i == text.lastIndex || text[i + 1].isWhitespace())
            if (ch in SENTENCE_END || englishStop) {
                out += current.toString()
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out.filter { it.isNotBlank() }
    }

    private fun softCut(
        text: String,
        limit: Int,
    ): Int {
        for (i in limit - 1 downTo limit / 2) {
            if (text[i] in SOFT_BREAK) return i + 1
        }
        // 不把代理对（emoji 等）劈开
        return if (Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
    }
}
