package com.github.izerui.imux.code

import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** 一次请求的路径视角；普通请求继续使用工程相对路径。 */
internal data class PathView(val worktreeRoot: String?, val mainRoot: String?) {
    fun present(absoluteMainPath: String, projectRelative: String): String {
        val target = worktreeRoot ?: return projectRelative
        val root = mainRoot?.let(::normalizeAbsolutePath) ?: return absoluteMainPath
        val path = normalizeAbsolutePath(absoluteMainPath) ?: return absoluteMainPath
        val relative = relativeWithin(path, root) ?: return absoluteMainPath
        return joinPath(normalizeAbsolutePath(target) ?: return absoluteMainPath, relative)
    }

    val mapped: Boolean get() = worktreeRoot != null

    companion object {
        val DIRECT = PathView(null, null)
    }
}

internal data class MappedPath(val mainPath: String, val view: PathView)

internal class WorktreePaths(
    private val projectBase: String,
    private val readGitFile: (String) -> String?,
) {
    /** 只认指向本仓库管理目录的 worktree；不启动 Git，也不依赖宿主系统的路径方言。 */
    fun map(absolutePath: String): MappedPath? {
        val path = normalizeAbsolutePath(absolutePath) ?: return null
        val base = normalizeAbsolutePath(projectBase) ?: return null
        var directory = path
        while (true) {
            val content = readGitFile(directory)
            if (content != null) {
                val line = content.trim()
                if (!line.startsWith("gitdir:")) return null
                val gitdir = line.removePrefix("gitdir:").trim()
                if (gitdir.isEmpty() || '\n' in gitdir || '\r' in gitdir) return null
                val resolved = normalizeAbsolutePath(gitdir)
                    ?: normalizeAbsolutePath(joinPath(directory, gitdir)) ?: return null
                val match = Regex("^(.*/)?\\.git/worktrees/[^/]+$").matchEntire(resolved) ?: return null
                val mainRoot = normalizeAbsolutePath(match.groupValues[1]) ?: return null
                if (relativeWithin(base, mainRoot) == null) return null
                // IDE 打开的工程本身就在这个 worktree 里：文件已是工程自己的，换到主目录反而落到工程外。
                if (relativeWithin(base, directory) != null) return null
                val relative = relativeWithin(path, directory) ?: return null
                return MappedPath(joinPath(mainRoot, relative), PathView(directory, mainRoot))
            }
            val parent = normalizeAbsolutePath(joinPath(directory, "..")) ?: return null
            if (parent == directory) return null
            directory = parent
        }
    }
}

/**
 * 智能体给的查询路径落在本仓库某个 worktree 里时，换成主目录的对应路径；不落在里面（含相对路径）返回 null。
 * `imux_code` 的查询与会话侧的设计识别共用这一处，换算规则只有一份。只读 `.git` 文件，不在读锁里调用也无妨。
 */
internal fun mapQueryPath(project: Project, path: String): MappedPath? {
    val base = project.basePath ?: return null
    val absolute = resolveQueryPath(project, path) ?: return null
    return WorktreePaths(base, ::readGitFileFromDisk).map(absolute)
}

/** 读取失败按没有可用映射处理，不让辅助识别阻断代码查询。 */
internal fun readGitFileFromDisk(directory: String): String? = try {
    val file = Path.of(directory).resolve(".git")
    if (Files.isRegularFile(file)) Files.readString(file) else null
} catch (_: IOException) {
    null
} catch (_: InvalidPathException) {
    null
} catch (_: SecurityException) {
    null
}

/** 词法规范化让 Windows 路径在 macOS/Linux 测试中也保持同样语义；只折叠盘符大小写。 */
private fun normalizeAbsolutePath(raw: String): String? {
    val path = raw.replace('\\', '/')
    val root: String
    val rest: String
    when {
        path.length >= 3 && path[0] in 'a'..'z' ||
            path.length >= 3 && path[0] in 'A'..'Z' -> {
            if (path[1] != ':' || path[2] != '/') return null
            root = "${path[0].uppercaseChar()}:/"
            rest = path.substring(3)
        }
        path.startsWith("//") -> {
            val parts = path.drop(2).split('/').filter { it.isNotEmpty() }
            if (parts.size < 2) return null
            root = "//${parts[0]}/${parts[1]}/"
            rest = parts.drop(2).joinToString("/")
        }
        path.startsWith('/') -> {
            root = "/"
            rest = path.drop(1)
        }
        else -> return null
    }
    val segments = mutableListOf<String>()
    for (segment in rest.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments.add(segment)
        }
    }
    return root + segments.joinToString("/")
}

private fun relativeWithin(path: String, root: String): String? = when {
    path == root -> ""
    path.startsWith(root.trimEnd('/') + "/") -> path.substring(root.trimEnd('/').length + 1)
    else -> null
}

private fun joinPath(root: String, relative: String): String =
    if (relative.isEmpty()) root else root.trimEnd('/') + "/" + relative
