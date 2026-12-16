package com.github.izerui.imux.session

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

/** 初始只读这么多尾部字节。实测本机 80 个会话文件，最后一条时间戳距文件尾最远 29KB。 */
private const val DEFAULT_TAIL_BYTES = 64L * 1024

/** 翻倍重试的上限。超过它仍找不到，就认定这个文件里没有可用时间戳。 */
private const val MAX_TAIL_BYTES = 1024L * 1024

/**
 * 会话文件里最后一条带 timestamp 的记录的时刻，找不到返回 null。
 *
 * 为什么不能用文件 mtime：resume 时 CLI 会往尾部追加 `mode` 与 `permission-mode`
 * 两条记录，它们不带时间戳、不含任何对话，却把 mtime 推到当下——
 * 于是「打开又关掉」的会话会显示成「刚刚」。记录自身的时间戳没有这个问题。
 *
 * 为什么只读尾部而不整文件扫描：会话文件可达数 MB 且每 3 秒重扫一轮，
 * 而要找的东西几乎总在末尾（实测中位数距尾 762 字节）。窗口不够就翻倍重试，
 * 代价只在极少数文件上付出。
 */
internal fun lastTimestampOf(
    file: Path,
    initialTailBytes: Long = DEFAULT_TAIL_BYTES,
    maxTailBytes: Long = MAX_TAIL_BYTES,
    acceptLine: (String) -> Boolean = { true },
): Instant? = scanTail(file, initialTailBytes, maxTailBytes) { lines ->
    lines.asReversed().filter(acceptLine).firstNotNullOfOrNull(::timestampOf)
}

/**
 * 从文件尾部取若干完整行交给 [extract]，它返回 null 就把窗口翻倍重来。
 *
 * 会话文件可达数 MB 而要找的东西几乎总在末尾，整文件扫描的代价不值得付；
 * 但窗口多大才够又无法预先知道——codex 单条 function_call_output 就可能有几百 KB。
 * 翻倍重试把「常见情况读得少」和「极端情况仍能找到」两头都占上，
 * 代价只在极少数文件上付出。
 *
 * 到了文件头或触到 [maxTailBytes] 仍无结果，就认定这个文件里没有要找的东西。
 */
internal fun <T> scanTail(
    file: Path,
    initialTailBytes: Long = DEFAULT_TAIL_BYTES,
    maxTailBytes: Long = MAX_TAIL_BYTES,
    extract: (List<String>) -> T?,
): T? {
    val size = runCatching { java.nio.file.Files.size(file) }.getOrElse { return null }
    var window = initialTailBytes

    while (true) {
        val from = maxOf(0L, size - window)
        val text = runCatching { readFrom(file, from, size) }.getOrElse { return null }

        // 窗口不是从文件头切入时，第一行必然是半截，丢弃——
        // 残行里可能留着完整的 `"timestamp":"…"` 片段，用它就会张冠李戴
        val lines = text.split('\n').let { if (from > 0L) it.drop(1) else it }

        extract(lines)?.let { return it }

        if (from == 0L || window >= maxTailBytes) return null
        window *= 2
    }
}

/**
 * 取该行顶层的 timestamp 字段。
 *
 * 用 [JsonLineScanner] 而非搜子串：工具输出里常整段嵌着别的 JSON，那里的
 * `\"timestamp\"` 是被转义的，结构化匹配不会误认；解析不出合法时刻的也一并跳过。
 */
private fun timestampOf(line: String): Instant? =
    JsonLineScanner.stringValue(line, "timestamp")
        ?.let { runCatching { Instant.parse(it) }.getOrNull() }

private fun readFrom(file: Path, from: Long, size: Long): String {
    val length = (size - from).toInt()
    if (length <= 0) return ""

    val buffer = ByteBuffer.allocate(length)
    FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        channel.position(from)
        while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
    }
    buffer.flip()

    // 窗口起点可能切在一个多字节字符中间，遇到坏字节替换即可，不能让整次读取失败
    return StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
        .decode(buffer)
        .toString()
}

/**
 * 从 [from] 读到 [size]，把其中每个完整的行交给 [action]，返回读完的最后一个完整行之后的位置（半行留到下次；
 * 末尾没有换行但已是完整 JSON 的那一行也算完整，见函数末尾）。
 * [from] 落在一行中间时（上次读时这一行还没写完），往回退到这一行的开头，免得把它切成半截读漏了。
 * 会话文件可能很大，按块读、不整个装进内存；用于只读「新写进来的那一段」。
 */
internal fun forEachCompleteLine(file: Path, from: Long, size: Long, action: (String) -> Unit): Long {
    val start = lineStartAtOrBefore(file, from)
    var lineStart = start
    val line = java.io.ByteArrayOutputStream()
    FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        channel.position(start)
        val buffer = ByteBuffer.allocate(1 shl 20)
        var position = start
        while (position < size) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read <= 0) break
            val bytes = buffer.array()
            for (i in 0 until minOf(read.toLong(), size - position).toInt()) {
                val b = bytes[i]
                if (b == '\n'.code.toByte()) {
                    action(line.toString(Charsets.UTF_8))
                    line.reset()
                    lineStart = position + i + 1
                } else {
                    line.write(b.toInt())
                }
            }
            position += read
        }
    }
    // 最后一行没有换行、但已经是一条完整的 JSON 记录（写的人还没补换行，或者就停在这里了）：照样交出去，
    // 和读尾部时的认法一致，否则会话里唯一的那次请求恰好在这一行时，从头查也找不到。读到的位置推进到末尾；
    // 之后补上换行时，下次会退回这一行开头再读一遍，同一条记录由调用方按同一次请求去重。
    // 还没写完的半行解析不成完整的 JSON，照旧留到下次。
    if (line.size() > 0) {
        val text = line.toString(Charsets.UTF_8)
        if (runCatching { com.google.gson.JsonParser.parseString(text).isJsonObject }.getOrDefault(false)) {
            action(text)
            return size
        }
    }
    return lineStart
}

/** [position] 所在那一行的开头（往回找上一个换行）；[position] 本身就在行首时原样返回。 */
private fun lineStartAtOrBefore(file: Path, position: Long): Long {
    if (position <= 0) return 0
    FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        var end = position
        val chunk = 64L * 1024
        while (end > 0) {
            val begin = maxOf(0L, end - chunk)
            val buffer = ByteBuffer.allocate((end - begin).toInt())
            channel.position(begin)
            while (buffer.hasRemaining() && channel.read(buffer) > 0) Unit
            val bytes = buffer.array()
            for (i in bytes.indices.reversed()) {
                if (bytes[i] == '\n'.code.toByte()) return begin + i + 1
            }
            end = begin
        }
    }
    return 0
}
