package com.github.izerui.imux.shell

/**
 * 拼出一次问完所有二进制的脚本。
 *
 * 每个二进制起一个登录 shell 是不可接受的：`zsh -l -i` 要读 profile 与 rc，
 * 单次开销可观，本表有近二十个二进制。一次调用、按行返回。
 *
 * 输出格式 `名称<TAB>路径`：`command -v` 找不到时输出空串，于是制表符后为空，
 * 与「找到了」在结构上仍然可区分——不能靠「有没有这一行」判断，因为登录 shell
 * 会往 stdout 混入 profile 的欢迎语。
 */
internal fun buildProbeScript(binaries: List<String>): String =
    binaries.joinToString("; ") { binary ->
        val quoted = singleQuote(binary)
        "printf '%s\\t%s\\n' $quoted \"\$(command -v $quoted 2>/dev/null)\""
    }

/** 解析 [buildProbeScript] 的输出。不含制表符的行是 shell 噪音，丢弃。 */
internal fun parseProbeOutput(output: String): Map<String, String?> =
    output
        .lineSequence()
        .mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab < 0) return@mapNotNull null
            val name = line.substring(0, tab).trim()
            if (name.isEmpty()) return@mapNotNull null
            name to line.substring(tab + 1).trim().takeIf(String::isNotEmpty)
        }.toMap()
