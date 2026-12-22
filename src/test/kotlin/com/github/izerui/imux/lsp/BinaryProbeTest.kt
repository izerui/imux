package com.github.izerui.imux.lsp

import com.github.izerui.imux.shell.ShellDialect
import com.github.izerui.imux.shell.buildProbeScript
import com.github.izerui.imux.shell.parseProbeOutput
import com.github.izerui.imux.shell.probeScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BinaryProbeTest {

    private val source: String by lazy {
        File("src/main/kotlin/com/github/izerui/imux/lsp/BinaryProbe.kt").readText()
    }

    @Test
    fun `脚本对每个二进制输出一行 名称 制表符 路径`() {
        val script = buildProbeScript(listOf("gopls", "jdtls"))

        assertTrue("必须逐个查询", script.contains("'gopls'") && script.contains("'jdtls'"))
        assertTrue("必须用 command -v 而不是 which（后者在部分 shell 里不是内建）", script.contains("command -v"))
        assertTrue("失败时不能让整条脚本中断", script.contains("2>/dev/null"))
    }

    /** 二进制名来自本仓库的静态表，但拼进 shell 的东西一律当作不可信。 */
    @Test
    fun `二进制名被单引号包裹`() {
        assertTrue(buildProbeScript(listOf("a'b")).contains("""'a'\''b'"""))
    }

    @Test
    fun `解析输出得到路径映射`() {
        val output = "gopls\t/Users/demo/go/bin/gopls\njdtls\t/opt/homebrew/bin/jdtls\n"

        assertEquals(
            mapOf("gopls" to "/Users/demo/go/bin/gopls", "jdtls" to "/opt/homebrew/bin/jdtls"),
            parseProbeOutput(output),
        )
    }

    /** 未安装时 command -v 无输出，制表符后为空——这一条必须解析成 null 而不是空串。 */
    @Test
    fun `路径为空表示未安装`() {
        val parsed = parseProbeOutput("gopls\t\njdtls\t/opt/homebrew/bin/jdtls\n")

        assertTrue("键必须在", "gopls" in parsed)
        assertNull(parsed["gopls"])
        assertEquals("/opt/homebrew/bin/jdtls", parsed["jdtls"])
    }

    /** 登录 shell 会打印 profile 里的欢迎语、版本提示等噪音，不能让它污染结果。 */
    @Test
    fun `忽略不含制表符的噪音行`() {
        val output = "Welcome to zsh!\n\ngopls\t/usr/local/bin/gopls\nnvm: v22\n"

        assertEquals(mapOf("gopls" to "/usr/local/bin/gopls"), parseProbeOutput(output))
    }

    @Test
    fun `空输入得到空映射`() {
        assertEquals(emptyMap<String, String?>(), parseProbeOutput(""))
    }

    /**
     * stderr 留独立管道会死锁，而且是**超时兜底也救不了**的那种死锁。
     *
     * 这里全程没人读 stderr。nvm / rbenv / conda init 之类的 rc 往 stderr 写超过管道缓冲
     * （约 64KB）时，子进程阻塞在写 stderr → 永远不关 stdout → `readText()` 永久阻塞 →
     * 下面那行 `waitFor(timeout)` 根本执行不到。复现它需要一份会刷屏的真实 rc，
     * 单测里造不出来，所以只能靠源码断言守。
     *
     * `redirectErrorStream(true)` 同样能解死锁，但会把 profile 噪音混进 stdout：
     * parseProbeOutput 靠制表符筛行，任何含制表符的告警都会被当成一条「名称→路径」。
     * 因此两种写法都要挡。
     */
    @Test
    fun `stderr 必须丢弃而不是留管道或并进 stdout`() {
        // 只看 locate 的函数体：类 KDoc 里为了解释「为什么不能这么写」正引用着
        // redirectErrorStream 的两种写法，扫全文会把说明当成缺陷。
        val body = source.substringAfter("override fun locate")

        assertTrue(
            "stderr 无人读取，必须 DISCARD，否则子进程写满管道缓冲就死锁，超时形同虚设",
            body.contains("redirectError(ProcessBuilder.Redirect.DISCARD)"),
        )
        assertFalse(
            "留独立管道正是死锁本身",
            body.contains("redirectErrorStream(false)"),
        )
        assertFalse(
            "并进 stdout 虽不死锁，但 profile 噪音会污染探测结果",
            body.contains("redirectErrorStream(true)"),
        )
        assertFalse(
            "留独立管道正是死锁本身，Redirect.PIPE 是它的逐字等价物",
            body.contains("Redirect.PIPE"),
        )
    }

    /**
     * 超时是这一页最可能发生的失败，UI 上只表现为一屏「无法确定」，
     * 而 settings.lsp.failed 的译文正让用户「详情见 IDE 日志」——不记就是让人翻空日志。
     *
     * 断言钉的是 `LOG.warn` 与 `return emptyMap()` 的**先后顺序**：只断言文件里有
     * LOG.warn 的话，catch 分支那句现成的就能让它变绿，超时分支静默照旧。
     */
    @Test
    fun `探测超时必须留下日志`() {
        val timeoutBranch = source.substringAfter("destroyForcibly()").substringBefore("parseProbeOutput")

        assertTrue(
            "超时分支必须记 warn，否则用户按提示去翻 idea.log 只会翻到空",
            timeoutBranch.contains("LOG.warn"),
        )
        assertTrue(
            "日志要落在返回空映射之前",
            timeoutBranch.indexOf("LOG.warn") < timeoutBranch.indexOf("return emptyMap()"),
        )
    }

    /**
     * 两种方言的脚本**真的**输出同一种分隔符，而且解析器认得它。
     *
     * 上一版这条用例名字承诺「两方言的探测输出走同一个解析器」，方法体却只把一条
     * 手写字符串喂给 `parseProbeOutput`——`probeScript` 一次都没被调用。于是把
     * `ShellDialect.kt` 里的 `[char]9` 改成 `[char]58`（冒号）照样全绿，
     * 而 Windows 上 `parseProbeOutput` 靠制表符筛行，18 门语言的结果整片被丢掉、
     * 全落 UNKNOWN，**且没有任何报错**——症状与「这个功能没做」一模一样。
     *
     * 现在两个方言各调一次 `probeScript`，把 PowerShell 脚本**真的会输出**的那个字符
     * 抽出来拼成一行，再喂给上游共用的解析器。
     */
    @Test
    fun `两个方言的探测脚本产出同一个分隔符且解析器认得它`() {
        val binaries = listOf("gopls", "jdtls")
        val posix = probeScript(ShellDialect.POSIX, binaries)
        val pwsh = probeScript(ShellDialect.POWERSHELL, binaries)

        assertTrue(
            "POSIX 侧靠 printf 的格式串输出制表符，改掉它 macOS 上当场全落 UNKNOWN：$posix",
            posix.contains("""%s\t%s\n"""),
        )

        val emitted =
            Regex("""\[char\](\d+)""").find(pwsh)
                ?: throw AssertionError(
                    "PowerShell 脚本必须用 [char]N 拼分隔符（字符串插值要用双引号，" +
                        "而 Java 在 Windows 上给含空格的参数裹引号时内层引号可能被 " +
                        "CommandLineToArgvW 吃掉）：$pwsh",
                )
        val separator = emitted.groupValues[1].toInt().toChar()

        assertEquals(
            "两个方言的分隔符必须是同一个字符；PowerShell 侧实际输出的是 U+" +
                separator.code.toString(16).padStart(4, '0'),
            '\t',
            separator,
        )
        // 用脚本真的会输出的那个字符拼一行，喂给上游共用的解析器
        assertEquals(
            "PowerShell 脚本输出的分隔符必须能被 parseProbeOutput 认出来，" +
                "否则 Windows 上 18 门语言全落 UNKNOWN 而没有任何报错",
            mapOf("gopls" to "/usr/local/bin/gopls", "jdtls" to null),
            parseProbeOutput("gopls$separator/usr/local/bin/gopls\njdtls$separator\n"),
        )
    }

    @Test
    fun `探测脚本仍然一次问完所有二进制`() {
        // 每个二进制起一个登录 shell 不可接受：本表近二十个二进制，
        // 而 zsh -l -i 要读 profile 与 rc
        val posix = probeScript(ShellDialect.POSIX, listOf("a", "b", "c"))
        assertEquals(2, posix.count { it == ';' })
        val pwsh = probeScript(ShellDialect.POWERSHELL, listOf("a", "b", "c"))
        assertTrue("PowerShell 版应把三个名字放进同一个数组", pwsh.contains("@('a','b','c')"))
    }

    /**
     * locate() 起的是真进程，普通单测碰不到它；变异验证证实把 `probeScript(dialect, …)`
     * 改回 `buildProbeScript(…)` 不会让任何用例红。这条源码断言是唯一的守卫。
     */
    @Test
    fun `探测必须走方言分发而不是直接调 buildProbeScript`() {
        val body = source.substringAfter("override fun locate")
        assertTrue(
            "locate 必须调用 probeScript(dialect, …) 以支持 PowerShell",
            body.contains("probeScript("),
        )
        assertTrue(
            "参数也必须按 shell 取（经 shellCommandLine），否则 PowerShell 收到 -l -i -c 直接报错",
            body.contains("shellCommandLine(shell,"),
        )
        assertTrue(
            "方言必须由 shell 名判定",
            body.contains("dialectOf(shell)"),
        )
    }

}
