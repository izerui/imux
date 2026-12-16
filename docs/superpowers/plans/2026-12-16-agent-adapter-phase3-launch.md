# 智能体适配层 · 阶段三：启动与后台调用 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 交互启动（含工具服务、提示语、环境变量）与后台调用（一次性任务、需求澄清、结对审查、起标题）的按家差异，收进每家一个实现；三家拼出的命令与环境变量逐字不变。

**Architecture:** 沿用阶段二的样板（`interface` + 伴生 `forAgent` 穷举 `when` + 每家一个 `object`）。现有入口函数 `launchCommand`、`ideaMcpCliArgument`、`systemGuidanceArgument`、`launchEnvironment`、`oneShotAgentInvocation`、`conversationInvocation`、`peerCliCommand`、`titleGenerationCommand` **签名一律不变**，只把函数体里按家的那段挪进对应 object，入口改为调 `forAgent(agentType)`。`TerminalHost` 一行不动（它的 `newCommand`/`resumeCommand` 整段被源码测试钉住）。

**Tech Stack:** Kotlin、IntelliJ Platform 262+、JUnit 4、Gradle。

**Spec:** `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（第三节约束、5.2、第六节阶段三）

## 范围（相对设计文档的调整，Task 4 同步回设计文档）

探查后确认：
- **contributor 里的 Pi 扩展脚本不挪。** 阶段一之后手机、会话工具、代码工具三处已改为看 `mcpViaExtension` 开关，不再点名 Pi。设计文档 5.2「复核修正二」担心挪进 Pi 适配器会改变脚本缺失时的失败范围（现在是单个 contributor 失败、标为不可用、会话照常启动）；不挪，失败范围就不变，那条"先补测试"的前提也随之不成立。
- **两份 CLI 输出事件解析器不合并。** `AgentJsonEventParser`（一次性任务、需求澄清）与 `PeerJsonEventParser`（结对）结构平行，但失败判定、截断规则不同；合并会改行为。它们内部按家分派的 `when` 是协议实现，本阶段不动。
- **需求澄清的长连接协议（`LiveAgentConversation` 的 Claude/Pi 收发）不动**，只把其中"跑完清理 Claude 临时目录"换成开关。
- **归阶段四：** `preassignedSessionId`（与 `AgentType.preassignsSessionId` 含义不同）、`storedTitle` / `writeSessionTitle`（会话库）。

## Global Constraints

- 三家拼出的命令行、环境变量逐字不变；现有测试的**行为预期值**一律不改。逐字钉源码的结构测试因代码搬家失败时，只改它要找的字符串、不改它守的行为，并记 Ruling（前两阶段同例）。
- 入口函数签名不变：`launchEnvironment` 的形参表被 `AgentCommandTest:835` 用 `assertSameCode` 钉住；`TerminalHost.newCommand/resumeCommand/piExtensionsFor/createView` 被 `TerminalHostWiringSourceTest`、`SessionGuidanceLaunchTest`、`TerminalIntegrationSourceTest`、`IdeaMcpSupportTest`、`TerminalDecouplingSourceTest` 钉住——这些文件本阶段不改。
- 对外 API（`AgentType`、`TerminalLaunchContributor`、`TerminalLaunchContribution`）不改。
- 每家 object 引号处理沿用原来传给 `quote*` 的 CLI 名（`"claude"` / `"codex"` / `"pi"`，即原来的 `agentType.cli`），PowerShell 与 POSIX 两种方言都不能变。
- `forAgent` 穷举 `when`，不写 `else`；命名 `Claude<用途>` / `Codex<用途>` / `Pi<用途>`。
- 测试 JUnit 4、中文方法名，全称词逐支断言；源码测试复用 `SourceCode`。
- 每个任务 `./gradlew test` 全量通过；收尾跑 `./gradlew verifyPlugin`。

## Review Focus

1. **Claude 专属的 `--settings` / `--plugin-dir` 漏到别家**（外部 contributor 可能对任何智能体都交 `claudeSettings`）：Codex、Pi 启动失败——Task 1 加测试：Codex、Pi 带上 `claudeSettings` 与 `claudePluginDirs` 时命令里没有这两个参数。
2. **Pi 在没有会话编号时的启动不带 `-e`**（原逻辑 `resumeId == null` 走统一拼接，不加扩展）：搬家时顺手"修"成带 `-e` 会改变行为——Task 1 加测试钉住现状。
3. **Codex 的 `--no-daemon` 只在带 MCP 或引导参数时加**：搬家后条件算错，Codex 每次启动都多一个选项或少一个——`CodexEmbeddedLaunchTest` 与 `AgentCommandTest` 兜底；Task 1 实现时 `injecting` 必须由"MCP 参数非空 或 引导参数非空"算出，与原来一致。
4. **结对审查改用与一次性任务同一份命令后，某家多/少一个字**：结对的 CLI 起不来——Task 2 加测试：三家的结对命令与一次性任务命令在输出标记之后的部分逐字相同。
5. **PowerShell 下引号**：搬家时把 `quote` 换成 `quoteNativeArgument` 之类，Windows 上某家起不来——`PowerShellLaunchArgumentsTest`、`WindowsLaunchTransportTest`、`OneShotAgentCommandTest` 兜底；规则：每处保持原来调用的那个引号函数。

---

### Task 1: 交互启动格式

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/launch/AgentLaunchFormat.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/launch/AgentCommand.kt`（`launchCommand` :45-158、`cliWithSupportedOptions` 可见性改 `internal`、`ideaMcpCliArgument` :191、`systemGuidanceArgument` :256、`launchEnvironment` :397、`ideaMcpEnvironment` :444）
- Create: `src/test/kotlin/com/github/izerui/imux/launch/AgentLaunchFormatTest.kt`
- Create: `src/test/kotlin/com/github/izerui/imux/launch/LaunchFormatSourceTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/model/CapabilityCallSitesSourceTest.kt`（`AgentCommand.kt` 7 → 2）

**Interfaces:**
- Produces：

```kotlin
internal interface AgentLaunchFormat {
    /** 交互启动的 CLI 本体（含本家固定选项）；[injecting] 为真表示后面还带 MCP 或引导参数。 */
    fun interactiveCli(dialect: ShellDialect, injecting: Boolean): String
    /** MCP 服务与随之的工具引导；调用方已保证至少有一个服务。本家不走启动参数时返回 null。 */
    fun mcpArgument(dialect: ShellDialect, ideaMcp: IdeaMcpEndpoint?, ideaMcpGuidance: String?, additionalServers: List<TerminalMcpServer>): String?
    /** 追加到系统提示的参数；[guidance] 已保证非空白。本家没有对应参数时返回 null。 */
    fun guidanceArgument(dialect: ShellDialect, guidance: String): String?
    /** 交互启动脚本（不含初始提示与 pid 前缀）。 */
    fun interactiveScript(launch: InteractiveLaunch): String
    /** 本家在 `IMUX_TAB` 之外要加的环境变量。 */
    fun environment(piReport: PiReportEndpoint?, ideaMcp: IdeaMcpEndpoint?, ideaMcpGuidance: String?, sessionGuidance: String?): Map<String, String>
    companion object { fun forAgent(agent: AgentType): AgentLaunchFormat = when (agent) { … } }
}

internal data class InteractiveLaunch(
    val dialect: ShellDialect,
    val cli: String,
    val mcpArgument: String?,
    val guidanceArgument: String?,
    val resumeId: String?,
    val newSession: Boolean,
    val piExtensions: List<Path>,
    val claudeSettings: String?,
    val claudePluginDirs: List<Path>,
)
```

各家内容即原来 `launchCommand` / `ideaMcpCliArgument` / `systemGuidanceArgument` / `launchEnvironment` 里对应的分支，原样搬：
- Claude：`interactiveCli` 返回 `"claude"`；`mcpArgument` 为 `--mcp-config …` 加 `guidanceArgument`；`--settings`、`--plugin-dir` 只在 Claude 的 `interactiveScript` 里拼；新建 `--session-id`，续聊 `--resume`；环境变量 `CLAUDE_CODE_NATIVE_CURSOR`、`CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN`。
- Codex：`interactiveCli` 经 `cliWithSupportedOptions` 带 `--no-alt-screen`，`injecting` 时再带 `--no-daemon`；`-c mcp_servers.*` 与 `developer_instructions`；续聊 `resume <id>`（不带 settings/plugin-dir）；无环境变量。
- Pi：`interactiveCli` 带 `--tui-mode regular`；`mcpArgument`、`guidanceArgument` 返回 null；有会话编号时 `--session-id <id>` 加每个扩展一个 `-e`；**没有会话编号时只有 cli**（保持原样）；环境变量 `PI_HARDWARE_CURSOR`、上报地址与令牌、`piMcpEnvironment(...)`、会话引导。
- `ideaMcpEnvironment(agentType, …)` 改为 `if (!agentType.mcpViaExtension) emptyMap() else piMcpEnvironment(ideaMcp, guidance)`，`piMcpEnvironment` 是从原函数体提出来的 internal 函数，Pi object 直接调它（不点名 `AgentType.PI`）。
- 入口：`launchCommand` 里先算 `ideaMcpArgument`、`guidanceArgument`（仍经 `ideaMcpCliArgument` / `systemGuidanceArgument`），`cli = format.interactiveCli(dialect, ideaMcpArgument != null || guidanceArgument != null)`，`script = format.interactiveScript(...)`，初始提示与 pid 前缀照旧。`ideaMcpCliArgument` 保留"无服务返回 null"的前置判断后转调 `format.mcpArgument`；`systemGuidanceArgument` 保留空白判断后转调 `format.guidanceArgument`；`launchEnvironment` 先放 `IMUX_TAB` 再 `putAll(format.environment(...))`。
- `preassignedSessionId` 不动（阶段四）。

- [ ] **Step 1: 钉现状测试 `AgentLaunchFormatTest`（经 `launchCommand` 调，POSIX `/bin/zsh`）**
  - `Codex 与 Pi 带上 Claude 设置和插件目录时命令里没有这两个参数`：Codex、Pi 各传 `claudeSettings = "{}"`、`claudePluginDirs = listOf(Path.of("/mods/x"))`、`resumeId = "id"`，各断言命令不含 `--settings` 与 `--plugin-dir`（两家各两条）；再断言 Claude 同样参数时两者都有。
  - `Pi 没有会话编号时不加载扩展`：`launchCommand(shell, PI, resumeId = null, piExtensions = listOf(Path.of("/ext/a.js")))` 的脚本不含 `-e`。

  Run: `./gradlew test --tests '*AgentLaunchFormatTest'` Expected: PASS（钉现状）。若失败，说明对现状理解错：改测试贴合现状并记 Ruling。

- [ ] **Step 2: 源码测试 `LaunchFormatSourceTest`（照 `TranscriptFormatSourceTest` 的写法数 `AgentType\.(CLAUDE|CODEX|PI)\b`）**：`launch/AgentLaunchFormat.kt` = 3、`launch/AgentCommand.kt` = 2（只剩 `preassignedSessionId`，阶段四）；`CapabilityCallSitesSourceTest` 里 `AgentCommand.kt` 改为 2 并删掉"启动命令 7 处"的注释行。运行确认 FAIL。

- [ ] **Step 3: 实现上面的接口与三个 object，改四个入口函数**

- [ ] **Step 4: 运行** `./gradlew test --tests '*AgentLaunchFormat*' --tests '*LaunchFormatSourceTest' --tests '*AgentCommandTest' --tests '*CodexEmbeddedLaunch*' --tests '*PowerShellLaunch*' --tests '*WindowsLaunch*' --tests '*MobileMcpLaunch*' --tests '*IdeaMcpSupport*' --tests '*CapabilityCallSitesSourceTest'` 然后 `./gradlew test` Expected: 全部 PASS。

- [ ] **Step 5: 提交** `git commit -m "交互启动的按家命令、参数与环境变量收进 AgentLaunchFormat"`

---

### Task 2: 后台调用的命令

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/agent/BackgroundCommandFormat.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/agent/OneShotAgentCommand.kt`（`oneShotAgentInvocation` :71、`conversationInvocation` :113）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/PeerCli.kt`（`peerCliCommand` :17、`runPeerCli` :140）
- Modify: `src/main/kotlin/com/github/izerui/imux/session/SessionTitleRegenerator.kt`（`titleGenerationCommand` :38）
- Modify: `src/main/kotlin/com/github/izerui/imux/agent/OneShotAgentRunner.kt:105`、`src/main/kotlin/com/github/izerui/imux/agent/AgentConversation.kt:133`
- Create: `src/test/kotlin/com/github/izerui/imux/agent/BackgroundCommandFormatTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/launch/LaunchFormatSourceTest.kt`

**Interfaces:**
- Produces：

```kotlin
internal interface BackgroundCommandFormat {
    /** 一次性任务与结对审查共用的命令（不含输出标记）。[mcpArgument] 由调用方经 ideaMcpCliArgument 拼好；[extensions] 是要加载的扩展（只有 Pi 用）。 */
    fun oneShot(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>): String
    /** 需求澄清的多轮对话命令；[codexResumeId] 只有 Codex 用。 */
    fun conversation(dialect: ShellDialect, projectPath: String, mcpArgument: String?, extensions: List<Path>, codexResumeId: String?): String
    /** 起标题的命令（不带工具、不留会话）。 */
    fun titleGeneration(dialect: ShellDialect, projectPath: String, prompt: String): String
    /** 跑完会在 CLI 主目录留下临时目录、要清理（原 `== AgentType.CLAUDE` 的三处）。 */
    val leavesScratchDirs: Boolean
    companion object { fun forAgent(agent: AgentType): BackgroundCommandFormat = when (agent) { … } }
}
```

- `oneShotAgentInvocation`：`cli = format.oneShot(dialect, projectPath, ideaMcpArgument, listOfNotNull(mcp.piExtensionScript, mcp.codeTools?.piExtension))`，其余不变。
- `conversationInvocation`：`format.conversation(..., codexResumeId)`。
- `peerCliCommand`：`format.oneShot(dialect, projectPath, ideaMcpArgument, listOfNotNull(piIdeaMcpExtension, piPluginMcpExtension))`——结对命令与一次性任务逐字相同（探查结论），改为共用一份。
- `titleGenerationCommand`：`listOf(shell) + shellArgs(dialect) + format.titleGeneration(...)`。
- `OneShotAgentRunner:105`、`AgentConversation:133`、`PeerCli:140` 的 `== AgentType.CLAUDE` 改为 `BackgroundCommandFormat.forAgent(agentType).leavesScratchDirs`。
- 每处保持原来用的引号函数（一次性 / 对话用 `quote`，标题用 `quoteNativeArgument(dialect, …, "<cli>")`）。

- [ ] **Step 1: 测试 `BackgroundCommandFormatTest`**
  - `三家的结对命令与一次性任务命令在输出标记之后逐字相同`：对 CLAUDE、CODEX、PI 各构造同样的 `projectPath`、`ideaMcp`、`guidance`、扩展，取 `peerCliCommand(...).last()` 与 `oneShotAgentInvocation(...).command.last()` 各自 `substringAfter("; ")`，三家各一条 `assertEquals`。先运行确认 PASS（钉现状）。
  - `三家里只有 Claude 跑完要清理临时目录`：三条断言。确认 FAIL（接口不存在）。

- [ ] **Step 2: 源码测试加** `agent/BackgroundCommandFormat.kt` = 3、`agent/OneShotAgentCommand.kt` = 0、`peer/PeerCli.kt` = 0、`agent/OneShotAgentRunner.kt` = 0、`session/SessionTitleRegenerator.kt` = 6（`storedTitle` / `writeSessionTitle` 归阶段四）、`agent/AgentConversation.kt` = 7（长连接协议不动，见范围）。运行确认 FAIL。

- [ ] **Step 3: 实现接口与三个 object，改四个入口与三处清理判断**

- [ ] **Step 4: 运行** `./gradlew test --tests '*BackgroundCommandFormat*' --tests '*LaunchFormatSourceTest' --tests '*OneShotAgent*' --tests '*AgentConversation*' --tests '*PeerCli*' --tests '*SessionTitleRegenerator*' --tests '*ClarificationService*' --tests '*TerminalDecoupling*' --tests '*SessionGuidanceLaunch*'` 然后 `./gradlew test` Expected: 全部 PASS。

- [ ] **Step 5: 提交** `git commit -m "后台调用的按家命令收进 BackgroundCommandFormat，结对与一次性任务共用一份命令"`

---

### Task 3: 收尾——文档与插件验证

**Files:**
- Modify: `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（5.2 复核修正二：contributor 不挪、失败范围不变；第六节阶段三按"范围"一节更新；阶段四补上 `preassignedSessionId`、`storedTitle`/`writeSessionTitle`、两份事件解析器与长连接协议的去留待定）
- Modify: `AGENTS.md`（"三个 CLI"一条补："启动命令与环境变量在 `AgentLaunchFormat`，后台调用命令在 `BackgroundCommandFormat`。"）

- [ ] **Step 1: 改两份文档**
- [ ] **Step 2:** `./gradlew test` 然后 `./gradlew verifyPlugin` Expected: 全部 PASS，3 个 IDE 均 Compatible。
- [ ] **Step 3: 提交** `git commit -m "阶段三收尾：设计文档与 AGENTS.md 同步启动与后台调用的归属"`

## 阶段三交付检查（按 AGENTS.md）

- 入口、说话触发、手机桥接、多语言、宣传：只搬拼命令的代码，用户可见行为不变，**不涉及**。
- 三个 CLI：命令逐字不变由 `AgentCommandTest` 等 + 新增钉现状测试保证。
- 三个平台：拼命令涉及 PowerShell 与 POSIX 两种方言，由 `PowerShellLaunchArgumentsTest`、`WindowsLaunchTransportTest`、`OneShotAgentCommandTest` 的方言用例兜底；不改进程探测，**部分涉及、已覆盖**。
- 有进就有出：无新开关，**不涉及**。
