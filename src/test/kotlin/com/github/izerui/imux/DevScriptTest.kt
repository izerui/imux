package com.github.izerui.imux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DevScriptTest {
    @Test
    fun `非交互环境会明确拒绝运行`() {
        val process =
            ProcessBuilder("bash", "dev.sh")
                .redirectErrorStream(true)
                .start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()

        assertTrue(process.waitFor() != 0)
        assertTrue(output.contains("需要交互式终端"))
    }

    @Test
    fun `只保留方向键交互入口`() {
        val script = File("dev.sh").readText()

        assertTrue("应逐键读取用户输入", script.contains("read -rsn1"))
        assertTrue("应处理向上方向键", script.contains("""'[A'"""))
        assertTrue("应处理向下方向键", script.contains("""'[B'"""))
        assertTrue("菜单应提示方向键和回车操作", script.contains("↑/↓ 选择，Enter 执行"))
        assertFalse("不再接受命令行参数", script.contains("""action="${'$'}{1:-}""""))
        assertFalse("不再提供数字输入提示", script.contains("请输入编号"))
        assertFalse("不再提供数字快捷选择", script.contains("1|2|3"))
        assertFalse("macOS Bash 3.2 不支持小数 read timeout", script.contains("-t 0.1"))
    }

    @Test
    fun `测试不再作为独立菜单选项`() {
        val script = File("dev.sh").readText()

        assertFalse("不应提供独立测试菜单项", script.contains("\"运行测试\""))
        assertFalse("不应保留独立测试 action", script.contains("\"test\" \"package\""))
        assertFalse("不应保留独立测试分支", script.contains("\n  test)\n"))
        assertTrue("打包插件仍应先运行测试", script.contains("./gradlew test buildPlugin"))
        assertTrue(
            "重绘上移行数应随菜单项数计算，增删菜单项不会错行",
            script.contains("printf '\\033[%dA' \"${'$'}((${'$'}{#labels[@]} + 4))\""),
        )
        assertFalse("不应写死上移行数", script.contains("printf '\\033[7A'"))
    }

    @Test
    fun `跳过测试的打包只去掉测试，修改日志的生成与复核照常`() {
        val script = File("dev.sh").readText()
        val branch = script.substringAfter("  package|package-skip-tests)\n").substringBefore("\n    ;;")

        assertTrue("菜单应提供跳过测试的打包项", script.contains("\"打包插件（跳过测试）\""))
        assertTrue("菜单项应对应独立 action", script.contains("\"package\" \"package-skip-tests\""))
        assertTrue("默认打包仍先跑测试", branch.contains("gradle_tasks=(test buildPlugin)"))
        assertTrue("跳过测试时只执行 buildPlugin", branch.contains("gradle_tasks=(buildPlugin)"))
        assertTrue("跳过测试要明确提示", branch.contains("已跳过测试"))
        assertTrue("跳过测试仍生成修改日志", branch.contains("generate_change_notes"))
        assertTrue("跳过测试仍复核 ZIP 里的修改日志", branch.contains("verify_packaged_change_notes"))
    }

    @Test
    fun `修改日志输入包含发布后提交与工作区差异`() {
        val script = SourceCode("dev.sh").normalized

        assertTrue(
            "应从最近一次发布提交开始收集记录",
            script.contains("git log --format='%h %s%n%b' \"\$base..HEAD\""),
        )
        assertTrue(
            "ZIP 会包含未提交代码，日志上下文也必须包含它",
            script.contains("git diff --no-ext-diff --unified=2 \"\$base\" -- ."),
        )
    }

    @Test
    fun `修改日志上下文超过上限时会截断发送内容`() {
        val script = SourceCode("dev.sh").normalized

        assertTrue(
            "应提供可配置的修改日志上下文上限",
            script.contains("""CHANGE_NOTES_CONTEXT_MAX_BYTES:-120000"""),
        )
        assertTrue(
            "截断必须向模型明确说明后续差异已省略",
            script.contains("修改日志上下文过大，后续差异已截断"),
        )
        assertTrue(
            "配置错误不能静默发送不受限请求",
            script.contains("CHANGE_NOTES_CONTEXT_MAX_BYTES 必须是正整数"),
        )
    }

    @Test
    fun `修改日志按字节限长时保留完整的 UTF-8 字符`() {
        val repo = ReleaseRepo()
        try {
            val marker = "\n\n[... 修改日志上下文过大，后续差异已截断 ...]\n"
            val file = repo.dir.resolve("context.txt")
            val text = "Aé中𠮷"
            val prefixes = listOf("A", "A", "Aé", "Aé", "Aé", "Aé中", "Aé中", "Aé中", "Aé中", text)
            prefixes.forEachIndexed { index, prefix ->
                val limit = marker.toByteArray().size + index + 1
                file.writeText(text + "B".repeat(100))
                repo.dev("CHANGE_NOTES_CONTEXT_MAX_BYTES=$limit limit_change_notes_context context.txt")
                assertEquals(prefix + marker, file.readBytes().decodeToString(throwOnInvalidSequence = true))
            }
            file.writeText(text)
            repo.dev("CHANGE_NOTES_CONTEXT_MAX_BYTES=${text.toByteArray().size} limit_change_notes_context context.txt")
            assertEquals(text, file.readText())
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `Freehand 在临时目录读取变更并生成简短的打包日志`() {
        val repo = ReleaseRepo()
        try {
            repo.write("c.txt", "new-content")
            repo.dev(
                """
                root=${'$'}PWD
                freehand() {
                  printf '%s\n' "${'$'}*" "${'$'}PWD" > "${'$'}root/invocation"
                  cat > "${'$'}root/prompt"
                  echo '- 改进会话搜索。'
                }
                generate_change_notes
                """.trimIndent(),
            )
            val (args, cwd) = repo.dir.resolve("invocation").readLines()
            assertEquals("--effort low -p -", args)
            assertFalse(File(cwd).canonicalFile == repo.dir.canonicalFile)
            assertFalse(File(cwd).exists())
            val prompt = repo.dir.resolve("prompt").readText()
            assertTrue(prompt.contains("一条一句"))
            assertTrue(prompt.contains("+new-content"))
            assertEquals("- 改进会话搜索。", repo.dir.resolve("build/generated/change-notes.txt").readText().trim())
            assertTrue(repo.dir.resolve("build/generated/change-notes.html").readText().contains("<li>改进会话搜索。</li>"))
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `超过十条的更新日志完整保留在文本和打包用的 HTML 中`() {
        val repo = ReleaseRepo()
        try {
            val items = (1..12).map { "改进第 $it 项。" }
            val notes = items.joinToString("\n") { "- $it" }
            repo.dev("freehand() { cat >/dev/null; echo '$notes'; }; generate_change_notes")
            assertEquals(notes, repo.dir.resolve("build/generated/change-notes.txt").readText().trim())
            val html = repo.dir.resolve("build/generated/change-notes.html").readText()
            items.forEach { assertTrue(html.contains("<li>$it</li>")) }
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `Freehand 失败或日志格式不符时停止打包`() {
        val repo = ReleaseRepo()
        try {
            for (result in listOf("return 1", "echo 标题", "echo '- '", "echo '- 正常'; echo 标题")) {
                repo.dev("freehand() { cat >/dev/null; $result; }; if generate_change_notes; then exit 1; fi")
                assertFalse(repo.dir.resolve("build/generated/change-notes.html").exists())
            }
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `修改日志注入 Gradle 并从 ZIP 复核`() {
        val script = SourceCode("dev.sh").normalized
        val build = SourceCode("build.gradle.kts").normalized

        assertTrue(script.contains("-PchangeNotesFile=\$CHANGE_NOTES_FILE"))
        assertTrue(build.contains("providers.gradleProperty(\"changeNotesFile\")"))
        assertTrue(
            "必须检查最终 ZIP 而不只看生成文件",
            script.contains("unzip -p \"\$plugin_jar\" META-INF/plugin.xml"),
        )
        assertTrue(script.contains("xmllint --xpath 'string(/idea-plugin/change-notes)'"))
    }

    /**
     * 临时仓库：v1.0.0 → 功能 A → 升 1.0.1 → 功能 B → 只改依赖不改版本 → 功能 C → 升 1.0.2。
     * 返回各关键提交，供各情形断言 release_base 选中的起点。
     */
    private class ReleaseRepo {
        val dir: File = Files.createTempDirectory("imux-release-base").toFile()
        val commits = mutableMapOf<String, String>()

        init {
            git("init", "-q")
            writeBuild("1.0.0", "a")
            commit("v1.0.0")
            write("a.txt", "A")
            commit("feature-a")
            writeBuild("1.0.1", "a")
            commit("bump-1.0.1")
            write("b.txt", "B")
            commit("feature-b")
            writeBuild("1.0.1", "b")
            commit("deps-only")
            write("c.txt", "C")
            commit("feature-c")
            writeBuild("1.0.2", "b")
            commit("bump-1.0.2")
        }

        fun writeBuild(version: String, dep: String) =
            write("build.gradle.kts", "group = \"x\"\nversion = \"$version\"\n// dep $dep\n")

        fun write(name: String, text: String) = File(dir, name).writeText(text)

        fun commit(name: String) {
            git("add", "-A")
            git("commit", "-q", "-m", name)
            commits[name] = git("rev-parse", "HEAD")
        }

        fun git(vararg args: String): String {
            val process =
                ProcessBuilder(
                    listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + args,
                ).directory(dir).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0) { "git ${args.joinToString(" ")} 失败：$out" }
            return out
        }

        fun releaseBase(): String = dev("release_base 2>/dev/null")

        fun recordRelease(version: String) = dev("record_release_point $version")

        /** source dev.sh 后在临时仓库里执行一段函数调用。 */
        fun dev(call: String): String {
            val process =
                ProcessBuilder(
                    "bash",
                    "-c",
                    "source \"$1\"; cd \"$2\"; $call",
                    "bash",
                    File("dev.sh").absolutePath,
                    dir.absolutePath,
                ).redirectErrorStream(true).start()
            process.outputStream.close()
            val out = process.inputStream.bufferedReader().readText().trim()
            check(process.waitFor() == 0) { "$call 失败：$out" }
            return out
        }
    }

    @Test
    fun `上一版升版本号后补的提交随上一版打了包，就不再写进这一版`() {
        val repo = ReleaseRepo()
        try {
            // 1.0.1 的包是在补完 feature-b、deps-only、feature-c 之后才打的。
            repo.git("checkout", "-q", repo.commits.getValue("feature-c"))
            repo.recordRelease("1.0.1")
            repo.git("checkout", "-q", "-")
            assertEquals(repo.commits["feature-c"], repo.releaseBase())
            val log = repo.git("log", "--format=%s", "${repo.releaseBase()}..HEAD")
            assertEquals("bump-1.0.2", log)
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `同一版本重新打包时仍从上一版的打包位置算起，升版本号后补的提交都算进来`() {
        val repo = ReleaseRepo()
        try {
            repo.git("checkout", "-q", repo.commits.getValue("feature-c"))
            repo.recordRelease("1.0.1")
            repo.git("checkout", "-q", "-")
            repo.recordRelease("1.0.2")
            repo.write("d.txt", "D")
            repo.commit("feature-d")
            assertEquals(repo.commits["feature-c"], repo.releaseBase())
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `打包时未提交的改动之后再提交，不会出现在下一版的差异里`() {
        val repo = ReleaseRepo()
        try {
            repo.write("c.txt", "packaged-but-uncommitted")
            repo.recordRelease("1.0.2")
            assertEquals("工作区不应被打包记录改动", "packaged-but-uncommitted", File(repo.dir, "c.txt").readText())
            repo.commit("commit-packaged-change")
            repo.write("d.txt", "D")
            repo.writeBuild("1.0.3", "b")
            repo.commit("feature-d-and-bump")
            val diff = repo.git("diff", "--stat", repo.releaseBase(), "--", ".")
            assertFalse("已随 1.0.2 发出的改动不应再出现", diff.contains("c.txt"))
            assertTrue("1.0.2 之后的新改动应出现", diff.contains("d.txt"))
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `打包校验通过后才记下打包位置`() {
        val branch = SourceCode("dev.sh").normalized.substringAfter("package|package-skip-tests)")
        assertTrue(
            branch.indexOf("verify_packaged_change_notes") < branch.indexOf("record_release_point \"\$(plugin_version)\""),
        )
        assertTrue(branch.contains("record_release_point \"\$(plugin_version)\""))
    }

    @Test
    fun `改版本号是最后一个提交时从上一版的升版本提交算起，中途只改依赖不挪起点`() {
        val repo = ReleaseRepo()
        try {
            assertEquals(repo.commits["bump-1.0.1"], repo.releaseBase())
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `升版本号之后再补的提交也算进这一版`() {
        val repo = ReleaseRepo()
        try {
            repo.write("d.txt", "D")
            repo.commit("feature-d")
            assertEquals(repo.commits["bump-1.0.1"], repo.releaseBase())
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `升版本号之后的未提交改动也算进这一版`() {
        val repo = ReleaseRepo()
        try {
            repo.write("c.txt", "C2")
            assertEquals(repo.commits["bump-1.0.1"], repo.releaseBase())
        } finally {
            repo.dir.deleteRecursively()
        }
    }

    @Test
    fun `工作区里改了版本号还没提交时从上一版的升版本提交算起`() {
        val repo = ReleaseRepo()
        try {
            repo.write("d.txt", "D")
            repo.commit("feature-d")
            repo.writeBuild("1.0.3", "b")
            assertEquals(repo.commits["bump-1.0.2"], repo.releaseBase())
        } finally {
            repo.dir.deleteRecursively()
        }
    }
}
