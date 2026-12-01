package com.github.izerui.imux.terminal

import java.nio.file.Files
import java.nio.file.Path

/**
 * IDE 终端对 PowerShell 追加的参数，照抄 262 `LocalShellIntegrationInjector`：
 * `-NoExit -ExecutionPolicy Bypass -File <powershell-integration.ps1>`。
 * 集成脚本放在带空格、括号和 `$` 的目录里，覆盖 `C:\Program Files (x86)\…` 这类真实安装路径。
 */
internal fun ideTerminalPowerShellTail(directory: Path): List<String> {
    val script = directory.resolve("IDE (x86) \$dir").resolve("powershell-integration.ps1")
    Files.createDirectories(script.parent)
    Files.writeString(script, "Write-Output 'integration must not run'; exit 99")
    return listOf("-NoExit", "-ExecutionPolicy", "Bypass", "-File", script.toString())
}
