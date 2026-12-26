package com.github.izerui.imux.project

import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeParseException

private val LOG = Logger.getInstance("#com.github.izerui.imux.project.ImuxDirectory")

/** `.imux/` 下按日期分目录存的东西（手机附件、会话之间传的长内容）保留几天。 */
const val IMUX_KEEP_DAYS = 7L

/**
 * 确保工程里的 `.imux/` 不进 Git：目录下放一个内容为 `*` 的 `.gitignore`。
 *
 * 不依赖 `.git` 在哪一层：IDE 只打开了大仓库里的一个子目录时，工程根下没有 `.git`，
 * 写 `.git/info/exclude` 防不住，外层仓库仍会看到 `.imux/` 下的文件。已有 `.gitignore` 时不动。
 * 这只是附带的保护：写不进去（权限、文件被锁）只记日志，不让调用方保存附件、写报告跟着失败。
 */
fun ensureImuxIgnored(projectRoot: Path) {
    val ignore = projectRoot.resolve(".imux").resolve(".gitignore")
    if (Files.exists(ignore)) return
    try {
        Files.createDirectories(ignore.parent)
        Files.writeString(ignore, "*\n")
    } catch (e: Exception) {
        LOG.warn("写入 .imux/.gitignore 失败：${e.javaClass.simpleName}")
    }
}

/** 删掉 [base] 下早于 [keepDays] 天前的日期目录（`2026-12-26` 这种），别的目录不动。尽力清理：失败只记日志，不影响调用方。 */
internal fun cleanupDatedDirectories(base: Path, today: LocalDate, keepDays: Long = IMUX_KEEP_DAYS) {
    val cutoff = today.minusDays(keepDays)
    try {
        Files.list(base).use { entries ->
            entries.filter(Files::isDirectory).forEach { dir ->
                val date = try { LocalDate.parse(dir.fileName.toString()) } catch (_: DateTimeParseException) { null }
                if (date != null && date.isBefore(cutoff)) {
                    Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                }
            }
        }
    } catch (e: Exception) {
        LOG.warn("清理 .imux 过期目录失败：${e.javaClass.simpleName}")
    }
}
