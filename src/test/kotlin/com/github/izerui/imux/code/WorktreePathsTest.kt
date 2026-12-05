package com.github.izerui.imux.code

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorktreePathsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun paths(base: String = "/r", vararg files: Pair<String, String>): WorktreePaths {
        val contents = files.toMap()
        return WorktreePaths(base) { contents[it] }
    }

    @Test fun `建在工程目录里的 worktree 换算到主目录`() {
        val result = paths("/r", "/r/.claude/worktrees/a" to "gitdir: /r/.git/worktrees/a")
            .map("/r/.claude/worktrees/a/src/F.kt")!!
        assertEquals("/r/src/F.kt", result.mainPath)
        assertEquals("/r/.claude/worktrees/a", result.view.worktreeRoot)
        assertTrue(result.view.mapped)
    }

    @Test fun `建在用户目录下的 worktree 换算到主目录`() {
        assertEquals("/r/src/F.kt", paths("/r", "/home/u/.codex/worktrees/1/imux" to
            "gitdir: /r/.git/worktrees/imux").map("/home/u/.codex/worktrees/1/imux/src/F.kt")?.mainPath)
    }

    @Test fun `Windows 路径与盘符大小写都能换算`() {
        val result = paths("C:/r", "C:/w/a" to "gitdir: c:\\r\\.git\\worktrees\\a")
            .map("C:\\w\\a\\src\\F.kt")!!
        assertEquals("C:/r/src/F.kt", result.mainPath)
        assertEquals("C:/w/a/src/F.kt", result.view.present("c:\\r\\src\\F.kt", "src/F.kt"))
    }

    @Test fun `工程在仓库子目录时按仓库根换算`() {
        assertEquals("/r/sub/F.kt", paths("/r/sub", "/w/a" to "gitdir: /r/.git/worktrees/a")
            .map("/w/a/sub/F.kt")?.mainPath)
    }

    @Test fun `其他仓库的 worktree 不换算`() {
        assertNull(paths("/r", "/w/a" to "gitdir: /other/.git/worktrees/a").map("/w/a/F.kt"))
    }

    @Test fun `主仓库目录不当作 worktree`() {
        assertNull(paths().map("/r/src/F.kt"))
    }

    @Test fun `gitdir 相对路径按 worktree 根解析`() {
        assertEquals("/r/src/F.kt", paths("/r", "/r/wt/a" to "gitdir: ../../.git/worktrees/a\n")
            .map("/r/wt/a/src/F.kt")?.mainPath)
    }

    @Test fun `present 在普通请求原样返回工程相对路径`() {
        assertEquals("src/F.kt", PathView.DIRECT.present("/r/src/F.kt", "src/F.kt"))
        assertFalse(PathView.DIRECT.mapped)
    }

    @Test fun `present 把主目录路径换回 worktree 而目录外路径原样`() {
        val view = PathView("/w/a", "/r")
        assertEquals("/w/a/src/F.kt", view.present("/r/src/F.kt", "src/F.kt"))
        assertEquals("/lib/x.jar!/A.class", view.present("/lib/x.jar!/A.class", "A.class"))
        assertEquals("/r2/F.kt", view.present("/r2/F.kt", "F.kt"))
        assertEquals("/w/a", view.present("/r", "."))
    }

    @Test fun `仓库目录前缀相似不能冒充工程所属仓库`() {
        assertNull(paths("/repo2/sub", "/w/a" to "gitdir: /repo/.git/worktrees/a").map("/w/a/F.kt"))
    }

    @Test fun `相对查询不读取磁盘`() {
        assertNull(WorktreePaths("/r") { error("不应读取") }.map("src/F.kt"))
    }

    @Test fun `不合法的 gitdir 不换算`() {
        for (content in listOf("", "other: /r/.git/worktrees/a", "gitdir: /r/.git/modules/a",
            "gitdir: /r/.git/worktrees", "gitdir: /r/.git/worktrees/a/extra")) {
            assertNull(content, paths("/r", "/w/a" to content).map("/w/a/F.kt"))
        }
    }

    @Test fun `点段与尾部斜杠规范化后换算`() {
        assertEquals("/r/src/F.kt", paths("/r/sub/../", "/w/a" to "gitdir: /r/./.git/worktrees/a")
            .map("/w/a/src/../src/F.kt")?.mainPath)
    }

    @Test fun `仓库根位于文件系统根时可换算`() {
        assertEquals("/src/F.kt", paths("/sub", "/w/a" to "gitdir: /.git/worktrees/a")
            .map("/w/a/src/F.kt")?.mainPath)
    }

    @Test fun `网络共享路径按共享根停止向上查找`() {
        assertEquals("//server/share/repo/src/F.kt", paths("//server/share/repo",
            "//server/share/linked" to "gitdir: ../repo/.git/worktrees/a")
            .map("\\\\server\\share\\linked\\src\\F.kt")?.mainPath)
        val visited = mutableListOf<String>()
        assertNull(WorktreePaths("//server/share/repo") { visited.add(it); null }
            .map("//server/share/unknown/F.kt"))
        assertEquals(listOf("//server/share/unknown/F.kt", "//server/share/unknown", "//server/share/"), visited)
    }

    @Test fun `Windows 目录名不随盘符忽略大小写`() {
        assertNull(paths("C:/Repo", "C:/w/a" to "gitdir: c:/repo/.git/worktrees/a")
            .map("C:/w/a/F.kt"))
    }

    @Test fun `查询根目录直接对应主仓库根`() {
        assertEquals("/r", paths("/r", "/w/a" to "gitdir: /r/.git/worktrees/a").map("/w/a")?.mainPath)
    }

    @Test fun `磁盘读取区分 git 文件目录与缺失`() {
        val fileRoot = temporary.newFolder("linked")
        fileRoot.resolve(".git").writeText("gitdir: /r/.git/worktrees/a\n")
        assertEquals("gitdir: /r/.git/worktrees/a\n", readGitFileFromDisk(fileRoot.path))
        val directoryRoot = temporary.newFolder("main")
        directoryRoot.resolve(".git").mkdir()
        assertEquals("", readGitFileFromDisk(directoryRoot.path))
        assertNull(readGitFileFromDisk(temporary.newFolder("missing").path))
        assertNull(readGitFileFromDisk("\u0000"))
    }

    @Test fun `IDE 打开的工程就在这个副本里时不换算`() {
        val linked = "/r/.claude/worktrees/a" to "gitdir: /r/.git/worktrees/a"
        assertNull("工程根就是副本根", paths("/r/.claude/worktrees/a", linked).map("/r/.claude/worktrees/a/src/F.kt"))
        assertNull("工程根在副本的子目录", paths("/r/.claude/worktrees/a/sub", linked).map("/r/.claude/worktrees/a/sub/F.kt"))
    }

    @Test fun `present 遇到主目录里嵌着的副本时原样返回`() {
        val result = paths("/r",
            "/r/.claude/worktrees/a" to "gitdir: /r/.git/worktrees/a",
            "/r/.claude/worktrees/b" to "gitdir: /r/.git/worktrees/b",
        ).map("/r/.claude/worktrees/a/src/F.kt")!!
        assertEquals("本次请求的副本里的文件", "/r/.claude/worktrees/a/src/F.kt",
            result.view.present("/r/.claude/worktrees/a/src/F.kt", ".claude/worktrees/a/src/F.kt"))
        assertEquals("另一个副本里的文件", "/r/.claude/worktrees/b/src/G.kt",
            result.view.present("/r/.claude/worktrees/b/src/G.kt", ".claude/worktrees/b/src/G.kt"))
        assertEquals("主目录自己的文件照常换回副本", "/r/.claude/worktrees/a/src/H.kt",
            result.view.present("/r/src/H.kt", "src/H.kt"))
    }

    @Test fun `present 不把子模块当成另一个副本`() {
        val result = paths("/r",
            "/w/a" to "gitdir: /r/.git/worktrees/a",
            "/r/sub" to "gitdir: ../.git/modules/sub",
        ).map("/w/a/src/F.kt")!!
        assertEquals("/w/a/sub/F.kt", result.view.present("/r/sub/F.kt", "sub/F.kt"))
    }
    @Test fun `主仓库的 git 目录阻止查找越过仓库根`() {
        val root = temporary.newFolder("repo")
        root.resolve(".git").mkdir()
        val visited = mutableListOf<String>()
        assertNull(WorktreePaths(root.path) {
            visited.add(it)
            readGitFileFromDisk(it)
        }.map("${root.path}/src/F.kt"))
        assertEquals(listOf("${root.path}/src/F.kt", "${root.path}/src", root.path), visited)
    }

    @Test fun `present 检查嵌套副本止于主目录并缓存中间目录`() {
        val visited = mutableListOf<String>()
        val view = PathView("/w/a", "/r") { visited.add(it); null }
        assertEquals("/w/a/src/deep/F.kt", view.present("/r/src/deep/F.kt", "src/deep/F.kt"))
        assertEquals(listOf("/r/src/deep", "/r/src"), visited)
        visited.clear()
        assertEquals("/w/a/src/G.kt", view.present("/r/src/G.kt", "src/G.kt"))
        assertTrue("中间目录已缓存，不再读盘", visited.isEmpty())
        assertEquals("/w/a/F.kt", view.present("/r/F.kt", "F.kt"))
        assertTrue("主目录不向上探测", visited.isEmpty())
    }

}
