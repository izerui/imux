# 智能体适配层 · 阶段二：记录读取按用途拆 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 读会话记录的代码里，"这一家的记录长什么样"按用途收进每家一个实现（`forAgent` 工厂 + 每家一个 `object`），使用记录的上层代码不再点名智能体；三家行为一处不变。

**Architecture:** 照搬现成样板 `bridge/transcript/TranscriptDecoders.kt`：每个用途一个 `internal interface XxxFormat`、伴生 `forAgent(agent: AgentType)` 用**穷举 `when`**（加智能体时编译器逼着补）、每家一个 `object`。现有函数里属于某一家的那段**原样挪进**该家的 object，规则一条不改；几家共用的逻辑保留一份，由各家提供差异（字段名、取值函数）。不先统一成中间格式（设计文档 5.4）。

**Tech Stack:** Kotlin、Gson、IntelliJ Platform 262+、JUnit 4、Gradle。

**Spec:** `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（第三节约束、5.4、第六节阶段二）

## 范围（相对设计文档 5.4 的调整，Task 7 同步回设计文档）

探查确认 5.4 表里有三项不是"读会话记录"，移出本阶段：
- `SessionTitleRegenerator`：拼命令、读写标题存储——归阶段三（后台调用）/阶段四（会话库）。它读记录只经 `SessionTranscript`，本阶段间接受益。
- `PeerProgress`、`OneShotAgentEvents`：解析 CLI 标准输出事件流，不是会话文件——归阶段三。
- `TranscriptDecoders`（手机转发）：已是目标形态，作模板，不改。

本阶段做：会话正文与对话结构（`SessionTranscript`、`NavigationTranscriptIndex`、`PeerCoordinator.isToolCallRecord`）、汇总报告（`TranscriptFacts`）、Token 账本（`TokenUsageLedger`）、缓存估算（`PromptCacheEstimate`）、用量统计（`SessionUsage`，含 `SessionInfoCapabilities` 的 `"Skill"` 过滤）。`TokenUsageLedger.tokenUsageRoots`（各家会话目录在哪）是目录布局，归阶段四，不动。

## Global Constraints

- 三家行为逐字不变：现有测试的**行为预期值**一律不改。逐字钉源码的结构测试若因代码搬家失败，只改它要找的字符串、不改它守的行为，并在台账记 Ruling（阶段一同例）。
- `forAgent` 一律用穷举 `when (agent) { AgentType.CLAUDE -> …; AgentType.CODEX -> …; AgentType.PI -> … }`，不写 `else`。
- 规则原样搬：注释随代码一起搬；不顺手修 bug（例如 `SessionTranscript` 共用递归里不认 Pi 的 `toolCall`，是现状，保持）。发现的问题记进台账。
- 测试只用 JUnit 4、中文反引号方法名；名字含"三家 / 各 / 都"时每一支独立断言。读源文件的测试复用 `SourceCode`。
- 每家实现命名为 `Claude<用途>Format` / `Codex<用途>Format` / `Pi<用途>Format`（如 `ClaudeUsageFormat`），状态类为 `Claude<用途>State` 等。
- 新代码放在被拆文件的同一个文件里（私有类型如 `CacheRequest` 不用放宽可见性），只有 Task 1 新建 `session/ConversationRecordFormat.kt`。
- 每个任务完成标准：`./gradlew test` 全量通过；阶段收尾跑 `./gradlew verifyPlugin`。

## 防回退源码测试（贯穿各任务）

Task 1 新建 `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`，统计文件里点名智能体常量的次数：

```kotlin
private val named = Regex("""AgentType\.(CLAUDE|CODEX|PI)\b""")
private fun named(path: String): Int =
    named.findAll(SourceCode("src/main/kotlin/com/github/izerui/imux/$path").normalized).count()
```

一个测试方法 `读记录的每个文件，点名智能体只剩本用途的工厂`，每个文件一条 `assertEquals`。各任务先把自己负责文件的期望写成**目标值**（此时失败 = RED），搬完变绿。目标值：

| 文件 | 目标值 | 说明 |
|---|---|---|
| `session/ConversationRecordFormat.kt` | 3 | 只剩工厂 |
| `session/SessionTranscript.kt` | 0 | |
| `session/NavigationTranscriptIndex.kt` | 0 | |
| `peer/PeerCoordinator.kt` | 0 | |
| `overview/report/TranscriptFacts.kt` | 3 | 只剩工厂 |
| `session/TokenUsageLedger.kt` | 6 | 工厂 3 + `tokenUsageRoots` 3（阶段四） |
| `session/PromptCacheEstimate.kt` | 3 | 只剩工厂 |
| `session/SessionUsage.kt` | 3 | 只剩工厂 |
| `terminal/SessionInfoCapabilities.kt` | 0 | |

`CapabilityCallSitesSourceTest` 里 `SessionInfoCapabilities.kt` 的期望在 Task 6 从 1 改成 0。

## Review Focus

1. **Claude 与 Pi 共用的用量段被拆成两份后口径漂移**（跳过 `<synthetic>`、跳过子代理、用量为 0 不算一次请求、模型名与 cwd 只取同一行）：弹窗与终端图标组数字对不上——Task 6 共用段保留一份（`acceptAssistantRow`），由各家传差异；`SessionUsageTest` 19 条与 `PromptCacheReminderTest` 37 条兜底。
2. **缓存账本拆状态后 `copy()` 漏复制某家的字段**：增量读续接后估算跳回——Task 5 加测试：每家把账本读到一半 `copy()`，再喂剩下的行，估算与一次读完相同。
3. **Codex 的 `turn_context` / Claude 的 `compact_boundary` 早退顺序被改变**（先于 `requestOf`）：模型名或压缩后大小读错——Task 5 原样保持"先 consume、再 requestOf"，`PromptCacheEstimateTest` 兜底。
4. **Codex 账本解析器的累计值不再跨增量读传递**：重复统计 Token——Task 4 测试：同一文件分两次增量读，第二次从 `FileState` 里的累计值续接，结果与一次读完相同。
5. **会话正文的三家特例没有直接测试**（Claude 的 `api-request-blob`、`isMeta`、`isCompactSummary`；Codex 的 AGENTS.md 注入）：搬家后标题、导航、结对里会出现不该出现的消息——Task 1 先补这几条测试钉住现状，再搬。

---

### Task 1: 对话记录格式——会话正文

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/session/ConversationRecordFormat.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/session/SessionTranscript.kt:99-160`（`transcriptMessage`）
- Create: `src/test/kotlin/com/github/izerui/imux/session/TranscriptMessageAgentRulesTest.kt`
- Create: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`

**Interfaces:**
- Produces（Task 2 扩充同一接口）：

```kotlin
internal interface ConversationRecordFormat {
    /** 这一行里的消息对象；不是对话行返回 null。（原 transcriptMessage 里按家取 message 的 when） */
    fun messageOf(root: JsonObject): JsonObject?
    /** 已取出文字的 user 消息是不是 CLI 注入的、不算用户说的话。（原 Codex AGENTS.md 前缀判断；其余两家 false） */
    fun isInjectedUserText(text: String): Boolean
    /** 终端里不显示的元消息。（原 Claude isMeta；其余 false） */
    fun hiddenFromTerminal(root: JsonObject, role: String): Boolean
    /** 压缩生成的摘要消息。（原 Claude isCompactSummary；其余 false） */
    fun isCompactSummary(root: JsonObject, role: String): Boolean

    companion object {
        fun forAgent(agent: AgentType): ConversationRecordFormat = when (agent) { … }
    }
}
internal object ClaudeConversationFormat : ConversationRecordFormat
internal object CodexConversationFormat : ConversationRecordFormat
internal object PiConversationFormat : ConversationRecordFormat
```

`CLAUDE_TRANSCRIPT_LINE_TYPES`、`CODEX_AGENTS_INSTRUCTIONS_PREFIX` 随规则搬进对应 object（若别处还在用，保留原常量、object 引用它）。

- [ ] **Step 1: 补测试钉住现状 `TranscriptMessageAgentRulesTest`**（用 `transcriptMessage(line, agent, 1000)`，fixture 手写 JSON 行）

  - `Claude 的 api-request-blob 行不算对话消息`：`{"type":"api-request-blob","message":{"role":"user","content":"hi"}}` → null；同内容 `"type":"user"` → 非 null。
  - `Claude 的 isMeta 用户消息标为终端不显示`：`hiddenFromTerminal == true`；同一行去掉 `isMeta` → false。
  - `Claude 的 isCompactSummary 用户消息标为压缩摘要`：`compactSummary == true`。
  - `Codex 只读 response_item 并丢掉开头注入的 AGENTS.md`：`{"type":"response_item","payload":{"role":"user","content":[{"type":"input_text","text":"<AGENTS 前缀>..."}]}}` → null（前缀取 `CODEX_AGENTS_INSTRUCTIONS_PREFIX` 的实际值）；普通文本 → 非 null；`"type":"event_msg"` → null。
  - `Pi 取顶层 message，不看行类型`：`{"type":"message","message":{"role":"assistant","content":[{"type":"text","text":"ok"}]}}` → 文本 `ok`。
  - `isMeta 与 isCompactSummary 只对 Claude 生效`：同样带这两个字段的 Pi、Codex 行，两个标记都为 false（各一条断言）。

- [ ] **Step 2: 运行，确认全部通过**（钉现状，替换前就该绿）

  Run: `./gradlew test --tests '*TranscriptMessageAgentRulesTest'` Expected: PASS。若某条失败，说明对现状理解错了：改测试贴合现状，并记 Ruling。

- [ ] **Step 3: 建 `TranscriptFormatSourceTest`，只写 `ConversationRecordFormat.kt` = 3、`SessionTranscript.kt` = 0 两条**

  Run: `./gradlew test --tests '*TranscriptFormatSourceTest'` Expected: FAIL（新文件不存在 / `SessionTranscript.kt` 为 6）。

- [ ] **Step 4: 建 `ConversationRecordFormat.kt`，把 `transcriptMessage` 里的四处按家规则挪进三个 object，`transcriptMessage` 改为 `val format = ConversationRecordFormat.forAgent(agentType)` 后调用它**

  调用顺序与短路保持原样（例如注入判断仍在 `role == "user"` 之后、标准化之前）。

- [ ] **Step 5: 运行两份新测试与全量**

  Run: `./gradlew test --tests '*TranscriptMessageAgentRulesTest' --tests '*TranscriptFormatSourceTest'` 然后 `./gradlew test` Expected: 全部 PASS。

- [ ] **Step 6: 提交** `git commit -m "会话正文的按家规则收进 ConversationRecordFormat，补三家特例测试"`

---

### Task 2: 对话记录格式——消息导航的树结构、结对的工具调用识别

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/session/ConversationRecordFormat.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/session/NavigationTranscriptIndex.kt:204-228`（`acceptLine`）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/PeerCoordinator.kt:1199-1209`（`isToolCallRecord`、`CODEX_TOOL_CALL`、`CODEX_RECORD_HEAD_CHARS`）
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`

**Interfaces:**
- Consumes: Task 1 的 `ConversationRecordFormat`
- Produces（加到同一接口）：

```kotlin
/** 记录是树（每行有自己的 id 与父 id）时的两个键名；线性记录（Codex）为 null。 */
val treeKeys: TreeKeys?
/** 树形记录里不参与建树、按线性接收的行类型（Pi 的 session 行）。 */
fun isLinearRecordType(type: String?): Boolean
/** 原始行是不是工具调用记录（只看字面，不解析 JSON）。 */
fun isToolCallLine(line: String): Boolean

internal data class TreeKeys(val id: String, val parent: String)
```

取值：Claude `TreeKeys("uuid","parentUuid")`、`isLinearRecordType` 恒 false、工具调用看 `"type":"tool_use"`；Pi `TreeKeys("id","parentId")`、`type == "session"` 为 true、看 `"type":"toolCall"`；Codex `treeKeys = null`、false、正则 `CODEX_TOOL_CALL` 在前 `CODEX_RECORD_HEAD_CHARS`（200）个字符里找（常量随规则搬进 Codex object）。

- [ ] **Step 1: 源码测试加 `NavigationTranscriptIndex.kt` = 0、`PeerCoordinator.kt` = 0，运行确认 FAIL**（当前 4、3）

- [ ] **Step 2: 加 `ConversationFormatFactoryTest`（放 `src/test/kotlin/com/github/izerui/imux/session/`）**

  - `三家的工具调用行识别各按本家字面`：Claude 认 `{"type":"assistant","message":{"content":[{"type":"tool_use"}]}}` 不认含 `toolCall` 的行；Pi 反之；Codex 认 `{"type":"response_item","payload":{"type":"function_call",…}}`、不认 payload 类型出现在第 200 个字符之后的行（三家各至少一条正、一条反）。
  - `三家的树键名各不相同，Codex 没有树`：三条断言。

  先运行确认 FAIL（`treeKeys` 等不存在）。

- [ ] **Step 3: 加三个成员并在三个 object 里实现；`acceptLine` 改为看 `format.treeKeys == null`（原 Codex 早退）、`keys.id/keys.parent`、`format.isLinearRecordType(type)`；`PeerCoordinator` 删掉 `isToolCallRecord`，调用处改 `ConversationRecordFormat.forAgent(agentType).isToolCallLine(line)`**

  核对读 `PeerCoordinator` 源码的结构测试（`PeerCoordinatorSourceTest`、`TerminalDecouplingSourceTest:60,76`、`IdeaMcpSupportTest:177`、`SessionGuidanceLaunchTest:147`、`PeerConversationTest:525`）是否钉了被移动的文本。

- [ ] **Step 4: 运行** `./gradlew test --tests '*ConversationFormatFactoryTest' --tests '*TranscriptFormatSourceTest' --tests '*NavigationTranscriptIndex*' --tests '*PeerConversation*'` 然后 `./gradlew test` Expected: 全部 PASS。

- [ ] **Step 5: 提交** `git commit -m "消息导航的树键名与结对的工具调用识别收进 ConversationRecordFormat"`

---

### Task 3: 汇总报告的编辑与失败提取

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/overview/report/TranscriptFacts.kt:21-99`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`

**Interfaces:**
- Produces（同文件内）：

```kotlin
internal interface ReportFactsFormat {
    /** 这一行里的编辑：(调用 id，路径)；拿不到调用 id 的为 null（Codex）。 */
    fun edits(root: JsonObject): List<Pair<String?, String>>
    /** 这一行里失败了的调用 id。 */
    fun failures(root: JsonObject): Collection<String>
    companion object { fun forAgent(agent: AgentType): ReportFactsFormat = when (agent) { … } }
}
```

Claude：`claudeEdits` / `claudeFailures`；Codex：`codexEdits(root).map { null to it }` / 空；Pi：`piEdits` / `listOfNotNull(piFailure(root))`。私有函数与常量搬进对应 object 或保持文件级私有。

- [ ] **Step 1: 源码测试加两条：`TranscriptFacts.kt` = 3（只剩工厂；当前也是 3，单靠它测不出），以及 `transcriptFacts` 函数体里点名为 0——用 `SourceCode(path).bodyAfter("internal fun transcriptFacts(", '{')` 取函数体再计数。运行确认后一条 FAIL（当前 3）**

- [ ] **Step 2: 实现接口与三个 object，`transcriptFacts` 改为 `val format = ReportFactsFormat.forAgent(agentType)`，循环里 `edits += format.edits(root); failed += format.failures(root)`**

- [ ] **Step 3: 运行** `./gradlew test --tests '*TranscriptFacts*' --tests '*TranscriptFormatSourceTest'` 然后 `./gradlew test` Expected: PASS（`TranscriptFactsTest` 12 条兜底）。

- [ ] **Step 4: 提交** `git commit -m "汇总报告的编辑与失败提取按家收进 ReportFactsFormat"`

---

### Task 4: Token 账本的行解析

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/session/TokenUsageLedger.kt:66-147,238-251`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TokenUsageLedgerTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`

**Interfaces:**
- Produces（同文件内）：

```kotlin
internal interface TokenUsageFormat {
    /** 可能含用量的行的字面特征，先按它筛（原 Codex token_count，其余 usage）。 */
    val lineMarker: String
    /** 每个文件一个解析器；[previousTotal] 是上次增量读留下的累计值（只有 Codex 用）。 */
    fun parser(previousTotal: Long?): TokenUsageLineParser
    companion object { fun forAgent(agent: AgentType): TokenUsageFormat = when (agent) { … } }
}
internal interface TokenUsageLineParser {
    fun parse(line: String): TokenRecord?
    /** 读到这里的累计值，存回 FileState 供下次续接；不需要的返回 null。 */
    val lastTotal: Long?
}
```

`CodexTokenParser` 实现 `TokenUsageLineParser`（类名与现有测试保持）；Claude、Pi 用包住 `TokenLineParsers::claude/pi` 的无状态解析器，`lastTotal = null`。`FileState` 的 `codexTotal` 字段名不改，写入 `parser.lastTotal`。

- [ ] **Step 1: 加测试 `Codex 分两次增量读时用上次的累计值认出重复事件`**（若 `TokenUsageLedgerTest` 已有等价用例，改为在源码测试与本步注明并跳过）：同一份 Codex fixture，先只写前一半行 `scan`，再追加后一半 `scan`，记录总数与一次写完后 `scan` 的总数相同。运行确认 PASS（钉现状）。

- [ ] **Step 2: 源码测试加 `TokenUsageLedger.kt` = 6，确认 FAIL**（当前 7）

- [ ] **Step 3: 实现，`scan` 里用 `val format = TokenUsageFormat.forAgent(agent); val parser = format.parser(resume?.codexTotal)`，`readLines(..., format.lineMarker) { parser.parse(it)?.let(added::add) }`，`FileState(..., parser.lastTotal)`**

- [ ] **Step 4: 运行** `./gradlew test --tests '*TokenUsage*' --tests '*TranscriptFormatSourceTest'` 然后 `./gradlew test` Expected: PASS。

- [ ] **Step 5: 提交** `git commit -m "Token 账本的行解析按家收进 TokenUsageFormat"`

---

### Task 5: 缓存估算账本

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/session/PromptCacheEstimate.kt:160-381`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/PromptCacheEstimateTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`

**Interfaces:**
- Produces（同文件内，`CacheRequest` 仍是文件私有）：

```kotlin
private interface CacheRecordFormat {
    fun newState(): CacheFormatState
    /** 已解析出时间的一行是不是一次请求（原 requestOf 里按家的那段）。 */
    fun requestOf(row: JsonObject, time: Instant): CacheRequest?
    companion object { fun forAgent(agent: AgentType): CacheRecordFormat = when (agent) { … } }
}
private interface CacheFormatState {
    fun copy(): CacheFormatState
    /** 本家自己消费的行（Codex turn_context、Claude compact_boundary）；返回 true 表示已处理、不再当请求读。 */
    fun consume(row: JsonObject): Boolean
    /** 认出一次新请求时（原 lastModel = turnModel）。 */
    fun onNewRequest()
    fun updateContext(row: JsonObject)
    /** 不为 null 时取代按请求档位推算的保留时长（Codex 按模型）。 */
    fun ttlOverride(): Duration?
    /** 不为 null 时取代请求自带的来源（Codex 的 openai/模型名）。 */
    fun sourceOverride(): String?
    /** [fraction] 由账本传入（`contextFraction(agent, …)`），本家只负责取用量与窗口。 */
    fun context(transcript: Path, fraction: (used: Long, window: Long) -> Double?): Double?
}
```

状态归属：Claude 持 `contextTokens`、`contextModel`、`contextCwd`、`compactedTokens`；Codex 持 `lastModel`、`turnModel`、`contextTokens`、`codexWindow`；Pi 无状态（`context` 返回 null）。`CacheLedger` 保留 `last`、`runSource`、`runTier` 与一个 `state`；`copy()` 复制这三项并 `state.copy()`。`accept` 顺序不变：字面筛 → 解析 → `state.consume(row)` 为真即返回 → 解析时间 → `format.requestOf` → 档位 → 新请求时 `last = request; state.onNewRequest()` → `state.updateContext(row)`。`estimate()`：`ttl = state.ttlOverride() ?: (原两条分支)`，`source = state.sourceOverride() ?: request.source`。

`CacheLedger.context(transcript)` 改为 `state.context(transcript) { used, window -> contextFraction(agent, used, window) }`，这样本家实现里不出现 `AgentType.CLAUDE`。`CacheLedger(agent)` 构造签名不变（`CacheLedgers`、`PromptCacheReminder` 照旧传 agent）。

- [ ] **Step 1: 加测试 `每家的账本读到一半复制后接着读，与一次读完结果相同`**：用 `PromptCacheEstimateTest` 里已有的三家 fixture 行，`CacheLedger(agent)` 喂一半、`copy()`、再喂剩下的，`estimate()` 与 `context(path)` 都与一次喂完的账本相等；三家各一条断言。运行确认 PASS（钉现状）。

- [ ] **Step 2: 源码测试加 `PromptCacheEstimate.kt` = 3，确认 FAIL**（当前 15）

- [ ] **Step 3: 按上面的接口与顺序实现**

- [ ] **Step 4: 运行** `./gradlew test --tests '*PromptCache*' --tests '*TranscriptFormatSourceTest'` 然后 `./gradlew test` Expected: PASS（`PromptCacheEstimateTest` 35、`PromptCacheReminderTest` 37 兜底）。

- [ ] **Step 5: 提交** `git commit -m "缓存估算账本的按家规则与状态收进 CacheRecordFormat"`

---

### Task 6: 用量统计

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/session/SessionUsage.kt:43-330`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoCapabilities.kt:26`
- Modify: `src/test/kotlin/com/github/izerui/imux/session/TranscriptFormatSourceTest.kt`
- Modify: `src/test/kotlin/com/github/izerui/imux/model/CapabilityCallSitesSourceTest.kt`（`SessionInfoCapabilities.kt` 1 → 0）

**Interfaces:**
- Produces（同文件内）：

```kotlin
internal interface UsageFormat {
    /** 「最近一次请求 ÷ 窗口」按这一家 CLI 界面的算法（原 contextFraction 里的 Codex 基线分支）。 */
    fun contextFraction(used: Long, window: Long): Double?
    /** 记录里不写窗口时补上（原 Claude 的 claudeSessionWindow）；不需要时原样返回。 */
    fun withSessionWindow(usage: SessionUsage, transcript: Path): SessionUsage
    /** 子代理记录文件，按本家布局逐个交给 [add]（原 withSubagentCalls 里的 when）。 */
    fun forEachSubagentFile(transcript: Path, main: SessionUsage, add: (Path) -> SessionUsage?)
    /** 解析一行（已确认是 JSON 对象），把结果累加进 [acc]。 */
    fun accept(row: JsonObject, acc: UsageAccumulator)
    /** 统计 Skill 调用次数（只有 Claude；为 false 时 SessionUsage.skillCalls 为 null）。 */
    val countsSkillCalls: Boolean
    /** 会话信息「工具」页里不列出的工具名（Claude 的 Skill 已单独成页）。 */
    val hiddenToolNames: Set<String>
    companion object { fun forAgent(agent: AgentType): UsageFormat = when (agent) { … } }
}
```

- `contextFraction(agent, used, window)` 保留原签名（调用方 `SessionInfoTool:83`、`PromptCacheEstimate` 不改），内部转调 `UsageFormat.forAgent(agent).contextFraction(used, window)`；`window <= 0` 返回 null 的公共前置留在外层。
- `UsageAccumulator`：把 `parseUsage` 里十几个 `var`/map 与 `countCall` 闭包收成一个类；`countCall(call: JsonObject, sidechain: Boolean, callIdKey: String, mcpNamespace: Boolean, skillTool: String?)` 参数化原来的三处按家差异（Codex `call_id` + namespace；Claude `id` + `"Skill"`；Pi `id`）。`build(previousIds)` 产出 `SessionUsage`，`skillCalls` 按 `countsSkillCalls`。
- 共用的助手回复段（原 :293-323）提成**一份** `acceptAssistantRow(row, acc, rowType: String, callType: String, callIdKey: String, skillTool: String?, requestTokens: (JsonObject) -> Long?, contextTokens: (JsonObject, Long) -> Long)`，Claude 传 `"assistant"`/`"tool_use"`/`::claudeRequestTokens`/`claudeContextTokens(it) ?: count`，Pi 传 `"message"`/`"toolCall"`/`totalTokens`/`count`。
- Codex 的整块（原 :228-271）原样进 Codex object；Claude 的 `attachment`/`skill_listing` 与 `compact_boundary` 进 Claude object，随后调用 `acceptAssistantRow`。
- `SessionInfoCapabilities.kt:26` 改为 `.filterNot { it in UsageFormat.forAgent(agent).hiddenToolNames }`。

- [ ] **Step 1: 源码测试加 `SessionUsage.kt` = 3、`SessionInfoCapabilities.kt` = 0；`CapabilityCallSitesSourceTest` 里 `SessionInfoCapabilities.kt` 改为 0；运行确认 FAIL**（当前 15、1）

- [ ] **Step 2: 加测试 `三家的会话信息工具页只对 Claude 隐去 Skill`**：`UsageFormat.forAgent(CLAUDE).hiddenToolNames == setOf("Skill")`，Codex、Pi 为空集，各一条。确认 FAIL（接口不存在）。

- [ ] **Step 3: 按上面的接口实现；先搬 Codex 整块并跑 `SessionUsageTest`，再搬 Claude/Pi 共用段并再跑一次**

- [ ] **Step 4: 运行** `./gradlew test --tests '*SessionUsage*' --tests '*ClaudeContextWindow*' --tests '*SessionInfo*' --tests '*PromptCache*' --tests '*TranscriptFormatSourceTest' --tests '*CapabilityCallSitesSourceTest'` 然后 `./gradlew test` Expected: 全部 PASS。

- [ ] **Step 5: 提交** `git commit -m "用量统计的按家规则收进 UsageFormat，共用助手回复段保留一份"`

---

### Task 7: 收尾——文档与插件验证

**Files:**
- Modify: `docs/superpowers/specs/2026-12-16-agent-adapter-and-freehand-design.md`（5.4 表：标题生成、结对进度、一次性事件解析移到阶段三；`SessionTranscript` 已有间接测试；`tokenUsageRoots` 归阶段四）
- Modify: `AGENTS.md`（"三个 CLI"一条补："各家记录格式的差异在各用途的 `XxxFormat.forAgent` 里，新增读记录逻辑时加到对应 Format，不在上层按家分支。"）

- [ ] **Step 1: 改两份文档**

- [ ] **Step 2: 全量测试与插件验证**

  Run: `./gradlew test` 然后 `./gradlew verifyPlugin` Expected: 全部 PASS；`.verify/ides/` 每个 IDE 均 Compatible。

- [ ] **Step 3: 提交** `git commit -m "阶段二收尾：设计文档与 AGENTS.md 同步记录格式的归属"`

## 阶段二交付检查（按 AGENTS.md）

- 入口、说话触发、手机桥接、多语言、宣传：只搬读记录的代码，用户可见行为不变，**不涉及**。
- 三个 CLI：行为不变由现有测试 + 新增的钉现状测试保证。
- 三个平台：不涉及进程与命令拼接；读文件路径逻辑不改，**不涉及**。
- 有进就有出：无新开关，**不涉及**。
