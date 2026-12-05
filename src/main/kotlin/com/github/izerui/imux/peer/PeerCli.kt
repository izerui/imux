package com.github.izerui.imux.peer

import com.github.izerui.imux.agent.removeClaudeScratchDirs
import com.github.izerui.imux.launch.IdeaMcpEndpoint
import com.github.izerui.imux.launch.TerminalMcpServer
import com.github.izerui.imux.launch.ideaMcpCliArgument
import com.github.izerui.imux.launch.ideaMcpEnvironment
import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.process.CLI_DRAIN_TIMEOUT_SECONDS
import com.github.izerui.imux.process.runCliProcess
import com.github.izerui.imux.session.AgentHomes
import com.github.izerui.imux.shell.dialectOf
import com.github.izerui.imux.shell.quote
import com.github.izerui.imux.shell.shellArgs
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun peerCliCommand(
    shell: String,
    agentType: AgentType,
    projectPath: String,
    ideaMcp: IdeaMcpEndpoint? = null,
    ideaMcpGuidance: String? = null,
    piIdeaMcpExtension: Path? = null,
    additionalMcpServers: List<TerminalMcpServer> = emptyList(),
    piPluginMcpExtension: Path? = null,
): List<String> {
    val dialect = dialectOf(shell)
    val ideaMcpArgument = ideaMcpCliArgument(dialect, agentType, ideaMcp, ideaMcpGuidance, additionalMcpServers)
    val cli =
        when (agentType) {
            AgentType.CLAUDE ->
                listOfNotNull(
                    "claude -p --permission-mode bypassPermissions --tools default --no-session-persistence",
                    ideaMcpArgument,
                    "--output-format stream-json --verbose",
                ).joinToString(" ")

            AgentType.CODEX ->
                listOfNotNull(
                    "codex exec --ephemeral --skip-git-repo-check --dangerously-bypass-approvals-and-sandbox --color never",
                    ideaMcpArgument,
                    "--json -C ${quote(dialect, projectPath)}",
                ).joinToString(" ")

            AgentType.PI ->
                buildString {
                    append("pi -p --no-session")
                    piIdeaMcpExtension?.let { append(" -e ${quote(dialect, it.toString())}") }
                    piPluginMcpExtension?.let { append(" -e ${quote(dialect, it.toString())}") }
                    append(" --mode json")
                }
        }
    val marker =
        when (dialect) {
            com.github.izerui.imux.shell.ShellDialect.POSIX ->
                "printf '%s\\n' ${quote(dialect, PEER_OUTPUT_MARKER)}"

            com.github.izerui.imux.shell.ShellDialect.POWERSHELL ->
                "Write-Output ${quote(dialect, PEER_OUTPUT_MARKER)}"
        }
    val script = "$marker; $cli"
    return listOf(shell) + shellArgs(dialect) + script
}

internal data class PeerCliInvocation(
    val command: List<String>,
    val environment: Map<String, String>,
)

internal fun buildPeerCliInvocation(
    shell: String,
    agentType: AgentType,
    projectPath: String,
    mcpConfig: PeerMcpConfig,
): PeerCliInvocation = PeerCliInvocation(
    command = peerCliCommand(
        shell, agentType, projectPath, mcpConfig.endpoint, mcpConfig.guidance, mcpConfig.piExtensionScript,
        additionalMcpServers = listOfNotNull(mcpConfig.codeTools?.server),
        piPluginMcpExtension = mcpConfig.codeTools?.piExtension,
    ),
    environment = ideaMcpEnvironment(agentType, mcpConfig.endpoint, mcpConfig.guidance) + mcpConfig.codeTools?.environment.orEmpty(),
)

internal fun runPeerCli(
    agentType: AgentType,
    command: List<String>,
    cwd: Path,
    prompt: String,
    environment: Map<String, String>,
    timeoutSeconds: Long,
    onProcess: (Process?) -> Unit,
    onProgress: (PeerProgressEvent) -> Unit,
    claudeHome: () -> Path? = { runCatching { AgentHomes.current().claude }.getOrNull() },
): String? {
    var parser: PeerJsonEventParser? = null
    return try {
        val fallbackOutput = StringBuffer()
        val fallbackOverflowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val parser = PeerJsonEventParser(agentType, onProgress).also { parser = it }
        // 与一次性调用共用一套进程处理：子进程记录与清理、读不完输出时先结束占着管道的后台进程，见 runCliProcess
        val outcome =
            runCliProcess(
                start = {
                    ProcessBuilder(command)
                        .directory(cwd.toFile())
                        .apply { environment().putAll(environment) }
                        .start()
                },
                input = prompt,
                timeoutSeconds = timeoutSeconds,
                outputMarker = PEER_OUTPUT_MARKER,
                onLine = { line ->
                    if (!parser.accept(line) && !appendCappedLine(fallbackOutput, line)) fallbackOverflowed.set(true)
                },
                onTimeout = { PeerCliException("CLI timed out after ${it}s") },
                onStarted = { onProcess(it.process) },
                threadName = "imux-peer-cli",
            )
        if (!outcome.outputDrained) throw drainFailure("output", CLI_DRAIN_TIMEOUT_SECONDS)
        val jsonError = parser.failureDetail()
        if (jsonError != null || outcome.exitCode != 0) {
            val detail = listOfNotNull(
                outcome.stderr.ifEmpty { null },
                jsonError,
            ).joinToString("; ").ifEmpty { "exit code ${outcome.exitCode}" }
            throw PeerCliException(detail)
        }
        // CLI 没拿到完整的提示词，审的就不是我们要它审的东西：不能把这样的结论当正常审查展示
        if (!outcome.inputDelivered) throw PeerCliException("CLI did not finish receiving the prompt")
        outcome.inputError?.let { throw PeerCliException("CLI did not receive the whole prompt: ${it.message}") }
        parser.finalText()
            ?: run {
                if (fallbackOverflowed.get()) {
                    throw PeerCliException("CLI output exceeded $MAX_PEER_OUTPUT_CHARS characters and would be truncated")
                }
                fallbackOutput.toString().trim().takeIf(String::isNotEmpty)
            }
    } finally {
        onProcess(null)
        if (agentType == AgentType.CLAUDE) {
            parser?.claudeSessionId?.let { id -> claudeHome()?.let { removeClaudeScratchDirs(it, id) } }
        }
    }
}

internal fun awaitPeerCliDrain(
    finished: CountDownLatch,
    streamName: String,
    timeoutSeconds: Long,
) {
    if (!finished.await(timeoutSeconds, TimeUnit.SECONDS)) throw drainFailure(streamName, timeoutSeconds)
}

private fun drainFailure(streamName: String, timeoutSeconds: Long) =
    PeerCliException("CLI $streamName did not finish draining after ${timeoutSeconds}s")

/** 追加一行，超出上限的部分丢掉；有内容被丢掉时返回 false，调用方据此报错而不是展示截断的结论。 */
private fun appendCappedLine(output: StringBuffer, line: String): Boolean {
    val room = MAX_PEER_OUTPUT_CHARS - output.length
    if (room <= 0) return line.isEmpty()
    if (output.isNotEmpty()) output.append('\n')
    val keep = minOf(line.length, MAX_PEER_OUTPUT_CHARS - output.length)
    output.append(line, 0, keep)
    return keep == line.length
}

internal class PeerCliException(message: String) : RuntimeException(message)

internal fun destroyProcessTree(process: Process) {
    process.descendants().forEach(ProcessHandle::destroyForcibly)
    process.destroyForcibly()
}

internal const val MAX_PEER_OUTPUT_CHARS = 16_000
internal const val PEER_OUTPUT_MARKER = "__IMUX_PEER_OUTPUT_BEGIN__"
