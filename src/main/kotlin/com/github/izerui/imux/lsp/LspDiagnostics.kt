package com.github.izerui.imux.lsp

import com.github.izerui.imux.model.AgentType
import com.github.izerui.imux.session.AgentHomes
import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files
import java.nio.file.Path

/**
 * 编排三个探针，产出一次完整体检。
 *
 * [userHome] 与 [homes] 参数化是为了测试能指向临时目录。[binaryProbe] 同理注入，
 * 单测不碰真实 shell。三个 CLI 的配置文件从 [homes] 读，跟随 `CLAUDE_CONFIG_DIR`
 * 等环境变量；[userHome] 只用于展开 `~/` 与定位 imux 自己装的 pi-lens。
 *
 * 全程只读：只 `Files.readString`，不创建、不写入、不执行安装。
 */
internal class LspDiagnostics(
    private val userHome: Path,
    private val binaryProbe: BinaryProbe,
    private val handshake: (List<String>) -> Boolean = ::spawnMcpHandshake,
    private val homes: AgentHomes = AgentHomes.defaults(userHome),
) {
    fun run(): LspReport {
        // 一次问完：语言服务器 + 它们的安装命令依赖的工具链（brew/go/npm/node/gem/
        // dotnet/rustup/opam）+ 三个 CLI 自身。登录 shell 要读 profile，那份开销每次都要付，
        // 没有理由为查几个名字再起第二个 shell。
        val located =
            binaryProbe.locate(
                LspCatalog.allProbeTargets + AgentType.entries.map { it.cli } + setOf(PI_LENS_MCP_BIN, NPX_BIN),
            )

        // 每家一份报告：新增智能体时这个 `when` 逼着给它配一份体检，不会接进来了体检页上却没有它。
        fun report(agent: AgentType): CliReport = when (agent) {
            AgentType.CLAUDE ->
                claudeReport(
                    configuredCommands =
                        parseConfiguredCommands(
                            read(homes.claude, "settings.json"),
                            read(homes.claude, "plugins/marketplaces/claude-plugins-official/.claude-plugin/marketplace.json"),
                        ),
                    binaries = located,
                    cliInstalled = isInstalled(located, AgentType.CLAUDE),
                )
            AgentType.PI ->
                piReport(
                    piLensInstalled = hasPiLens(read(homes.piAgent, "settings.json")),
                    binaries = located,
                    cliInstalled = isInstalled(located, AgentType.PI),
                )
            AgentType.CODEX ->
                codexReport(
                    mounted = mountsPiLensMcp(read(homes.codex, "config.toml"), userHome, located, handshake),
                    // 与 pi 共用同一张 pi-lens 能力矩阵，但各自算各自的：两份安装彼此独立
                    binaries = located,
                    cliInstalled = isInstalled(located, AgentType.CODEX),
                    userHome = userHome,
                )
            // imux 单独装的那份 pi-lens（见 freehandReport），装好了启动 freehand 时自动带上
            AgentType.FREEHAND -> freehandReport(located, isInstalled(located, AgentType.FREEHAND), userHome, handshake)
        }

        return LspReport(AgentType.entries.sortedBy(::reportOrder).map(::report))
    }

    /**
     * 只有**确认查过且没查到**才算未安装。
     *
     * 探测超时返回空映射，那时键根本不存在——此时报「未安装」会把整页变成三行
     * 假消息。当作已安装，逐语言自然落到 UNKNOWN，用户看到的是「无法确定」，
     * 这才是真话。
     */
    private fun isInstalled(
        located: Map<String, String?>,
        agentType: AgentType,
    ): Boolean = !located.containsKey(agentType.cli) || located[agentType.cli] != null

    /**
     * 读不到就是读不到——不存在、无权限、编码坏了，一律降级为「未配置」。
     *
     * 降级不代表可以静默：无权限或编码坏掉的配置在 UI 上与「压根没配过」长得一模一样，
     * 用户没有任何线索能区分。日志只写相对路径，**不写文件内容**——这几份 settings
     * 里有用户主目录路径乃至令牌。
     */
    private fun read(
        root: Path,
        relative: String,
    ): String? =
        runCatching {
            val file = root.resolve(relative)
            if (Files.isRegularFile(file)) Files.readString(file) else null
        }.onFailure { LOG.warn("读取 $relative 失败，按未配置处理", it) }
            .getOrNull()

    private companion object {
        val LOG = logger<LspDiagnostics>()
    }
}

/** 体检页上各家的先后：保持原来的 Claude、Pi、Codex，freehand 排在最后。 */
private fun reportOrder(agent: AgentType): Int = when (agent) {
    AgentType.CLAUDE -> 0
    AgentType.PI -> 1
    AgentType.CODEX -> 2
    AgentType.FREEHAND -> 3
}
