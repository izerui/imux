package com.github.izerui.imux.voice

/**
 * 朗读时打断朗读的口令。朗读时麦克风收进来的大多是喇叭声，听写不去分辨哪些话是谁说的，只认这几个口令：
 * 听到用户喊了就停下朗读，接下来是用户说话的时间。听写条上会提示可以说哪些。
 */
internal object VoiceStopWords {
    /** 长的放前面：「停止朗读」与「停止」都在时按长的算到底。英文供英文识别或中英混说时用。 */
    val WORDS = listOf("停止朗读", "不要念了", "别念了", "停一下", "停下", "暂停", "停止", "等一下", "stop", "pause", "wait")

    /**
     * [heard] 里最后一个用户喊的口令结束的位置（只数字母和数字），没有时为 -1。口令之后的才是用户接着说的要求。
     *
     * 喇叭念的内容里也可能有这些词（「发送后停止听写」）。念的原文是知道的，所以逐处过滤：
     * 一处口令连同紧挨着的前一个字、或连同后一个字，在正在念、刚念过的 [spoken] 里出现过，这一处就是喇叭念的；
     * 前后都对不上，才是用户喊的。原文里有这个词也不妨碍用户用它。
     */
    fun find(
        heard: String,
        spoken: List<String>,
    ): Int {
        val h = normalize(heard)
        val said = spoken.joinToString("") { normalize(it) }
        var end = -1
        for (word in WORDS) {
            var at = h.indexOf(word)
            while (at >= 0) {
                val stop = at + word.length
                if (!fromSpeaker(h, at, stop, said)) end = maxOf(end, stop)
                at = h.indexOf(word, at + 1)
            }
        }
        return end
    }

    /** 这一处口令是不是喇叭念的：词在原文里，且连同前一个字或后一个字也在原文里。 */
    private fun fromSpeaker(
        h: String,
        start: Int,
        end: Int,
        said: String,
    ): Boolean {
        if (!said.contains(h.substring(start, end))) return false
        val withPrev = if (start > 0) h.substring(start - 1, end) else null
        val withNext = if (end < h.length) h.substring(start, end + 1) else null
        return (withPrev != null && said.contains(withPrev)) || (withNext != null && said.contains(withNext))
    }

    /** 只数字母和数字：识别结果在累加过程中会改标点，字母数字不会多出来。 */
    fun countChars(text: String): Int = text.count { it.isLetterOrDigit() }

    private fun normalize(text: String): String = buildString { text.forEach { if (it.isLetterOrDigit()) append(it.lowercaseChar()) } }
}

/**
 * 一句识别结果里哪些字归用户。搜狗的结果是从这一句开头累加的：朗读期间这一句里的字都不要（[skip] 整句的字数），
 * 用户喊停后只要口令之后的（[skip] 到口令末尾）。之后显示和发出时切掉这么多字（[apply]）；出了整句从头再记。
 *
 * 回调都来自识别桥的同一条线程，依次执行。
 */
internal class VoiceReadingCut {
    @Volatile
    private var cut = 0

    /** 这一句开头的 [chars] 个字（只数字母数字）不是用户的要求。 */
    fun skip(chars: Int) {
        cut = chars
    }

    /** 切掉这一句开头不归用户的字。 */
    fun apply(text: String): String {
        val n = cut
        if (n <= 0) return text
        var seen = 0
        var i = 0
        while (i < text.length && seen < n) {
            if (text[i].isLetterOrDigit()) seen++
            i++
        }
        return text.substring(i).trimStart { !it.isLetterOrDigit() }
    }

    /** 出了整句：下一句从头再记。 */
    fun sentenceEnded() {
        cut = 0
    }
}
