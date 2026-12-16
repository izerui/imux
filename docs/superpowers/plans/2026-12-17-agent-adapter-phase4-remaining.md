# 智能体适配层 · 阶段四：消灭"否则一律按某家"的分支 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 主代码里不再有 `== / != AgentType.X` 的比较和"其余一律按某家"的 `else` 兜底；每处按家差异要么看能力开关、要么在本家格式里、要么是三家列全的 `when`（加智能体时编译器逼着补）。三家行为一处不变。

**Architecture:** 盘点（2026-12-17）剩 77 处点名，分三类：①本来就该点名的（每家自己的会话读取器、LSP 检查器、Codex 专用的停止序列与对话类）——不动；②三家列全的 `when`（停止键、轮次解析、记录格式说明、手机帮助文案、活会话探测）——不动；③比较与 `else` 兜底——本阶段全部消灭。新增两个能力开关（`AgentType` 只增不改），会话标题与会话目录并入已有的 `SessionTitleFormat` / `TokenUsageFormat`，需求澄清长连接按协议枚举分派。最后加一条全项目的源码测试守住"不再出现比较"。

**Tech Stack:** Kotlin、IntelliJ Platform 262+、JUnit 4、Gradle。

**Spec:** `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（第三节约束、5.2、第六节阶段四）

## 范围

做：会话编号预分配（`preassignedSessionId`）、会话标题读写（`storedTitle` / `writeSessionTitle`）、各家会话目录（`tokenUsageRoots`）、`SessionMonitor` 两处、需求澄清长连接与一次性任务事件解析里的比较、漂移检测 / LSP 状态 / LSP 分组文案 / 设置页校验 / 保温服务里的比较与 `else`。

不做（理由：属于第①②类，已满足"加智能体编译器会逼着补"或本来就是某家专属）：每家的会话读取器与 LSP 检查器、`LspDiagnostics` 的三家装配、`stopKeys` 与 `CodexStopSequence`、`TurnSignalParser`、`LiveSessionProbe`、`OverviewPrompt`、`PhoneHelpDialog` 的文案 `when`、界面上以 Claude 为占位的默认值、`TranscriptDecoders` 等已完成的格式工厂。两份 CLI 输出事件解析器不合并（规则不同）。

## Global Constraints

- 三家行为逐字不变；现有测试的**行为预期值**不改。逐字钉源码的结构测试因搬家失败时，只改它要找的字符串并记 Ruling；各源码测试里的计数按本计划给的新值改。
- `AgentType` 是公开 API：只新增属性（无默认值，三家显式写），已有属性不改名不删除。
- 包分层（`PackageLayeringSourceTest`）：session/turn=1，launch=2，monitor=3，terminal=4，agent/peer/lsp/bridge/keepalive/clarification…=5，sessiontools/settings.ui=6；下层不得引用上层。
- `forAgent` 与新写的 `when` 一律三家列全、不写 `else`。
- JUnit 4、中文方法名，全称词逐支断言；源码测试复用 `SourceCode`。
- 每个任务 `./gradlew test` 全量通过；收尾跑 `./gradlew verifyPlugin`。

## Review Focus

1. **两个"预分配会话编号"概念混淆**：`AgentType.preassignsSessionId`（只有 Pi 为真：一启动就绑定、不用事后探测）与新开关 `acceptsSessionIdAtLaunch`（Claude、Pi 为真：启动参数能指定会话编号）。用错一个，Claude 新会话会改成事后认领、或 Pi 被拿去探测进程——Task 1 的取值测试与 `AgentCommandTest:258–260` 兜底，KDoc 必须写清两者区别。
2. **漂移检测 `else` 改列全时，Pi 的取值变了**：原来 Pi 落在 `else -> codexPids()`。即使 Pi 实际被 `openTypes` 过滤掉，也照原样写 `AgentType.CODEX, AgentType.PI -> codexPids()`——Task 4 不改行为。
3. **Codex 写回标题的两张表**（`DEV` 库写 `local_thread_catalog`，否则写 `threads`）搬家后选错表：重命名后 Codex 里看不到新标题——`SessionTitleRegeneratorTest` 兜底；Task 2 搬时原样保留判断。
4. **需求澄清改按协议分派后，Claude 与 Pi 收发对调**：需求澄清整个不可用——`AgentConversationTest` 23 条兜底；Task 3 加测试：工厂对 Claude 选 stream-json、对 Pi 选 RPC、对 Codex 选每轮续接。
5. **SessionMonitor 恢复上报端点**改为按开关找 CLI 名后，保存的标识与 `.cli` 对不上：IDE 重启后 Pi 标签的状态上报断掉——Task 2 加测试：保存列表里有 `"pi"` 时为真，只有 `"claude"`、`"codex"` 时为假。

---

### Task 1: 启动时可指定会话编号的开关

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/model/AgentSession.kt`（`AgentType`）
- Modify: `src/main/kotlin/com/github/izerui/imux/launch/AgentCommand.kt`（`preassignedSessionId`）
- Modify: `src/test/kotlin/com/github/izerui/imux/model/AgentCapabilitiesTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/model/CapabilityCallSitesSourceTest.kt`（`AgentCommand.kt` 2 → 0）
- Modify: `src/test/kotlin/com/github/izerui/imux/launch/LaunchFormatSourceTest.kt`（`AgentCommand.kt` 2 → 0）

**Interfaces:**
- Produces: `AgentType.acceptsSessionIdAtLaunch: Boolean`（无默认值；CLAUDE=true，CODEX=false，PI=true）。KDoc：「启动参数能指定会话编号（claude、pi 的 `--session-id`），imux 新建时预先生成。与 [preassignsSessionId] 不同：那个说的是"一启动就绑定、不必事后探测进程"，Claude 虽能指定编号，绑定仍靠运行态文件，所以那个只对 Pi 为真。」

- [ ] **Step 1:** `AgentCapabilitiesTest` 加 `三家的启动指定会话编号开关对 Claude 与 Pi 打开`（三条断言）；两份源码测试把 `AgentCommand.kt` 改成 0。运行确认 FAIL。
- [ ] **Step 2:** 加开关；`preassignedSessionId` 改为 `if (agentType.acceptsSessionIdAtLaunch) newId() else null`，KDoc 同步。
- [ ] **Step 3:** `./gradlew test --tests '*AgentCapabilities*' --tests '*AgentCommandTest' --tests '*CapabilityCallSitesSourceTest' --tests '*LaunchFormatSourceTest'` 然后 `./gradlew test` → PASS。
- [ ] **Step 4:** 提交 `git commit -m "启动时可指定会话编号改看 acceptsSessionIdAtLaunch 开关，与 preassignsSessionId 分清"`

---

### Task 2: 会话库——标题读写、会话目录、SessionMonitor 两处

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/session/SessionTitleFormat.kt`、`session/SessionTitleRegenerator.kt`（`storedTitle` :131、`writeSessionTitle` :153）
- Modify: `src/main/kotlin/com/github/izerui/imux/session/TokenUsageLedger.kt`（`tokenUsageRoots` :~425）
- Modify: `src/main/kotlin/com/github/izerui/imux/model/AgentSession.kt`（新开关）
- Modify: `src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt`（`restoreNeedsReportEndpoint` :105、`watchedFiles` :895）
- Modify: 测试 `AgentCapabilitiesTest`、`SessionMonitorTest`（或新建 `RestoreReportEndpointTest`）、`LaunchFormatSourceTest`、`TranscriptFormatSourceTest`、`CapabilityCallSitesSourceTest`

**Interfaces:**
- `SessionTitleFormat` 加：
  - `fun storedTitle(session: AgentSession, homes: AgentHomes): String?`（Claude 返回 null；Codex 读 `CodexThreadIndex`；Pi 用 `piSessionName`）
  - `fun writeTitle(session: AgentSession, title: String, homes: AgentHomes)`（Claude 追加 `custom-title` 行；Codex 更新 SQLite，DEV 库写 `local_thread_catalog`、否则 `threads`；Pi 追加带 parentId 的 `session_info`）
  - 入口 `storedTitle(...)`、`writeSessionTitle(...)` 签名不变，转调 `SessionTitleFormat.forAgent(session.agentType)`。各分支原样搬。
- `TokenUsageFormat` 加 `fun sessionRoots(homes: AgentHomes): List<Path>`；`tokenUsageRoots(homes, agent)` 签名不变，转调。
- `AgentType.watchesSessionFileDirectly: Boolean`（无默认值；只有 CODEX=true）。KDoc：「续聊几天前的会话时，会话文件留在旧日期目录里，目录监听看不到，开着标签时要单独盯这个文件。」
- `restoreNeedsReportEndpoint` 签名不变，改为 `savedAgentIds.any { id -> AgentType.entries.any { it.hasSessionReportChannel && it.cli == id } }`；`watchedFiles` 改 `takeIf { it.agentType.watchesSessionFileDirectly }`。

- [ ] **Step 1: 测试**
  - `AgentCapabilitiesTest`：`三家的单独盯会话文件开关只对 Codex 打开`（三条）。
  - `restoreNeedsReportEndpoint`：`保存的标签里有 Pi 才恢复上报端点`——`listOf("claude","pi")` 为真、`listOf("claude","codex")` 为假、空列表为假。先运行确认这条在现状下 PASS（钉现状）。
  - 源码测试：`LaunchFormatSourceTest` 里 `SessionTitleRegenerator.kt` 6 → 0、`SessionTitleFormat.kt` 仍 3；`TranscriptFormatSourceTest` 里 `TokenUsageLedger.kt` 6 → 3；`CapabilityCallSitesSourceTest` 里 `SessionMonitor.kt` 2 → 0 并删除对应注释行。运行确认 FAIL。
- [ ] **Step 2: 实现**（各分支原样搬；`SessionTitleFormat` 在 session 层，可直接用 `CodexThreadIndex`、SQLite 与 `AgentHomes`）
- [ ] **Step 3:** `./gradlew test --tests '*SessionTitleRegenerator*' --tests '*TokenUsage*' --tests '*SessionMonitor*' --tests '*PiReportEndpoint*' --tests '*AgentCapabilities*' --tests '*SourceTest'` 然后 `./gradlew test` → PASS。
- [ ] **Step 4:** 提交 `git commit -m "会话标题读写与各家会话目录收进本家格式，SessionMonitor 两处改看开关"`

---

### Task 3: 需求澄清长连接按协议分派，事件解析里的比较改列全

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/agent/AgentConversation.kt`（`agentConversation` :47、`LiveAgentConversation` :68–:186）
- Modify: `src/main/kotlin/com/github/izerui/imux/agent/OneShotAgentEvents.kt`（`piTerminalFailure` :240、`codexIncomplete` :248）
- Modify: `src/test/kotlin/com/github/izerui/imux/agent/AgentConversationTest.kt`（新增一条）
- Modify: `src/test/kotlin/com/github/izerui/imux/launch/LaunchFormatSourceTest.kt`（`AgentConversation.kt` 7 → 4）

**Interfaces:**
- `internal enum class LiveProtocol { CLAUDE_STREAM_JSON, PI_RPC }`，放在 `AgentConversation.kt`。
- `LiveAgentConversation` 构造参数加 `private val protocol: LiveProtocol`（放在 `agentType` 之后）；删除 `require(agentType != AgentType.CODEX)`；`send` 里按 `when (protocol)` 选 `acceptClaude` / `acceptPi`，`userLine` 按 `when (protocol)` 选 `claudeUserMessage` / `piPromptCommand`。`agentType` 仍保留（事件解析器与清理开关要用）。
- `agentConversation` 工厂：`CODEX -> CodexConversation(...)`、`CLAUDE -> LiveAgentConversation(CLAUDE, LiveProtocol.CLAUDE_STREAM_JSON, ...)`、`PI -> LiveAgentConversation(PI, LiveProtocol.PI_RPC, ...)`。测试里直接构造 `LiveAgentConversation` 的地方按新参数补上。
- `OneShotAgentEvents`：`piTerminalFailure` 开头改为 `when (agentType) { AgentType.PI -> Unit; AgentType.CLAUDE, AgentType.CODEX -> return null }`；`codexIncomplete` 改为 `when (agentType) { AgentType.CODEX -> if (!codexTurnCompleted) "…" else null; AgentType.CLAUDE, AgentType.PI -> null }`，文案不变。

- [ ] **Step 1:** `AgentConversationTest` 加 `三家的需求澄清各用本家的对话方式`：`agentConversation(CODEX, …)` 是 `CodexConversation`；`agentConversation(CLAUDE, …)` 与 `(PI, …)` 都是 `LiveAgentConversation` 且 `protocol` 分别为 `CLAUDE_STREAM_JSON`、`PI_RPC`（`protocol` 设为 `internal val` 以便断言）。源码测试 `AgentConversation.kt` 改 4。运行确认 FAIL。
- [ ] **Step 2:** 实现。
- [ ] **Step 3:** `./gradlew test --tests '*AgentConversation*' --tests '*AgentJsonEventParser*' --tests '*ClarificationProgress*' --tests '*ClarificationService*' --tests '*LaunchFormatSourceTest'` 然后 `./gradlew test` → PASS。
- [ ] **Step 4:** 提交 `git commit -m "需求澄清长连接按协议分派，一次性任务事件解析里的比较改为三家列全"`

---

### Task 4: 其余比较与 else 兜底

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/monitor/DriftCoordinator.kt:150`
- Modify: `src/main/kotlin/com/github/izerui/imux/lsp/LspStatusPresentation.kt:87`（`serverBinaryFor`）
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxLspConfigurable.kt:919`（`groupMessage`）
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxSettingsConfigurable.kt:125`
- Modify: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveService.kt:160`

**Interfaces（行为一律不变，只改写法）：**
- 漂移：`pidsOf = { type -> if (type !in openTypes) emptyList() else when (type) { AgentType.CLAUDE -> claudePids; AgentType.CODEX, AgentType.PI -> codexPids() } }`。
- `serverBinaryFor`：`AgentType.PI, AgentType.CODEX -> language.piLensBinary; AgentType.CLAUDE -> language.claudeBinary`。
- `groupMessage`：`AgentType.CODEX -> "settings.lsp.codex.mount"; AgentType.CLAUDE, AgentType.PI -> "settings.lsp.pi.missing"`。
- 设置页校验挂在第一个复选框上：`if (agentType == AgentType.entries.first())`，注释写明"挂在第一个即可，不是 Claude 专属"。
- 保温服务：`takeIf { it.agentType.supportsCacheKeepalive }`；紧随其后的 `readPromptCacheEstimate(AgentType.CLAUDE, it)` 保留（读的是 Claude 的记录文件，属本家专属）。

- [ ] **Step 1:** 逐处改写。逐字钉源码的测试（`ImuxLspUiSourceTest` 等）若失败，按 Global Constraints 处理。
- [ ] **Step 2:** `./gradlew test --tests '*Drift*' --tests '*LspStatus*' --tests '*ImuxLsp*' --tests '*ImuxSettings*' --tests '*Keepalive*'` 然后 `./gradlew test` → PASS。
- [ ] **Step 3:** 提交 `git commit -m "漂移检测、LSP 状态与文案、设置页校验、保温服务里的点名比较与 else 兜底改为开关或三家列全"`

---

### Task 5: 全项目守卫、文档、插件验证

**Files:**
- Create: `src/test/kotlin/com/github/izerui/imux/model/AgentTypeComparisonSourceTest.kt`
- Modify: `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（第六节阶段四标"已完成"，写明三类划分与保留理由；第七节 freehand 接入要做的：新增常量后编译器会列出所有三家列全的 `when` 与无默认值开关）
- Modify: `AGENTS.md`（"三个 CLI"一条补：「主代码里不写 `== / != AgentType.X` 与按家 `else` 兜底，`AgentTypeComparisonSourceTest` 全项目拦截」）

- [ ] **Step 1: 守卫测试** `主代码里不再按智能体做相等比较`：遍历 `src/main/kotlin` 全部 `.kt`，对每个文件的 `SourceCode(path).normalized` 找 `(==|!=)\s*(com\.github\.izerui\.imux\.model\.)?AgentType\.(CLAUDE|CODEX|PI)\b` 与 `AgentType\.(CLAUDE|CODEX|PI)\s*(==|!=)`，断言命中文件列表为空（失败信息列出文件）。运行确认 PASS；再临时在任一文件写回一处比较，确认 FAIL，恢复。
- [ ] **Step 2:** 改两份文档。
- [ ] **Step 3:** `./gradlew test` 然后 `./gradlew verifyPlugin` → 全部 PASS，3 个 IDE 均 Compatible。
- [ ] **Step 4:** 提交 `git commit -m "全项目守卫：主代码不再按智能体做相等比较；设计文档与 AGENTS.md 同步阶段四"`

## 阶段四交付检查（按 AGENTS.md）

- 入口、说话触发、手机桥接、多语言、宣传：只改写法与归属，用户可见行为不变，**不涉及**。
- 三个 CLI：行为不变由现有测试 + 新增取值与钉现状测试保证。
- 三个平台：不改进程探测与命令拼接逻辑本身，**不涉及**。
- 有进就有出：无新开关可见状态，**不涉及**。
