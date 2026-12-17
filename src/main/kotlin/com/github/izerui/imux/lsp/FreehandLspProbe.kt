package com.github.izerui.imux.lsp

import com.github.izerui.imux.launch.freehandPiLensHome
import com.github.izerui.imux.launch.freehandPiLensServerScript
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.shell.singleQuote
import java.nio.file.Files
import java.nio.file.Path

/**
 * freehand 这一组的报告：它的代码智能是 imux 单独装的那份 pi-lens（`~/.imux/mcp/pi-lens`，见 [freehandPiLensHome]），
 * 装好了 imux 启动 freehand 时自动带上，不改 freehand 的配置。所以「挂没挂上」就看那份安装能不能起来（握手通过）。
 *
 * 语言能力矩阵与 Pi、Codex 同一张（同一个 pi-lens），用 [piLensFindings] 算。没装时给一条安装命令：npm 或 node 确认不在时
 * 改成先装它们（同 Codex）。
 */
internal fun freehandReport(
    binaries: Map<String, String?>,
    cliInstalled: Boolean,
    userHome: Path,
    handshake: (List<String>) -> Boolean,
): CliReport {
    if (!cliInstalled) return CliReport(AgentType.FREEHAND, installed = false, findings = emptyList())
    val script = freehandPiLensServerScript(userHome)
    val node = binaries[NODE_BIN] ?: NODE_BIN
    val ready = Files.isRegularFile(script) && handshake(listOf(node, script.toString()))
    // 装好了也要能撤：删掉 imux 装的那份即可，freehand 自己什么都没被改过
    if (ready) {
        return CliReport(
            AgentType.FREEHAND, installed = true, findings = piLensFindings(binaries),
            removal = Remedy(listOf("rm -rf ${singleQuote(freehandPiLensHome(userHome).toString())}"), null),
        )
    }
    listOf(NPM_BIN, NODE_BIN)
        .firstNotNullOfOrNull { name ->
            LspCatalog.tool(name)?.takeIf { binaryAvailability(binaries, name) == BinaryAvailability.MISSING }
        }?.let { tool ->
            return CliReport(AgentType.FREEHAND, installed = true, findings = emptyList(), groupRemedy = Remedy(emptyList(), tool.docsUrl, tool.name))
        }
    // 两个 host-provided 包要与 pi-lens 一起装，否则 server 一起就崩（理由同 Codex 的隔离安装）
    val command = "npm --prefix ${singleQuote(freehandPiLensHome(userHome).toString())} i pi-lens typebox @earendil-works/pi-tui"
    return CliReport(AgentType.FREEHAND, installed = true, findings = emptyList(), groupRemedy = Remedy(listOf(command), null))
}
