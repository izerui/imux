# 进度提醒实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** AI 在该报进度的时刻（刚开工、后台/子任务返回、久未上报）自动收到一句「上报一下当前工作进度」，不需要人介入、不弹确认；进度条在两次上报之间显示实际动作、进度线平滑过渡。

**Architecture:** 新增纯逻辑 `ProgressNudgePolicy` 决定「此刻要不要提醒」，按会话挂在 `TurnProgressStore` 里，复用它已有的轮次开始/上报/结束信号。Claude 通过已注入的 http 钩子（新增 PostToolUse 等事件）以 `additionalContext` 送达；Pi 的 `pi-imux-mcp.js` 在工具结束时问插件同一个钩子入口，把回答在下一次 `context` 里临时附加；Codex 不提醒，只拿到界面改进。

**Tech Stack:** Kotlin、IntelliJ Platform 262、Gson 流式读、Netty 内置服务器、Swing（`javax.swing.Timer`）、Node ESM（Pi 扩展）、JUnit 4。

**Spec:** `docs/superpowers/specs/2026-12-03-progress-nudge-design.md`

## Global Constraints

- 提醒文字固定一句：中文 `[imux] 上报一下当前工作进度（report_progress）。`，英文 `[imux] Report your current work progress (report_progress).`；语言随 `ImuxSettings.language.isChinese()`。不附带任何其他事实或说明。
- 阈值（常量集中在 `ProgressNudgePolicy` 伴生对象）：开工 2 次；久未上报 ≥ 15 次且 ≥ 180 000 ms；两次提醒间隔 ≥ 6 次且 ≥ 90 000 ms；每轮开工最多 1 次、久未上报最多 2 次、总共最多 3 次。
- 出错的工具调用（Claude `PostToolUseFailure`、Pi `isError`）只计数不提醒；`AskUserQuestion`、`ExitPlanMode` 之后不提醒；工具名含 `report_progress` 的调用不计数。
- 子代理的工具调用（Claude 钩子带 `agent_id`、Pi 带 `parentToolCallId`）不计数、不提醒。
- 设置开关 `progressNudgeEnabled` 默认 `true`；关闭后钩子照常计数和更新界面动作，但一律不返回提醒。
- 任何异常、超时一律当作不提醒，钩子必须回 `{}` 而不是报错。
- Codex 不注入任何内容到 AI 上下文。
- 「刚才：<动作>」：距上次上报（未报过则距本轮开始）≥ 45 000 ms 后的工具动作才显示；动作文字最长 80 字符；AI 再上报时消失。
- 进度线动画约 600 ms；`JBAnimator`/`Animation` 在 262 上是 `@ApiStatus.Experimental`，**不用**，改用 `javax.swing.Timer`（理由写进注释）。
- 用户可见文案同步 `src/main/resources/messages/` 下全部 10 个文件。
- 只用 JUnit 4，测试方法中文反引号命名；读源文件做结构断言的测试复用 `SourceCode`，被读文件声明进 `tasks.test` 的 `inputs`。
- 平台 262+，不加旧版兼容。

## Review Focus

1. **Claude 记录里的提醒被当成正文转发**：Claude 把 `additionalContext` 记成 `{"type":"attachment","attachment":{"type":"hook_additional_context",…}}`。手机桥接、朗读、会话报告不得把它当成用户或助手消息。→ Task 5 加解码器测试。
2. **钩子正文很大或字段类型异常**（Edit/Write 的 `tool_response` 带整份文件；`tool_input.description` 不是字符串或超长）：只能少一项信息，不能让整个钩子 400。→ Task 5 加解析测试。
3. **一轮没有收到开始信号就有工具完成**（恢复会话、后台通知自己开启的一轮）：策略要自行从这次工具完成开始算，而不是永远不提醒或沿用上一轮的计数。→ Task 1 加测试。
4. **Pi 插件端点超时或不可达**：扩展不能卡住 Pi、不能抛错、不能把旧提醒带进后续请求。→ Task 6 加测试。
5. **一轮快速跑完又开新一轮**：上一轮的「已提醒次数」「后台返回」不能带进新一轮。→ Task 2 加测试。

---

### Task 1: 提醒策略 `ProgressNudgePolicy`

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/progress/ProgressNudgePolicy.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/progress/ProgressNudgePolicyTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  internal enum class NudgeReason { START, BACKGROUND, STALE }
  internal class ProgressNudgePolicy {
      fun turnStarted(at: Long)
      fun reported(at: Long)
      fun backgroundReturned()
      fun turnEnded()
      /** 主会话一次工具调用完成；返回非 null 表示此刻应提醒（并已计入本轮次数）。 */
      fun toolCompleted(tool: String, failed: Boolean, at: Long): NudgeReason?
      companion object { START_AFTER_TOOLS = 2; STALE_TOOLS = 15; STALE_MILLIS = 180_000L; GAP_TOOLS = 6; GAP_MILLIS = 90_000L; MAX_START = 1; MAX_STALE = 2; MAX_PER_TURN = 3; WAIT_FOR_USER_TOOLS = setOf("AskUserQuestion", "ExitPlanMode") }
  }
  ```

规则（设计第 1 节）：
- 「距上次上报」计数（工具次数、起点时间、是否有后台返回及其后的工具次数）在 `reported` 时清零；本轮未报过时从本轮开始算。
- 「距上次提醒」计数在提醒时清零，`reported` 时也清零（清零后视同本轮尚未提醒，不看间隔条件）。
- 本轮已提醒次数（总数、START、STALE 分别计）只在 `turnStarted`/`turnEnded` 时清零。
- 未收到 `turnStarted` 就来了 `toolCompleted`（或 `turnEnded` 之后）：以这次的 `at` 作为本轮开始。
- 判定顺序 START > BACKGROUND > STALE；任一条件满足且过节流即返回。
- `failed` 或工具在 `WAIT_FOR_USER_TOOLS` 中：计数，但返回 null。工具名包含 `report_progress`：不计数，返回 null。
- BACKGROUND：`backgroundReturned` 之后又完成 ≥ 1 次工具调用。

- [ ] **Step 1: 写失败测试**（`at` 用毫秒常量，不用真实时钟）

```kotlin
@Test fun `开工第二次工具完成时提醒一次之后不再以开工提醒`()      // 1 次 → null；2 次 → START；再 20 次 / 10 分钟内不再出现 START
@Test fun `本轮已上报过就不做开工提醒`()                           // turnStarted, reported, 2 次工具 → 都是 null
@Test fun `久未上报要次数和时长同时满足`()                         // 15 次在 60 秒内 → null；第 15 次在 180 秒时 → STALE
@Test fun `久未上报每轮最多两次`()                                  // 持续不报，间隔都满足 → 恰好 2 次 STALE
@Test fun `每轮总共最多三次`()                                      // START + BACKGROUND + STALE ×2 的场景 → 恰好 3 次非 null
@Test fun `两次提醒之间至少隔六次且九十秒`()                       // 提醒后第 5 次（已过 100 秒）→ null；第 6 次但只过 60 秒 → null
@Test fun `后台返回后再完成一次工具调用时提醒`()                   // backgroundReturned 后下一次成功工具 → BACKGROUND
@Test fun `上报清除待提醒的后台返回`()                             // backgroundReturned, reported, 工具 → null
@Test fun `出错的工具调用只计数不提醒`()                           // 第 2 次 failed=true → null；第 3 次成功 → START
@Test fun `向用户提问和退出计划模式之后不提醒`()                   // 第 2 次是 AskUserQuestion → null；ExitPlanMode 同样断言
@Test fun `上报进度工具本身不计数`()                               // mcp__imux_session__report_progress + 1 次普通工具 → null（只算 1 次）
@Test fun `没有开始信号时从第一次工具完成算起`()                   // 不调 turnStarted，直接 2 次工具 → START
@Test fun `本轮结束后计数与次数全部清零`()                         // 用满 3 次 → turnEnded → turnStarted → 2 次工具 → START
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*ProgressNudgePolicyTest*'`，预期编译失败（类不存在）。
- [ ] **Step 3: 实现 `ProgressNudgePolicy`**，纯类，无 IO、无锁（由 Task 2 的 store 加锁调用）。
- [ ] **Step 4: 运行确认通过** — 同上命令，全部 PASS。
- [ ] **Step 5: 提交** — `git commit -m "feat(progress): 进度提醒策略（开工、后台返回、久未上报，严格节流）"`

---

### Task 2: store 接入策略与「刚才的动作」

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/progress/ProgressRecord.kt`（`ProgressSnapshot` 加字段，`ProgressRecord` 加方法）
- Modify: `src/main/kotlin/com/github/izerui/imux/progress/TurnProgressStore.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/progress/ProgressAction.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/progress/ProgressNudgeStoreTest.kt`

**Interfaces:**
- Consumes: Task 1 `ProgressNudgePolicy`, `NudgeReason`。
- Produces:
  ```kotlin
  // ProgressSnapshot 新字段（默认 null）
  val recentAction: String? = null
  // ProgressRecord
  fun toolActivity(action: String, at: Long = clock())   // value.active 时，距 reportedAt ?: startedAt ≥ RECENT_ACTION_AFTER_MILLIS(45_000) 才写入
  // TurnProgressStore
  fun toolCompleted(sessionId: String, tool: String, failed: Boolean, action: String, at: Long = System.currentTimeMillis()): NudgeReason?
  fun backgroundReturned(sessionId: String)
  // ProgressAction.kt
  internal fun progressActionLabel(tool: String, description: String?): String
  ```

要点：
- `TurnProgressStore` 在同一把锁里维护 `nudges: MutableMap<String, ProgressNudgePolicy>`：`start` 被接受时 `turnStarted(at)`；`report` 被接受时 `reported(now)`；`update` 前后比较 `snapshot().active`，由 true 变 false 时 `turnEnded()`；`forget` 时移除。
- `toolCompleted` 先 `record.toolActivity(action, at)` 写状态流，再返回 `policy.toolCompleted(tool, failed, at)`。
- `ProgressRecord.report` 产生的快照 `recentAction = null`；`start` 产生新快照自然为 null。
- `progressActionLabel`：`description` 非空白 → 去首尾空白后截 80；否则工具名以 `mcp__` 开头取最后一个 `__` 之后；最后截 80。

- [ ] **Step 1: 写失败测试**

```kotlin
@Test fun `开工后的第二次工具完成由store返回开工提醒`()
@Test fun `上报后store不再返回开工提醒`()
@Test fun `一轮结束再开新一轮时上一轮的提醒次数不带入`()           // 用满 3 次 → observe(active=false, endReason=NORMAL) → start → 2 次 → START
@Test fun `forget后同一会话从头计数`()
@Test fun `距上次上报超过四十五秒的工具动作写入快照`()             // report at t, toolCompleted at t+46_000 → snapshot.recentAction == "Read"
@Test fun `四十五秒内的工具动作不写入快照`()                       // t+10_000 → null
@Test fun `再次上报清掉刚才的动作`()
@Test fun `动作标签优先用说明并且限长八十`()                       // ("Bash","运行测试") → "运行测试"；("mcp__idea__lint_files",null) → "lint_files"；201 字说明 → 长度 80
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*ProgressNudgeStoreTest*'`
- [ ] **Step 3: 实现上述接口**
- [ ] **Step 4: 运行本测试与原有进度测试** — `./gradlew test --tests 'com.github.izerui.imux.progress.*'`，全部 PASS（原有 `ProgressRecordTest`、`TurnProgressStoreStateTest` 不得回退）。
- [ ] **Step 5: 提交** — `feat(progress): store 按会话挂提醒策略并记录刚才的动作`

---

### Task 3: 进度条文字「刚才：<动作>」与提醒文字、设置开关

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/SessionProgressNotice.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/progress/ProgressNudgeText.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ImuxSettings.kt`（`State` 加 `var progressNudgeEnabled: Boolean by property(true)`，附 KDoc）
- Modify: `src/main/kotlin/com/github/izerui/imux/settings/ImuxSettingsConfigurable.kt`（在 `settings.group.reply.style` 组里、plain reply 之后加一行 checkBox + comment）
- Modify: `src/main/resources/messages/ImuxBundle*.properties`（10 个）
- Test: `src/test/kotlin/com/github/izerui/imux/terminal/SessionProgressNoticeTest.kt`（追加）、`src/test/kotlin/com/github/izerui/imux/progress/ProgressNudgeTextTest.kt`

**Interfaces:**
- Consumes: Task 2 `ProgressSnapshot.recentAction`。
- Produces:
  ```kotlin
  internal fun progressNudgeText(chinese: Boolean): String
  internal const val PROGRESS_NUDGE_MARK = "[imux]"
  ImuxSettings.State.progressNudgeEnabled: Boolean
  ```
- 新消息键：`progress.recent`（zh_CN `刚才：{0}`，en `Just now: {0}`，其余 8 种按语言翻译）、`settings.progress.nudge.enable`（zh_CN `在该上报进度的时刻提醒 AI`，en `Remind the AI to report progress at the right moments`）、`settings.progress.nudge.comment`（zh_CN `刚开工、后台任务返回或很久没报时，悄悄提醒 AI 一句「上报一下当前工作进度」；对话里不显示。Codex 不支持。`，en 对应译文）。

`sessionProgressNotice` 文本改为 `listOfNotNull(stateWithPercent, progress?.message, snapshot.recentAction?.let { message("progress.recent", it) }).joinToString(" · ")`。

- [ ] **Step 1: 写失败测试**

```kotlin
// SessionProgressNoticeTest
@Test fun `久未上报时进度条在说明后追加刚才的动作`()     // snapshot(progress=35/"读代码", recentAction="运行测试") → text 以 "· " + message("progress.recent","运行测试") 结尾
@Test fun `没有刚才的动作时文字与原来一致`()
// ProgressNudgeTextTest
@Test fun `提醒文字中英文各是固定一句`()                 // assertEquals 两个常量全文
// ImuxBundleTest 已有的键齐全校验会覆盖 10 种语言；运行它即可
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*SessionProgressNoticeTest*' --tests '*ProgressNudgeTextTest*'`
- [ ] **Step 3: 实现文字、设置项、10 个语言文件**
- [ ] **Step 4: 运行** — `./gradlew test --tests '*SessionProgressNotice*' --tests '*ProgressNudgeText*' --tests '*ImuxBundleTest*'`，PASS。
- [ ] **Step 5: 提交** — `feat(progress): 进度条显示刚才的动作，新增「在该上报进度的时刻提醒 AI」开关`

---

### Task 4: 进度线平滑过渡

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/SessionProgressBar.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/terminal/SessionProgressBarTest.kt`

**Interfaces:**
- Produces: `internal fun progressLineFraction(from: Double, to: Double, elapsedMillis: Long, durationMillis: Long = 600): Double`（ease-out cubic：`from + (to - from) * (1 - (1 - t)^3)`，`t = elapsed/duration` 夹在 0..1）。

做法：进度条内保存 `shown`（0..1），对 `model` 加 `ChangeListener`：目标变大时从当前 `shown` 起开一个 `javax.swing.Timer`（约 16 ms 一帧）按 `progressLineFraction` 推进并 `repaint()`，到点停表；目标变小或从不确定变确定时直接跳到目标。`paintChildren` 用 `shown` 代替 `percentComplete`。计时器在组件 `removeNotify` 时停止。注释写明：平台 `JBAnimator`/`Animation` 在 262 为 `@ApiStatus.Experimental`，直接引用会被插件验证器报出，故用 Swing Timer；生命周期随组件。

- [ ] **Step 1: 写失败测试**

```kotlin
@Test fun `进度线在六百毫秒内从旧值过渡到新值`()   // (0.05,0.8,0)=0.05；(…,600)=0.8；(…,300) 严格介于两者且 > 线性中点
@Test fun `超出时长或负时长时夹在两端`()           // elapsed=-5 → from；elapsed=10_000 → to
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*SessionProgressBarTest*'`
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过，并跑 `*TerminalNoticeOverlay*`** 确认未回退。
- [ ] **Step 5: 提交** — `feat(progress): 进度线平滑过渡到新百分比`

---

### Task 5: Claude Code 送达

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/mcp/PeerLaunchContributor.kt`（`progressHookSettings` 事件列表）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/mcp/PeerMcpHandler.kt`（`readProgressHook`）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/mcp/PeerMcpProtocol.kt`（`PeerToolsBackend`、`receive`）
- Modify: `src/main/kotlin/com/github/izerui/imux/peer/mcp/PeerMcpService.kt`（实现新后端方法）
- Test: `src/test/kotlin/com/github/izerui/imux/peer/mcp/PeerMcpProtocolTest.kt`（改/追加）、`src/test/kotlin/com/github/izerui/imux/bridge/transcript/`下已有 Claude 解码器测试文件（追加一条）

**Interfaces:**
- Consumes: Task 2 `TurnProgressStore.toolCompleted/backgroundReturned`、`progressActionLabel`；Task 3 `progressNudgeText`、`progressNudgeEnabled`。
- Produces:
  ```kotlin
  // PeerToolsBackend 新增（默认实现：返回 null / Unit）
  suspend fun toolCompleted(tool: String, failed: Boolean, description: String?): String? = null   // 返回要送给 AI 的提醒文字
  suspend fun backgroundReturned() = Unit
  ```

要点：
- `progressHookSettings` 事件改为 `UserPromptSubmit, Stop, StopFailure, PostToolUse, PostToolUseFailure, SubagentStop`，其余字段不变（timeout 1）。
- `readProgressHook` 额外接受 `tool_name`（字符串，≤256，超长或非字符串时**跳过该字段**而不是失败）；`tool_input` 为对象时只取其中字符串 `description` 截 80 存为 `tool_description`，其余跳过；`tool_input` 不是对象时跳过。原有三个字段的严格校验保持不变。
- `receive`：
  - `PostToolUse`：`agent_id` 为空且有 `tool_name` → `backend.toolCompleted(tool, false, desc)`；返回非空则回 `{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":<文字>}}`，否则 `{}`。
  - `PostToolUseFailure`：同上但 `failed=true`，一律回 `{}`。
  - `SubagentStop`：`backend.backgroundReturned()`，回 `{}`（它本身总带 `agent_id`，不按 `agent_id` 过滤）。
  - 后端抛出任何异常 → 回 `{}`。
- `PeerMcpService` 后端：按 `tabId` 找 key（同 `lifecycle`），调用 store；`toolCompleted` 只在 `progressNudgeEnabled` 且 store 返回非 null 时返回 `progressNudgeText(ImuxSettings.getInstance().language.isChinese())`。`agentType` 不限 Claude（Task 6 的 Pi 走同一入口）；Codex 不会调到这里。

- [ ] **Step 1: 写失败测试**

```kotlin
// PeerMcpProtocolTest
@Test fun `进度钩子配置沿用会话凭证并保持短超时`()     // 改：keySet == 六个事件
@Test fun `主会话工具完成且后端要提醒时以附加上下文回复`()   // reply == {"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"X"}}
@Test fun `后端不提醒时工具完成钩子回空对象`()
@Test fun `子代理的工具完成钩子不调用后端`()             // 带 agent_id → 后端调用计数 0，reply {}
@Test fun `工具出错钩子以出错身份计数且回空对象`()       // 后端收到 failed=true；即使后端返回文字 reply 仍为 {}
@Test fun `子任务结束钩子记为后台返回`()
@Test fun `后端抛错时钩子回空对象`()
@Test fun `工具完成钩子只读出工具名与说明`()            // readProgressHook 读含大 tool_response 与 tool_input{command,description} 的正文 → keySet ⊆ {hook_event_name,session_id,agent_id,tool_name,tool_description}
@Test fun `说明不是字符串或工具名超长时只丢该字段`()    // 不抛，缺 tool_description / tool_name
// Claude 解码器测试
@Test fun `钩子附加上下文记录不解成任何会话事件`()      // 解码 {"type":"attachment","attachment":{"type":"hook_additional_context","content":["[imux] 上报一下当前工作进度（report_progress）。"]},…} → emptyList()
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*PeerMcpProtocolTest*' --tests '*TranscriptDecoder*'`
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过**，再跑 `--tests 'com.github.izerui.imux.peer.*' --tests 'com.github.izerui.imux.bridge.*'`。
- [ ] **Step 5: 提交** — `feat(progress): Claude Code 在该报时刻经钩子收到进度提醒`

---

### Task 6: Pi 送达

**Files:**
- Modify: `src/main/js/pi-imux-mcp.js`
- Test: `src/test/kotlin/com/github/izerui/imux/terminal/PiPluginMcpBehaviorTest.kt`（追加；测试脚手架里 `api.on` 已记录 handlers，需给 `globalThis.fetch` 注入假实现）

**Interfaces:**
- Consumes: Task 5 的钩子入口 `${IMUX_SESSION_URL}?progress-hook`，请求体 `{"hook_event_name":"PostToolUse"|"PostToolUseFailure","tool_name":<名>}`，回复里的 `hookSpecificOutput.additionalContext`。

要点：
- 仅当 `state.imux_session` 存在且 `typeof pi.on === "function"` 时注册；每次加载都注册（与现有引导词钩子一致）。待送提醒存在 `state.pendingNudge`。
- `tool_execution_end`：有 `parentToolCallId` 直接返回；否则**不 await** 地发起 `fetch`（headers：`Authorization: Bearer <token>`、`Content-Type: application/json`、`Accept: application/json, text/event-stream`；`signal: AbortSignal.timeout(300)`），成功且 `additionalContext` 是非空字符串时写入 `state.pendingNudge`；所有错误吞掉。
- `context`：有 `pendingNudge` 时取出并清空，返回 `{ messages: [...event.messages, { role: "user", content: [{ type: "text", text }], timestamp: Date.now() }] }`；没有时返回 `undefined`（不改动消息，保住缓存前缀）。
- 不用 `tool_result` 改写、不用 `sendMessage`/自定义消息（会写进会话文件）。

- [ ] **Step 1: 写失败测试**

```kotlin
@Test fun `主会话工具结束后下一次请求临时附加提醒且只附加一次`()   // 假 fetch 回 additionalContext="N"；触发 tool_execution_end → 等微任务 → 第一次 context 返回末尾 text=="N"，第二次 context 返回 undefined；断言 fetch 收到的 url 以 ?progress-hook 结尾、body.hook_event_name=="PostToolUse"、Authorization=="Bearer session-token"
@Test fun `出错的工具以出错事件上报`()                              // isError:true → body.hook_event_name=="PostToolUseFailure"
@Test fun `嵌套工具调用不上报`()                                    // parentToolCallId 有值 → fetch 调用 0 次
@Test fun `插件不可达时不抛错也不附加`()                            // 假 fetch reject → context 返回 undefined，进程退出码 0
@Test fun `没有会话服务凭证时不注册进度钩子`()                      // 只有手机凭证 → handlers 中无 tool_execution_end 与 context
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*PiPluginMcpBehaviorTest*'`
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过**（原有用例中 `hooks` 计数断言按新注册数调整并在用例里说明原因）。
- [ ] **Step 5: 提交** — `feat(progress): Pi 在下一次请求里临时附加进度提醒，不写进会话记录`

---

### Task 7: Codex 的「刚才的动作」与三端结论注释

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/turn/TurnSignalParser.kt`（`TurnParseResult` 加 `lastTool: String? = null`，仅 Codex 填）
- Modify: `src/main/kotlin/com/github/izerui/imux/turn/TurnWatcher.kt`（保存每会话最近一次工具名，提供 `fun takeProgressTool(sessionId: String): String?`，取后清除）
- Modify: `src/main/kotlin/com/github/izerui/imux/monitor/SessionMonitor.kt`（`progress.observe(...)` 之后：`watcher.takeProgressTool(sessionId)?.let { progress.toolCompleted(sessionId, it, false, progressActionLabel(it, null), sampledAt) }`，返回值丢弃）
- Modify: `src/main/kotlin/com/github/izerui/imux/agent/AgentCommand.kt` 或 `TurnSignalParser.kt` 的能力说明注释：写明三端结论——Claude 经 `--settings` http 钩子 `additionalContext`；Pi 经扩展 `context` 临时附加；**Codex 不做进度提醒：外部钩子需用户信任，违反「不弹确认」**，只做界面动作与平滑。
- Test: `src/test/kotlin/com/github/izerui/imux/turn/TurnSignalParserTest.kt`（追加）

规则：Codex 行 `type == "response_item"` 且 `payload.type` 以 `_call` 结尾时，工具名取 `payload.name`，没有则取 `payload.type` 去掉 `_call`；批内取最后一个。正文里出现这些字样不算（只认顶层字段，沿用 `JsonLineScanner`）。

- [ ] **Step 1: 写失败测试**

```kotlin
@Test fun `Codex 记录里最近一次函数调用名作为刚才的工具`()   // function_call name=shell 后接 custom_tool_call name=apply_patch → lastTool=="apply_patch"
@Test fun `Codex 无名调用用类型名`()                        // web_search_call → "web_search"
@Test fun `Claude 与 Pi 的解析不产出工具名`()               // 各喂一行带 tool_use 的记录 → lastTool == null（两条独立断言）
```

- [ ] **Step 2: 运行确认失败** — `./gradlew test --tests '*TurnSignalParserTest*'`
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行** `--tests 'com.github.izerui.imux.turn.*' --tests 'com.github.izerui.imux.monitor.*'`，PASS。
- [ ] **Step 5: 提交** — `feat(progress): Codex 进度条显示刚才的动作；写明三端提醒结论`

---

### Task 8: 文档、整体验证与真机验收

**Files:**
- Modify: `docs/guide.md`「本轮进度」一节：新增提醒说明（何时提醒、一句固定文字、对话里不显示、设置开关、Codex 不支持及原因、Claude 详细记录视图 Ctrl+O 可能看到这一行）；「刚才：动作」与平滑过渡；更新后需新开会话加载新钩子/扩展。
- Modify: `README.md`（若有进度功能描述则同步一句）
- Modify: `docs/superpowers/specs/2026-12-03-progress-nudge-design.md`：补「Claude 后台命令（非子任务）结束没有钩子，第一版「后台返回」只认 SubagentStop，后台命令的空档由久未上报兜底」；第 3 节动画改为 Swing Timer 的理由。

- [ ] **Step 1: 全量构建与测试** — `./gradlew test buildPlugin`，退出码 0。
- [ ] **Step 2: IDE 检查** — 对本计划改动的全部 Kotlin 文件跑 `lint_files`，无新增错误。
- [ ] **Step 3: 插件验证** — `./gradlew verifyPlugin`，无 Critical（确认没引入 Experimental API）。
- [ ] **Step 4: 真机验收（需新开会话）** — Claude Code 与 Pi 各跑一个 ≥ 20 次工具调用、含一个子任务的任务：
  - 对话里看不到提醒；Claude 会话记录里出现 `hook_additional_context` 附件；Pi 会话文件里**没有**提醒文字（`grep` 会话 jsonl 为 0 条）。
  - AI 不在回复里提及提醒；手机桥接未收到提醒。
  - 超过 45 秒未报时进度条出现「刚才：…」，上报后消失；进度线平滑移动。
  - 关闭开关后再跑，钩子仍回 `{}`、没有新提醒。
  - Codex 跑一轮：进度条显示刚才的动作，无提醒。
  - 任何一项不符，记录现象，不得宣称完成。
- [ ] **Step 5: 跑统计脚本记录基线对照** — `python3 -I docs/superpowers/scripts/progress-stats.py 2026-12-03`，把输出贴进汇报。
- [ ] **Step 6: 提交** — `docs: 进度提醒使用说明与设计补记`

交付汇报须按 AGENTS.md 两张清单逐项说明：入口（设置页一项；其余入口不涉及）、说话就能触发（不涉及，自动行为）、三个 CLI（见 Task 7 注释）、手机桥接（不涉及，Review Focus 1 已测）、三个平台（不涉及进程与路径；Pi 扩展用 `fetch`，三平台一致）、多语言（10 个文件）、文档与宣传（guide/README；宣传视频是否同步询问用户）、有进就有出（开关可关、状态即开关本身）。
