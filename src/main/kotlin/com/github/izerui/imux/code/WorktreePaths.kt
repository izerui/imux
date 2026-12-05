package com.github.izerui.imux.code

import com.intellij.openapi.project.Project
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * 一次请求的路径视角；普通请求继续使用工程相对路径。
 * [readGitFile] 用来认出主目录里嵌着的其它 worktree（如 `<主目录>/.claude/worktrees/<名>`）：
 * 它们的文件本来就是各自副本里的真实路径，不能再拼到这次请求的副本下面。
 */
internal data class PathView(
    val worktreeRoot: String?,
    val mainRoot: String?,
    private val readGitFile: (String) -> String? = NO_GIT_FILES,
) {
    /** 按目录记下「是否落在本仓库某个 worktree 里」；一次请求里同一目录的文件很多，不重复读盘。 */
    private val linkedDirectories = HashMap<String, Boolean>()

    fun present(absoluteMainPath: String, projectRelative: String): String {
        val target = worktreeRoot ?: return projectRelative
        val root = mainRoot?.let(::normalizeAbsolutePath) ?: return absoluteMainPath
        val path = normalizeAbsolutePath(absoluteMainPath) ?: return absoluteMainPath
        val relative = relativeWithin(path, root) ?: return absoluteMainPath
        val targetRoot = normalizeAbsolutePath(target) ?: return absoluteMainPath
        // 已经在这次请求的副本里，或在主目录里嵌着的另一个副本里：原样给出，不再拼接。
        if (relativeWithin(path, targetRoot) != null || insideLinkedCheckout(path, root)) return absoluteMainPath
        return joinPath(targetRoot, relative)
    }

    private fun insideLinkedCheckout(path: String, root: String): Boolean {
        var directory = normalizeAbsolutePath(joinPath(path, "..")) ?: return false
        val visited = mutableListOf<String>()
        val linked: Boolean
        while (true) {
            // 只检查主目录内的嵌套副本，不读取主目录的父级。
            if (relativeWithin(directory, root) == null || directory == root) {
                linked = false
                break
            }
            linkedDirectories[directory]?.let { cached ->
                visited.forEach { linkedDirectories[it] = cached }
                return cached
            }
            visited.add(directory)
            val content = readGitFile(directory)
            if (content != null) {
                linked = WorktreePaths(root) { content }.map(directory) != null
                break
            }
            directory = normalizeAbsolutePath(joinPath(directory, "..")) ?: return false
        }
        visited.forEach { linkedDirectories[it] = linked }
        return linked
    }

    val mapped: Boolean get() = worktreeRoot != null

    companion object {
        val DIRECT = PathView(null, null)
    }
}

private val NO_GIT_FILES: (String) -> String? = { null }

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
                return MappedPath(joinPath(mainRoot, relative), PathView(directory, mainRoot, readGitFile))
            }
            val parent = normalizeAbsolutePath(joinPath(directory, "..")) ?: return null
            if (parent == directory) return null
            directory = parent
        }
    }
}

/**
 * 智能体给的查询路径落在本仓库某个 worktree 里时，换成主目录的对应路径；相对路径先按查询规则解析为绝对路径，不落在里面则返回 null。
 * `imux_code` 的查询与会话侧的设计识别共用这一处，换算规则只有一份。只读 `.git` 文件，不在读锁里调用也无妨。
 */
internal fun mapQueryPath(project: Project, path: String): MappedPath? {
    val base = project.basePath ?: return null
    val absolute = resolveQueryPath(project, path) ?: return null
    return WorktreePaths(base, ::readGitFileFromDisk).map(absolute)
}

/**
 * 普通文件返回内容；目录返回空串，表示已到仓库根、应停止向上查找；不存在或读取失败返回 null。
 * 空串与无效文件一样不会产生映射，保留可注入的读取接口，也不让辅助识别阻断代码查询。
 */
internal fun readGitFileFromDisk(directory: String): String? = try {
    val file = Path.of(directory).resolve(".git")
    when {
        Files.isDirectory(file) -> ""
        Files.isRegularFile(file) -> Files.readString(file)
        else -> null
    }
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
