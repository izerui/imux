package com.github.izerui.imux.shell

// shell 方言：参数形状、引号规则、探测脚本写法。
//
// 一行平台 API 都不碰，理由与 lsp/LspRemedyRun.kt 相同：本项目未引入平台
// test-framework，UI 与平台相关逻辑只能做源码文本断言，而文本断言总能被
// 「保留被钉住的字面量、在别处改语义」绕开。搬进纯函数之后，三个平台的分支
// 都能被普通 JUnit 4 真调用——把 quote 的 PowerShell 分支改成 POSIX 规则，
// ShellDialectTest 当场变红，而调用点那一侧只剩一个调用点。

/**
 * 受支持的 shell 方言。
 *
 * **没有 CMD。** cmd 的引号与转义规则（`^` 转义、`%` 会被二次展开、引号内规则随
 * 上下文变化）写对的难度远高于收益，而写错的后果是把用户的初始 prompt 拼成一条
 * 别的命令。IntelliJ 在 Windows 上依次探测 `pwsh` &#8594; `powershell` &#8594; `cmd`，
 * PowerShell 是绝大多数机器上的实际默认值；解析到 cmd 时由 [resolveShell] 换成
 * `powershell.exe`，不会走到这里。
 */
internal enum class ShellDialect { POSIX, POWERSHELL }

/**
 * 按 shell 可执行文件名判方言，**不按操作系统判**。
 *
 * Windows 上 Git Bash 很常见，它是 POSIX；按 `SystemInfo.isWindows` 判会给
 * Git Bash 用户用 PowerShell 的引号规则，当场拼错命令行。
 *
 * 认不出来的名字一律当 POSIX：这是 macOS/Linux 上唯一正确的答案，而 Windows 上
 * 走到这里的只可能是用户配了个我们没见过的 shell——那时按 POSIX 处理至少与
 * 改动前一致，不会更坏。
 */
internal fun dialectOf(shellPath: String): ShellDialect {
    val name =
        shellPath
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase()
            .removeSuffix(".exe")
    return if (name == "pwsh" || name == "powershell") ShellDialect.POWERSHELL else ShellDialect.POSIX
}

/**
 * 交给 shell 执行一条命令所需的参数。
 *
 * **POSIX 的 `-l -i` 缺一不可**，这个坑项目里踩过两次：
 * - `-l` 读 profile。从 Dock/Finder 启动的 IDE 只有系统默认 PATH
 *   （`/usr/bin:/bin:/usr/sbin:/sbin`），而 CLI 与 `brew`、`go`、`npm` 都不在里面
 * - `-i` 读 rc，配成 **alias** 的工具才存在（本机的 `claude` 就是个 alias，
 *   还带着参数，丢了它行为就变）
 *
 * **PowerShell 反而要 `-NoProfile`。** 上面那套存在的唯一理由是 macOS/Linux 的
 * GUI 程序拿不到用户 shell 的 PATH；Windows 的 PATH 在环境变量块里，IDE 直接继承，
 * 不需要读 profile，而读 profile 会引入几百毫秒到数秒的启动延迟与用户 profile
 * 报错的风险。**这不是漏了，是有意的。**
 *
 * 已知取舍：Windows 上把 CLI 配成 PowerShell 函数或别名的用户拿不到它。触发面窄——
 * Windows 上 npm 装的 CLI 是 PATH 里的 `.cmd` shim，不是别名。
 *
 * **`-ExecutionPolicy Bypass` 不是可选的**：Windows **客户端** SKU 上所有作用域都是
 * `Undefined` 时，有效执行策略是 `Restricted`——「Prevents running of all script files」。
 * 命令行上的 `-ExecutionPolicy` 是 **Process 作用域**，只活在
 * `$Env:PSExecutionPolicyPreference` 里，进程一结束就没了，**不写任何配置文件**，
 * 完全在「别改 cli 的配置文件本身」这条约束内。它盖不过组策略
 * （`MachinePolicy` / `UserPolicy` 优先级更高），被 GPO 锁死的机器上仍然跑不起来。
 * 具体到这一层，它为什么必需：
 *
 * PowerShell 解析外部命令时 `.ps1` 优先于 `.cmd`，而 npm 全局安装用 `cmd-shim`
 * **同时铺** `name`、`name.cmd`、`name.ps1` 三份（npm 自带的 `npm.ps1` / `npx.ps1`
 * 就是这么来的）。`claude` 与 `codex` 在 Windows 上正是 npm 装的，
 * `npm install -g pyright`、`gem install ruby-lsp` 这类启用命令同理。少了它，
 * 干净的 Windows 上得到的是那条人尽皆知的
 * `xxx.ps1 cannot be loaded because running scripts is disabled on this system`
 * ——**「Windows 上会话能起」这条设计承诺当场不成立**，而 LSP 页的每一个「启用」
 * 按钮点下去也都是同一句红字。
 *
 * 探测那一路不受影响：`-Command` 收的是内联脚本，不是脚本**文件**，不受执行策略管辖。
 *
 * **边界**：它盖不过组策略（`MachinePolicy` / `UserPolicy` 的优先级高于 Process）。
 * 企业环境里被 GPO 锁死的机器上仍然跑不起来，那属于「认不出就跳过」。
 */
internal fun shellArgs(dialect: ShellDialect): List<String> =
    when (dialect) {
        ShellDialect.POSIX -> listOf("-l", "-i", "-c")
        ShellDialect.POWERSHELL -> listOf("-NoLogo", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command")
    }

/**
 * 经用户的 [shell] 执行 [script] 的完整命令行：shell + [shellArgs] + 脚本。凡是经用户 shell 跑命令的地方都走这里。
 *
 * **fish 不是 POSIX shell，但它的环境只有它自己读得出来。** 方言只分 POSIX 与 PowerShell，fish 按 POSIX 拼脚本；
 * 而 fish 不认 `if …; then … fi`、`a=$(…)`、`set -- …` 这些写法，整段脚本解析失败、一条都不执行（实测 fish 4.6）。
 * 所以 fish 只负责登录（`-l -i` 读用户配置，PATH 与 IDE 从 Dock 启动时不同，理由见 [shellArgs]），
 * 再把脚本原样交给 `/bin/sh` 执行：脚本作为 fish 的第一个位置参数（`$argv[1]`）传入，不经 fish 解析，引号与空格原样保留。
 * `exec` 让 sh 顶替 fish 进程，进程号不变，按进程找 CLI 的逻辑不受影响。
 * 代价：用户在 fish 里给 CLI 起的别名或函数 sh 看不到，按 PATH 里的程序执行。
 * 其它 shell 与改动前逐字节相同。
 */
internal fun shellCommandLine(shell: String, script: String): List<String> {
    val forward = if (isFish(shell)) listOf(FISH_TO_POSIX_SH) else emptyList()
    return listOf(shell) + shellArgs(dialectOf(shell)) + forward + script
}

/** fish 把第一个位置参数（imux 的脚本）原样交给 `/bin/sh`，见 [shellCommandLine]。 */
internal const val FISH_TO_POSIX_SH = "exec /bin/sh -c \"\$argv[1]\""

private fun isFish(shellPath: String): Boolean =
    shellPath.substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".exe") == "fish"

/**
 * 交给 IDE 终端标签（`shellCommand`）的完整命令行：shell + [shellArgs] + [script]。
 *
 * **PowerShell 的脚本末尾必须带一个 ` #`，否则 Windows 上每个会话都起不来。**
 * 262 的 Terminal 插件（`LocalShellIntegrationInjector`）只要认出 shell 是 PowerShell，
 * 就在我们给的参数**之后**追加 `-NoExit -ExecutionPolicy Bypass -File <powershell-integration.ps1>`。
 * 而 `-Command` 会把它之后的所有参数用空格接成脚本正文，于是这几个词被接到最后一条命令
 * （也就是 CLI）的末尾：Claude 报 `error: unknown option '-NoExit'`，Codex、Pi 同样拒绝。
 * 行尾注释让追加的部分整段失效，路径里带空格、括号、`$` 都无妨；`-NoExit` 因此也不生效，
 * CLI 退出后 shell 照常结束、标签照常关闭。终端没有追加（集成关闭、脚本找不到）时它是空注释。
 *
 * POSIX 不受影响：bash 的注入是在**前面**插 `--rcfile`，zsh 走 `ZDOTDIR` 环境变量，
 * 都不碰 `-c` 之后的脚本，所以 POSIX 分支原样返回，与改动前逐字节相同。
 *
 * 只用于终端标签。`ProcessBuilder` 直接起的进程（探测脚本）没有这层注入，不需要它。
 */
internal fun terminalShellCommand(
    shell: String,
    script: String,
): List<String> {
    val dialect = dialectOf(shell)
    val body =
        when (dialect) {
            ShellDialect.POSIX -> script
            ShellDialect.POWERSHELL -> "$script $POWERSHELL_TRAILING_ARGUMENTS_GUARD"
        }
    return shellCommandLine(shell, body)
}

/** 见 [terminalShellCommand]：吞掉 IDE 终端追加在 `-Command` 脚本之后的参数。 */
internal const val POWERSHELL_TRAILING_ARGUMENTS_GUARD = "#"

/**
 * 把一串命令拼成「**哪一步失败就停在哪**」的一行，按方言选写法。
 *
 * **POSIX 分支必须与改动前的 `commands.joinToString(" && ")` 逐字节相同**——那是
 * macOS 上正在工作的行为，由 `ShellDialectTest` 用字面量钉住。
 *
 * **PowerShell 不能用 `&&`。** `&&` / `||` 是 PowerShell **7.0** 才引入的 pipeline
 * chain operator，而 Windows 自带的是 5.1（[resolveShell] 的兜底正是 `powershell.exe`）。
 * 5.1 见到它直接报解析错误
 * `The token '&&' is not a valid statement separator in this version.`：
 * 整条链一个命令都不会跑，而「二进制缺 + 配置缺」正是干净 Windows 上最常见的形态。
 * 改用显式的 `$LASTEXITCODE` 检查，扁平串接、不嵌套。
 *
 * **为什么是 `$LASTEXITCODE` 而不是 `$?`。** 5.1 里原生命令只要往 stderr 写东西就可能
 * 把 `$?` 置为 false，而 `npm install` 恰恰会把进度写 stderr——用 `$?` 会在第一步
 * **成功**时就把链掐断，比不检查更糟。
 *
 * **已知局限：命令根本不存在时（CommandNotFound）`$LASTEXITCODE` 不会被更新**，
 * 链不会停在那一步。后果是用户看到一条错误、后面的命令继续跑（多半也跟着失败），
 * 而这些在终端里全都看得见。这比 `&&`（100% 解析失败、一条都不跑）严格更好。
 * **刻意不引入 `$ErrorActionPreference='Stop'` 去补它**：它在 5.1 上对原生命令 stderr
 * 的行为我们没有条件验证，拿一个不确定性换另一个不划算。
 *
 * 只有一条命令时两个方言都直接返回它本身，不加任何检查（`joinToString` 天然如此）；
 * 空列表两个方言都是空串。
 */
internal fun commandChain(
    dialect: ShellDialect,
    commands: List<String>,
): String =
    when (dialect) {
        ShellDialect.POSIX -> commands.joinToString(" && ")
        ShellDialect.POWERSHELL -> commands.joinToString("; $POWERSHELL_EXIT_ON_ERROR; ")
    }

/** 上一条命令非 0 就把整条链的退出码原样抛出去；[commandChain] 用它顶替 `&&`。 */
private const val POWERSHELL_EXIT_ON_ERROR = "if (\$LASTEXITCODE -ne 0) { exit \$LASTEXITCODE }"

/**
 * 包成该方言的字面量字符串。
 *
 * 凡是拼进命令行的东西一律当作不可信：会话 id 来自文件名，初始 prompt 来自用户输入。
 *
 * 两种方言都用单引号（内部一切都是字面量），只是转义单引号自身的写法不同：
 * POSIX 要闭合-转义-重开（`'\''`），PowerShell 写两个单引号（`''`）。
 *
 * **POSIX 分支必须与改动前的 `singleQuote` 实现逐字节相同**（`'` + 把 `'` 换成
 * `'\''` + `'`）——那是 macOS 上正在工作的行为，由 `ShellDialectTest` 用字面量钉住。
 */
internal fun quote(
    dialect: ShellDialect,
    value: String,
): String =
    when (dialect) {
        ShellDialect.POSIX -> "'" + value.replace("'", "'\\''") + "'"
        ShellDialect.POWERSHELL -> "'" + value.replace("'", "''") + "'"
    }

/**
 * 同 [quote]，但**内部含双引号时也保证原样抵达 CLI**。
 *
 * 为什么不能直接用 [quote]：PowerShell 的单引号确实让 `"` 成为字面量，但这条命令还要
 * 先过一层 Windows 的命令行拼接——整条脚本是 `powershell.exe … -Command <script>` 的
 * 最后一个参数，含空格时会被整体裹上双引号，内层双引号是否被转义取决于 JDK 走的是
 * `VERIFICATION_LEGACY` 还是 `VERIFICATION_WIN32_SAFE`。走前者时 `CommandLineToArgvW`
 * 把内层引号吃掉，CLI 收到的是 `{mcpServers:{idea:…}}`（非法 JSON）和
 * `mcp_servers.idea.url=http://…`（非法 TOML），两者都会让 CLI 拒绝参数直接退出——
 * 而 IDEA MCP 注入默认开启，症状是 **Windows 上每个 Claude/Codex 标签一片空白**。
 *
 * 第一层用 `[char]34` 重建双引号，避免 JVM 到 PowerShell 的转交破坏脚本文本。
 * 第二层是 PowerShell 到原生程序：Legacy 会再次解析引号，须预先按原生命令行规则
 * 包裹并转义；Standard 则原样传递，不能重复转义。Windows 模式对 cmd/bat 仍走 Legacy。
 * 旧版 PowerShell 没有 PSNativeCommandArgumentPassing 变量，按 Legacy 处理。
 * [nativeCommand] 用来辨认 Windows 模式下实际选中的启动脚本，不修改用户的 shell 设置。
 *
 * POSIX 没有这个问题（单引号内一切都是字面量，且不存在二次拼接），原样走 [quote]。
 */
internal fun quoteEmbeddingDoubleQuotes(
    dialect: ShellDialect,
    value: String,
    nativeCommand: String,
): String =
    when (dialect) {
        ShellDialect.POSIX -> quote(dialect, value)
        ShellDialect.POWERSHELL -> {
            val literal = powerShellString(value)
            if ('"' !in value && value.isNotEmpty()) literal else {
                val command = quote(ShellDialect.POWERSHELL, nativeCommand)
                val legacyMode = "\$PSNativeCommandArgumentPassing -notin @('Standard', 'Windows') -or " +
                    "(\$PSNativeCommandArgumentPassing -eq 'Windows' -and " +
                    "(Get-Command $command -ErrorAction SilentlyContinue | Select-Object -First 1).Definition -match '\\.(cmd|bat)$')"
                // Keep one copy of the value: hook JSON and guidance can approach Windows' command-line limit.
                // Legacy's native parser needs doubled backslashes before quotes and the closing quote.
                // Windows PowerShell 5.1 counts even backslash-escaped quotes when deciding whether to
                // wrap an argument. Use paired quotes inside the outer quotes so spaces remain protected.
                // PowerShell 6+ ignores escaped quotes in that check and keeps the existing encoding.
                val quoteReplacement = "\$(if (\$PSVersionTable.PSVersion.Major -lt 6) { " +
                    "'\$1\$1' + [char]34 + [char]34 } else { '\$1\$1\\' + [char]34 })"
                val escapedQuotes = "[regex]::Replace(\$imuxNativeArgument, '(\\\\*)' + [char]34, $quoteReplacement)"
                val legacy = "[char]34 + [regex]::Replace($escapedQuotes, '(\\\\+)\$', '\$1\$1') + [char]34"
                "\$(\$imuxNativeArgument = $literal; if ($legacyMode) { $legacy } else { \$imuxNativeArgument })"
            }
        }
    }

/**
 * 交给原生命令（CLI）的一个参数值：平常用 [quote]，PowerShell 下值为空或含双引号时改用
 * [quoteEmbeddingDoubleQuotes]。Windows PowerShell 5.1（以及 7.3+ 启动 `.cmd` 脚本时）给原生命令传参
 * 会丢掉空字符串、吃掉内层双引号；其余情况保持 [quote] 的结果，与改动前逐字节相同。
 */
internal fun quoteNativeArgument(
    dialect: ShellDialect,
    value: String,
    nativeCommand: String,
): String =
    if (dialect == ShellDialect.POWERSHELL && ('"' in value || value.isEmpty())) {
        quoteEmbeddingDoubleQuotes(dialect, value, nativeCommand)
    } else {
        quote(dialect, value)
    }

private fun powerShellString(value: String): String =
    value.split('"').joinToString(" + [char]34 + ") { quote(ShellDialect.POWERSHELL, it) }.let { "($it)" }

/**
 * 一次问完一批二进制在不在 PATH 里的脚本。
 *
 * 两种方言的**输出格式必须一致**（`名称<TAB>路径`，查不到时制表符后为空），
 * 因为上游共用同一个 `parseProbeOutput`。不能靠「有没有这一行」判断：登录 shell
 * 会往 stdout 混入 profile 的欢迎语。
 *
 * POSIX 分支直接复用 [buildProbeScript]，一个字节不改。
 *
 * **PowerShell 分支不用字符串插值（`"$_`t$p"`）拼制表符，用 `[char]9` 拼接。**
 * `BinaryProbe` 的 `ShellBinaryProbe` 是 `src/main` 里唯一的裸 `ProcessBuilder`，
 * Java 在 Windows 上给含空格的参数整体裹一层双引号，内层双引号是否被转义取决于
 * JDK 走的是 `VERIFICATION_LEGACY` 还是 `VERIFICATION_WIN32_SAFE`。走前者时
 * `CommandLineToArgvW` 会把内层引号吃掉，制表符不出现，`parseProbeOutput` 靠
 * 制表符筛行，整片丢弃——症状与「这个功能没做」完全一样，且不报错。
 * `[char]9` 避免了双引号，从根上消除这类风险。
 */
internal fun probeScript(
    dialect: ShellDialect,
    binaries: List<String>,
): String =
    when (dialect) {
        ShellDialect.POSIX -> buildProbeScript(binaries)
        ShellDialect.POWERSHELL -> {
            val list = binaries.joinToString(",") { quote(ShellDialect.POWERSHELL, it) }
            "\$ErrorActionPreference='SilentlyContinue'; @($list) | ForEach-Object { " +
                "\$p = (Get-Command \$_ -ErrorAction SilentlyContinue | Select-Object -First 1).Source; \$_ + [char]9 + \$p }"
        }
    }

/**
 * 让 shell 把自己的 pid 写进 [pidFile] 的那一小段命令；POSIX 方言返回 null。
 *
 * **只有 Windows 需要它。** macOS 与 Linux 靠读目标进程的环境变量认领
 * （`ps eww` / `/proc/&#42;/environ`），启动命令一个字都不加。Windows 上
 * **读不到别的进程的环境变量**——环境块在目标进程的 PEB 里，要 `ReadProcessMemory`
 * 加调试权限，`Get-Process` 不给，JDK 也不给（`ProcessHandle.Info.arguments()`
 * 在 Windows 上恒为空）。于是换一条通道：启动命令本来就由 imux 全权拼接，
 * 让 shell 把自己的 pid 留下来，之后从 CLI 进程沿父链上溯即可对号入座。
 *
 * 写进的是 `PathManager.getSystemPath()` 下 imux 自己的目录，**不碰用户的任何配置**。
 *
 * `-Encoding ascii` 是必须的：PowerShell 5 的 `Set-Content` 默认写 UTF-16LE 带 BOM，
 * 读回来 `"100".toLong()` 会失败，而失败是静默的（该标签认不出来）。
 *
 * **已知的洞：Windows 上用 POSIX shell（Git Bash、MSYS2）的人拿不到漂移探测。**
 * [dialectOf] 按可执行文件名判方言，Git Bash 判成 POSIX，于是这里返回 null、不写 pid 文件；
 * 而 `ProcessProbes.readTabId` 仍按 `SystemInfo.isWindows` 走 pid 文件那条分支，
 * 找一个永远不存在的文件——静默地认不出任何标签。
 *
 * **不要试图用 `echo $$` 把这个洞补上，那是错的。** Git Bash 的 `$$` 是 MSYS 自己的
 * pid 空间，与 `ProcessHandle` 看到的 Windows pid 对不上号，写进去只会让父链上溯
 * 撞到一个毫不相干的进程——那正是「认错比不迁移更糟」的那一类错。真要补，
 * 得先解决 MSYS pid 到 Windows pid 的映射（`ps -W`、`/proc/<pid>/winpid`），
 * 不是加一段 shell 命令的事。
 *
 * 保持现状的理由：改动前 Windows 上什么都不工作，这个洞不是回退，只是没覆盖到。
 */
internal fun pidFileRecordCommand(
    dialect: ShellDialect,
    pidFile: String,
): String? =
    when (dialect) {
        ShellDialect.POSIX -> null
        ShellDialect.POWERSHELL ->
            "\$PID | Set-Content -LiteralPath ${quote(dialect, pidFile)} -Encoding ascii"
    }
