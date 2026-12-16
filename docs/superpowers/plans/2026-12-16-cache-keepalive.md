# 会话保温（Claude Code）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 给单个 Claude Code 会话一个「保温」按钮：选时长后，由 imux 自带的 Claude Code mod 在进程内重放最后一次请求续上缓存，不进会话历史，到时自动关。

**Architecture:** imux 负责入口（图标组按钮、会话信息弹窗；用户定的：不做 MCP 工具）和状态（按会话保存截止时刻）。
真正的续命由随插件打包的 Claude Code mod 完成：通过 HTTP 向 imux 已有的会话地址（`IMUX_SESSION_URL`，同一令牌）报到、问要不要续、到几点、什么档位，
按档位定时 `$.model.fork`，再把结果报回 imux；imux 用报回的时间刷新倒计时。

**Tech Stack:** Kotlin（IntelliJ Platform 262，JUnit 4），Claude Code mod（TypeScript 入口 + 纯 JS 决策模块，node 22 测试），Gradle PrepareSandbox 打包。

**Spec:** `docs/superpowers/specs/2026-12-16-cache-keepalive-design.md`（已确认）。参考实现：`/tmp/keepalive-research/c`（cache-warmer 源码。
若目录不存在，执行 `git clone --depth=1 https://github.com/paulbkim-dev/claude-code-cache-warmer /tmp/keepalive-research/c`）。

## Global Constraints

- IntelliJ Platform 262+；只用 JUnit 4；测试方法用中文反引号命名，名字不得承诺得比断言宽（见 `AGENTS.md`「测试」）。
- 用户可见文案同步到 `src/main/resources/messages/` 下全部 10 个 `ImuxBundle*.properties`。
- 只有 Claude Code 标签有保温；Pi、Codex 不加按钮、不注入任何东西。
- 不传任何缓存档位（`promptCacheTtl`、`CLAUDE_CODE_PROMPT_CACHE_TTL`），不改 `idleCompaction`。
- 没开保温的会话：mod 不发任何请求，不写任何会话记录。
- 时长选项：5 分钟档 `15m, 30m, 1h, 2h`；1 小时档 `2h, 3h, 5h`。
- 续命时刻：档位时长 × 90%，且至少提前 10 秒（5 分钟档 270 秒，1 小时档 3240 秒）。
- 保温提示原文：`[imux-keepalive] Automated prompt cache refresh by imux, not a message from the user. Reply with the single word ok.`
- imux 与 mod 的通道：mod 用 `$.http.fetch(<IMUX_SESSION_URL>, { method: "POST", headers: { Authorization: "Bearer <IMUX_SESSION_TOKEN>", "Content-Type": "application/json" }, body: JSON.stringify({ imux_keepalive: {...} }) })`，
  URL 与令牌由 `$.env.get` 读已有的 `IMUX_SESSION_URL`、`IMUX_SESSION_TOKEN`；回复正文（`resp.text`，字符串）为 `{"until":"<ISO 或 null>","tier":"5m|1h"}`；请求失败、非 2xx 或回复坏掉一律按关。
- mod 不写会话记录，不读写文件。
- 别的保温插件名单：`cache-warmer`、`cache-refresher`、`cache-tax`、`cachebeat`。
- 空闲压缩「起作用」= `idleCompaction` 没被设为 false 且账本档位为 1 小时 → 不给开保温。
- 运行中的会话只读，不做任何会让下一次请求重写缓存的改动。

## Review Focus

1. **mod 没加载成功**（Claude Code 旧版本、mod 语法错误）：按钮必须置灰写「需要 Claude Code 2.1.287 及以上」，不能看起来开了却从不续。Task 4 断言「插件从没报到时不支持」。
2. **标签关掉再恢复**：恢复后 tabId 变了，截止时刻按 sessionId 找回。Task 4 断言「换 tabId 后截止时刻沿用」。
3. **系统时钟往回调 / 截止时刻已过**：恢复时截止已过就当关，按钮不显示负数。Task 4 和 Task 7 各一条断言。
4. **插件的报到请求被当成 MCP 请求处理**（报错或进了工具统计）：Task 8 断言它走独立分支、不当作工具调用。
5. **imux 会话地址不通、令牌失效**：mod 按关处理，不发保温请求；imux 侧没收到报到就显示不支持。Task 2「回复读不到时不续」、Task 4「插件从没报到时不支持」覆盖。

## Spike 结论（2026-12-16 实测，Claude Code 2.1.323；后续任务以此为准）

- **mod 是严格沙箱**：只能 import 自己目录里的文件和 `"claude-code"`；`node:fs` 被拒（"a hooks module imports its own files by relative path and \"claude-code\", nothing else"）；
  `$` 只能写成 `$.名词.动作(...)`，不能取值、枚举、传递。→ **控制文件方案作废**。
- **通道最终改为 HTTP（第二次试验）**：`$.http.fetch(url, {method, headers, body})` 能访问本机地址，返回 `{status, ok, headers, text}`（`text` 是字符串，不是函数）；
  `$.env.get(name)` 能读启动环境变量；`session.start` 时就能用。比 MCP 好：模型看不到、不触发 PostToolUse 钩子。
  imux 已经给 Claude 会话注入 `IMUX_SESSION_URL`、`IMUX_SESSION_TOKEN`，mod 直接复用 `SessionMcpProtocol` 所在的同一个地址与令牌。
- （已被上一条取代）**MCP 通道**：`$.mcp.call(server, tool, args)` 可调用会话已连接的 MCP 工具，无权限提示。imux 启动的 Claude 会话**总是**挂着 `imux_session`
  （`SessionLaunchContributor` 无条件注入）。实测在 `turn.step` 和 `$.clock.after` 回调里都能调用；`session.start` 时 MCP 尚未连上，调用无效。
- **插件的 MCP 调用会触发 Claude 的 PostToolUse 钩子**：`tool_use_id` 以 `toolu_plugin_` 开头，`tool_name` 为 `mcp__<server>__<tool>`。
  imux 的进度钩子（`SessionMcpProtocol` 的 PostToolUse 分支）与手机桥接的 PostToolUse 钩子都会收到，必须忽略。
- **transcript 里没有任何保温痕迹**：fork 请求和插件的 MCP 调用都不写入会话记录。→ 不用 `$.session.append`，账本不解析通知行；
  保温结果由 mod 通过 MCP 报给 imux。
- **fork 结果**：`{isAnswered, text, usage:{input_tokens, output_tokens, cache_read_input_tokens, cache_creation_input_tokens}, effort}`；
  失败时 `isAnswered:false, reason:"nothing-to-fork"|"api-error"|"empty-reply"|"aborted"`。
- **主对话请求的用量**：`turn.step` 的 `result.usage = {input_tokens, output_tokens, cache_read_input_tokens, cache_creation_input_tokens, model}`
  （`e.agentId === undefined` 为主对话），没有 5m/1h 拆分，档位仍由 imux 账本给出。
- **旧版本**：Claude Code 2.1.286 带 `--plugin-dir <mod>` 正常启动，不加载 mod。→ 不探测版本：mod 第一次向 imux 报到即「支持」；
  已有请求而没报到即「不支持（需要 2.1.287 及以上）」。
- 完整接口说明在加载过的 mod 目录 `.claude-plugin/types/claude-code/index.d.ts`（`fork` 约 2785 行，`mcp.call` 约 2870 行，`clock` 约 3668 行）。

---

### Task 1: 试验：确认 mod 的几个关键行为（一次性，不进产品代码）

**Files:**
- Create（临时，试验后删除）：`/tmp/imux-keepalive-spike/.claude-plugin/plugin.json`、`/tmp/imux-keepalive-spike/hooks/hooks.json`、`/tmp/imux-keepalive-spike/hooks/register.ts`
- Modify: 本计划的「Spike 结论」一节

- [ ] **Step 1: 写最小 mod**：仿照 cache-warmer 的 `hooks/hooks.json`（`{"modules":["./register.ts"]}`）和 `.claude-plugin/plugin.json`。`register.ts` 做四件事：
  - `session.start` 时用 `node:fs` 往 `/tmp/imux-keepalive-spike/ready` 写 `$.env` 能拿到的版本信息；
  - `turn.complete` 时把事件对象 `JSON.stringify` 追加到 `/tmp/imux-keepalive-spike/events.log`；
  - `turn.complete` 后 20 秒执行一次 `$.model.fork({prompt: <Global Constraints 里的保温提示>})`，把返回值追加到 events.log；
  - 再执行 `$.session.append` 写一行 `☕ [imux-keepalive] {"result":"warmed","cacheRead":1}`。
- [ ] **Step 2: 运行**：`claude --plugin-dir /tmp/imux-keepalive-spike`，发一句「说 hi」，等 30 秒后退出。
- [ ] **Step 3: 检查结果**：`ready` 文件存在（fs 可用）；events.log 有 turn 事件和 fork 结果；会话 transcript（`~/.claude/projects/<项目>/<id>.jsonl`）最后几行里有 `☕ [imux-keepalive]`，且没有出现保温提示原文作为 user 行。
- [ ] **Step 4: 旧版本**：`npx -y @anthropic-ai/claude-code@2.1.280 --plugin-dir /tmp/imux-keepalive-spike --version`，再交互启动一次，记录能否正常启动。
- [ ] **Step 5: 填写「Spike 结论」**，删除 `/tmp/imux-keepalive-spike`。
- [ ] **Step 6: 若 fs 不可用**：在「Spike 结论」写明，并把控制通道改为「mod 每次决定前 `fetch` imux 本地 HTTP」，地址和令牌通过环境变量 `IMUX_CACHE_KEEPALIVE_URL`、`IMUX_CACHE_KEEPALIVE_TOKEN` 传入，返回与控制文件同样的 JSON；ready 改为 POST。Task 3、Task 4、Task 5 的「控制文件」相应替换。停下来告诉用户这一变更，再继续。
- [ ] **Step 7: Commit**（只提交计划文件的结论）：`git add docs/superpowers/plans/2026-12-16-cache-keepalive.md && git commit -m "docs: 记录会话保温 mod 试验结论"`

### Task 2: mod 的决策逻辑（纯 JS）

**Files:**
- Create: `src/main/claude-mods/imux-cache-keepalive/hooks/decide.js`
- Create: `src/test/kotlin/com/github/izerui/imux/keepalive/KeepaliveDecideBehaviorTest.kt`（node harness，写法照 `PiReporterBehaviorTest`）
- Modify: `build.gradle.kts`（`tasks.test` 运行期源码目录加 `src/main/claude-mods`）

**Interfaces:**
- Produces（ES module，Task 3 import）：
  - `TTL_MS = { "5m": 300000, "1h": 3600000 }`
  - `delayOf(tier)` → `Math.floor(Math.min(TTL_MS[tier]*0.9, TTL_MS[tier]-10000))`
  - `parseControl(text: string|null): {until: number|null, tier: "5m"|"1h"}|null`：解析 imux 工具回复的 JSON 文本（`until` 为 ISO 或 null）；坏 JSON、缺字段、tier 不认识 → null
  - `nextAction({control, anchorAt, lastWarmAt, now})` → `{kind:"wait",at}` | `{kind:"fork"}` | `{kind:"off"}` | `{kind:"stop",reason:"late"}`：
    - control 为 null / until 为 null / `now >= until` → off；
    - `base = max(anchorAt, lastWarmAt ?? 0)`；`now < base + delayOf(tier)` → wait(at = 那一刻)；
    - `now > base + TTL_MS[tier] - 5000` → stop/late；否则 fork
  - `outcomeOf({cacheRead, promptTokens, answered})` → `"warmed"|"expired"|"failed"`：未回答 → failed；`cacheRead >= promptTokens/2` → warmed；否则 expired
  - `promptTokensOf(usage)` → `input_tokens + cache_read_input_tokens + cache_creation_input_tokens`

- [ ] **Step 1: 写失败的测试**（harness 用 `node --input-type=module -e` import `decide.js`，打印 JSON，JUnit 断言）：
  - `` `imux 回复读不到、坏掉或截止为空时不续` ``：null、`"{"`、`{"until":null,"tier":"5m"}` 三条
  - `` `过了截止时刻不续` ``
  - `` `5 分钟档在 4 分 30 秒时续` ``：anchorAt=0，now=269999 → wait at=270000；now=270000 → fork
  - `` `1 小时档在 54 分钟时续` ``：now=3239999 → wait；now=3240000 → fork
  - `` `以最后一次保温为基准接着算` ``：lastWarmAt=270000，now=539999 → wait；540000 → fork
  - `` `错过到期点算延误并停止` ``：5m 档 now=295001 → stop/late
  - `` `读到的缓存不到前缀一半算已过期，没回答算失败` ``：三种结果各一条
  - `` `前缀 Token 是输入、读缓存、写缓存之和` ``
- [ ] **Step 2: 运行确认失败**：`./gradlew test --tests '*KeepaliveDecideBehaviorTest*'` → FAIL
- [ ] **Step 3: 实现 `decide.js`；加 test inputs**
- [ ] **Step 4: 运行确认通过**

### Task 3: mod 入口与打包

**Files:**
- Create: `src/main/claude-mods/imux-cache-keepalive/.claude-plugin/plugin.json`（name `imux-cache-keepalive`，无 userConfig）
- Create: `src/main/claude-mods/imux-cache-keepalive/hooks/hooks.json`（`{"modules":["./register.ts"]}`）
- Create: `src/main/claude-mods/imux-cache-keepalive/hooks/register.ts`
- Create: `src/main/claude-mods/imux-cache-keepalive/.gitignore`（忽略 `.claude-plugin/types/`）
- Modify: `build.gradle.kts`（PrepareSandbox：`from("src/main/claude-mods") { into("${project.name}/claude-mods"); exclude("**/.claude-plugin/types/**") }`）
- Test: `src/test/kotlin/com/github/izerui/imux/keepalive/KeepaliveModSourceTest.kt`

**Interfaces:**
- Consumes: Task 2 全部导出；Task 8 的 HTTP 入口（请求体顶层键 `imux_keepalive`）
- Produces（mod 发给 imux 的 `imux_keepalive` 对象，Task 8 解析）：
  - `{"event":"hello"}`：`session.start` 时发一次（报到）；回复即控制 JSON
  - `{"event":"turn","at":<ms>,"promptTokens":<int>,"model":<string>}`：主对话**每轮结束**（`turn.complete`）时发一次，带这一轮最后一次请求的锚点；回复即控制 JSON
  - `{"event":"due"}`：定时器到点时发；回复即控制 JSON
  - `{"event":"result","result":"warmed|expired|failed","cacheRead":<int>,"at":<ms>}`
  - `{"event":"stopped","reason":"late|compact|clear|model"}`

- [ ] **Step 1: 写失败的结构测试**（`SourceCode` 读文件）：
  - `` `mod 只在主对话请求后记锚点` ``：`turn.step` 处理里判断 `agentId === undefined`
  - `` `任务执行中不调用 imux` ``：`turn.step` 处理函数体里没有 `$.http.fetch(`
  - `` `mod 只通过 imux 会话地址和令牌通信` ``：`$.http.fetch(` 只出现在一个函数里，URL 与令牌来自 `$.env.get("IMUX_SESSION_URL")`、`$.env.get("IMUX_SESSION_TOKEN")`；不含 `$.mcp.call(`
  - `` `mod 只在决策为 fork 时发保温请求` ``：`$.model.fork(` 只有一处，且所在函数里调用了 `nextAction`
  - `` `mod 不往会话记录写东西` ``：不含 `session.append`
  - `` `压缩、清空、换模型时停止` ``：含 `session.compact`、`session.end`、`classic.PostModelSwitch`，各一条
  - `` `保温提示是固定原文` ``：含 Global Constraints 的提示原文
  - `` `打包脚本把 mod 目录复制进插件，不带生成的类型文件` ``
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现 `register.ts`**（照 cache-warmer `stepTurn` / `schedule` / `refresh` 的结构）：
  - 主对话 `turn.step` 有 usage：只在内存里更新锚点 = {at: `$.clock.now()`, promptTokens, model}、`lastWarmAt` 清零；若已知保温开着（缓存的上次控制信息 until 未过），就地按缓存的档位重排定时器，不调用 imux；
  - 主对话 `turn.complete`：发 `turn`，用回复更新缓存的控制信息并排定时器（关着则取消定时器）；
  - 定时器到点：发 `due`，用回复（同时更新缓存的控制信息）调 `nextAction`；`fork` → `$.model.fork({prompt})` → `outcomeOf` → 发 `result`，warmed 则 `lastWarmAt=at` 再排，否则停；
    `wait` → 重排；`off` → 不排；`stop` → 发 `stopped`；
  - `session.start` 发 `hello`；
  - 同一时间只有一个定时器（新锚点取消旧定时器）；HTTP 失败或非 2xx 按 off 处理；
  - 压缩 / `/clear` / 换模型：取消定时器、清锚点，发 `stopped`。
- [ ] **Step 4: 运行通过；`./gradlew prepareSandbox` 后确认沙箱插件目录有 `claude-mods/imux-cache-keepalive/hooks/register.ts`**

### Task 4: 保温状态服务（IDE 侧）

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepalive.kt`（纯函数与类型）
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveService.kt`（应用级服务，按 tabId 记状态）
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveStore.kt`（工作区持久化，按 sessionId）
- Modify: `src/main/kotlin/com/github/izerui/imux/session/ClaudeContextWindow.kt`（抽出读 settings 的通用函数）
- Modify: `plugin.xml`（注册 Store）
- Test: `src/test/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveTest.kt`、`CacheKeepaliveServiceTest.kt`

**Interfaces:**
- Consumes: `PromptCacheEstimate.ttl`（档位）、`AgentHomes.current().claude`
- Produces:
  - `enum class KeepaliveTier(val code: String) { FIVE_MINUTES("5m"), ONE_HOUR("1h") }`
  - `fun keepaliveTierOf(estimate: PromptCacheEstimate?): KeepaliveTier?`（null = 还没有请求；1 小时 → ONE_HOUR，其余 → FIVE_MINUTES）
  - `fun keepaliveOptions(tier: KeepaliveTier): List<Duration>`
  - `sealed interface KeepaliveAvailability`：`Available`、`NoRequestYet`、`Unsupported`、`OtherWarmer(name)`、`IdleCompaction`、`NotRunning`、`NotClaude`
  - `fun idleCompactionEnabled(configDir: Path, cwd: String?): Boolean`
  - `fun otherWarmer(configDir: Path): String?`（名单见 Global Constraints）
  - `data class KeepaliveState(val until: Instant?, val stopReason: String?, val lastWarmedAt: Instant?, val modSeen: Boolean)`
  - `class CacheKeepaliveService`（`@Service(APP)`，`getInstance()`）：
    - `fun attach(tabId: String, sessionId: String, store: CacheKeepaliveStore)`、`fun detach(tabId: String)`
    - `fun enable(tabId: String, duration: Duration, now: Instant = Instant.now()): Instant`
    - `fun disable(tabId: String, reason: String? = null)`
    - `fun state(tabId: String, now: Instant = Instant.now()): KeepaliveState`（截止已过视为 `until = null`）
    - `fun availability(agent: AgentType, running: Boolean, tier: KeepaliveTier?, state: KeepaliveState, otherWarmer: String?, idleCompaction: Boolean): KeepaliveAvailability`（纯判断，便于测试；不能开的优先级：NotClaude > NotRunning > OtherWarmer > Unsupported > NoRequestYet > IdleCompaction）
    - `fun onMod(tabId: String, event: JsonObject, tier: KeepaliveTier?, now: Instant = Instant.now()): JsonObject`：任何事件（含 `hello`）都记 `modSeen`；`result` warmed 记 `lastWarmedAt`；`result` expired / failed 与 `stopped` 关闭并记原因；返回 `{"until": ISO|null, "tier": "5m"|"1h"}`（tier 未知时 `"5m"`）
    - `val changes: SharedFlow<String>`（发出变化的 tabId）
  - `CacheKeepaliveStore`（项目级 `SerializablePersistentStateComponent`，`WORKSPACE_FILE`）：`fun until(sessionId: String, now: Instant): Instant?`、`fun put(sessionId: String, until: Instant?)`

- [ ] **Step 1: 写失败的测试**：
  - `` `时长选项跟随档位` ``：两条
  - `` `还没有请求时读不出档位` ``
  - `` `空闲压缩开着且一小时档时不能开保温，五分钟档能开，关了空闲压缩的一小时档能开` ``：三条
  - `` `项目配置覆盖用户配置` ``
  - `` `装了并启用别的保温插件时让开，装了但停用时不让` ``：两条
  - `` `插件从没报到时不支持保温` ``：`modSeen=false` → Unsupported（终端在运行时）
  - `` `开启后插件问到的截止时刻和档位与设置一致，关闭后截止为空` ``：`onMod(due)` 回复断言
  - `` `换了标签恢复同一会话时截止时刻沿用，已过期的不沿用` ``
  - `` `插件报告已过期、失败、停止时关闭保温并记下原因` ``：三条
  - `` `插件报告续上时记下时间但不关闭` ``
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**：`idleCompactionEnabled` 与 `ClaudeContextWindow.modelsIn` 共用 `internal fun claudeSettingsObjects(configDir: Path, cwd: String?): List<JsonObject>`（先用户目录 settings.json、settings.local.json，再项目 `.claude/` 的两个）
- [ ] **Step 4: 运行确认通过；`ClaudeContextWindowTest` 仍全绿**

### Task 5: 启动注入

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalLaunchContributions.kt`（`TerminalLaunchContribution` 加 `claudePluginDirs: List<Path> = emptyList()`，`merge` 去重并集；旧构造方法保留 `@Deprecated(HIDDEN)` 兼容）
- Modify: `src/main/kotlin/com/github/izerui/imux/launch/AgentCommand.kt`（参数 `claudePluginDirs: List<Path> = emptyList()`，仅 Claude 拼 `--plugin-dir <quoteNativeArgument>`，新建 / 续聊 / `--session-id` 三条分支都带）
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt`（两处调用传入）
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/CacheKeepaliveLaunchContributor.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/KeepaliveModLocation.kt`（照 `PiReporterScript.kt` 的 `pluginScriptIn` / `pluginScriptNear`）
- Modify: `plugin.xml`（`<terminalLaunchContributor .../>`）
- Test: `AgentCommandTest.kt`、`CacheKeepaliveLaunchContributorTest.kt`

- [ ] **Step 1: 写失败的测试**：
  - `` `Claude 会话带上 mod 目录` ``
  - `` `Pi 和 Codex 会话什么都不加` ``：两条
  - `` `检测到别的保温插件时不加 mod` ``
  - `` `找不到打包的 mod 目录时不加` ``
  - `` `插件目录拼成 plugin-dir 参数，POSIX 与 PowerShell 引号各自正确` ``：路径含空格和中文，两条
  - `` `新建、续聊、指定会话 id 三种启动都带 plugin-dir` ``：三条
  - `` `启动命令里没有档位和空闲压缩设置` ``
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**：contributor 非 Claude 返回空；Claude 时定位 mod、检查 `otherWarmer`，返回 `TerminalLaunchContribution(claudePluginDirs = listOf(mod))`，`release` 调 `service.detach(tabId)`
- [ ] **Step 4: 运行确认通过；`TerminalIntegrationSourceTest`、`PluginXmlRegistrationTest` 仍全绿**

### Task 6: 倒计时接上保温

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/PromptCacheReminder.kt`（watch 循环：估算用 `withKeepalive`）
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/SessionInfoTool.kt`（弹窗的倒计时同样用 `withKeepalive`，界面不改）
- Test: `PromptCacheReminderTest.kt`

**Interfaces:**
- Produces: `fun PromptCacheEstimate.withKeepalive(lastWarmedAt: Instant?): PromptCacheEstimate`：`lastWarmedAt` 晚于 `lastRequest` 时把 `lastRequest` 换成它，其余不变

- [ ] **Step 1: 写失败的测试**：
  - `` `续上之后倒计时从续上的时刻重新开始，档位不变` ``
  - `` `续上的时间早于最后一次请求时不改` ``
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过**

### Task 7: 按钮、下拉、小表说明（会话信息弹窗不改，用户定的）

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/keepalive/KeepaliveTool.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalNoticeOverlay.kt`（`TerminalToolStrip` 加紧跟 `stripMeter` 的 `meterTool: ToolPill?`，小表隐藏时一起隐藏）
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/AgentTerminalFileEditor.kt`（Claude 标签创建、`attach`、订阅 `changes`）
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/PromptCacheReminder.kt`（缓存行说明拼保温状态）
- Test: `KeepaliveToolTest.kt`、`ToolStripMeterTest.kt`

**Interfaces:**
- Consumes: Task 4 全部
- Produces:
  - `fun keepaliveToolState(availability: KeepaliveAvailability, state: KeepaliveState, now: Instant, message: PairMessages = pluginMessages): ToolState`
  - `sealed interface KeepaliveMenuItem { data class Start(val d: Duration); data class Extend(val d: Duration); data object Off; data class Hint(val key: String, val arg: String? = null) }`
  - `fun keepaliveMenuItems(availability: KeepaliveAvailability, tier: KeepaliveTier?, state: KeepaliveState, now: Instant): List<KeepaliveMenuItem>`
  - `fun keepaliveStatusLine(state: KeepaliveState, now: Instant, zone: ZoneId, message: PairMessages = pluginMessages): String?`

- [ ] **Step 1: 写失败的测试**：
  - `` `关着时按钮写保温，开着时写剩余时间` ``
  - `` `截止已过时显示为关着` ``
  - `` `关着时下拉列出当前档位的时长` ``：两条
  - `` `开着时只列比剩余更长的延长项，并有关闭` ``
  - `` `不能开时按钮置灰，下拉只有原因` ``：NoRequestYet、Unsupported、OtherWarmer、IdleCompaction、NotRunning 各一条
  - `` `出错停止后悬停写原因` ``
  - `` `小表隐藏时保温按钮跟着隐藏` ``
  - `` `只有 Claude 标签有保温按钮` ``（源码结构断言）
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**：下拉照 `showPeerMenu`（`DefaultActionGroup` + `JBPopupFactory`）；图标从 `.reference/icon-gallery` 选；剩余时间随 watch 循环每秒刷新
- [ ] **Step 4: 运行确认通过**

### Task 8: imux 侧入口：插件的 HTTP 报到与控制

**Files:**
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpProtocol.kt`：`receive` 里在 hook 分支旁新增：根对象含 `imux_keepalive` 时交给 `backend.keepaliveMod(obj)`，直接回 JSON（不是 JSON-RPC，不进工具清单）
- Modify: `src/main/kotlin/com/github/izerui/imux/sessiontools/SessionMcpService.kt`（backend 实现：按 tabId 调 `CacheKeepaliveService.onMod`；档位由该会话账本 `CacheLedgers.read` 得出）
- Test: `src/test/kotlin/com/github/izerui/imux/sessiontools/SessionMcpProtocolTest.kt`（已有则追加）

**Interfaces:**
- Produces: `SessionToolsBackend.keepaliveMod(event: JsonObject): JsonObject`（接口默认实现回 `{"until":null,"tier":"5m"}`）

- [ ] **Step 1: 写失败的测试**：
  - `` `插件的报到请求交给保温服务并原样返回控制信息` ``：POST `{"imux_keepalive":{"event":"hello"}}` → 回复正文为 backend 返回的 JSON，`keepaliveMod` 被调用一次
  - `` `插件的报到请求不当作工具调用也不当作钩子` ``：同一请求下 `toolCompleted`、`lifecycle` 都没被调用
  - `` `工具清单里没有保温相关的工具` ``：`SessionMcpProtocol.tools()` 的名字里不含 `keepalive`
  - `` `imux_keepalive 不是对象时回空控制信息` ``
- [ ] **Step 2: 运行确认失败**
- [ ] **Step 3: 实现**
- [ ] **Step 4: 运行确认通过**

### Task 9: 文案与文档

**Files:**
- Modify: `src/main/resources/messages/ImuxBundle*.properties`（10 个）
- Modify: `README.md`、`docs/guide.md`、`src/main/resources/META-INF/plugin.xml` 的 description
- Test: `ImuxBundleTest`（已有：各语言键一致）

- [ ] **Step 1: 收集 Task 7 用到的所有键**（`keepalive.*` 前缀），英文与中文先定稿，其余 8 种语言照译。中文定稿：
  - `keepalive.tool.title`=保温
  - `keepalive.tool.remaining`=保温 {0}
  - `keepalive.menu.start`=保温 {0}
  - `keepalive.menu.extend`=延长到 {0}
  - `keepalive.menu.off`=关闭保温
  - `keepalive.hint.noRequest`=发出第一条消息后可用
  - `keepalive.hint.unsupported`=保温需要 Claude Code 2.1.287 及以上
  - `keepalive.hint.otherWarmer`=检测到 {0}，保温由它负责
  - `keepalive.hint.idleCompaction`=Claude Code 已开启空闲自动压缩，不需要保温
  - `keepalive.hint.notRunning`=终端没在运行
  - `keepalive.status.on`=保温中，至 {0}
  - `keepalive.status.stopped`=保温已停止：{0}
  - `keepalive.reason.expired`=缓存已过期
  - `keepalive.reason.failed`=保温请求失败
  - `keepalive.reason.late`=错过了到期时间
  - `keepalive.reason.compact`=对话已压缩
  - `keepalive.reason.clear`=对话已清空
  - `keepalive.reason.model`=已切换模型
  - `keepalive.description`=缓存快过期时自动续上，续命请求在 Claude Code 内部发出，不进入对话
- [ ] **Step 2: `./gradlew test --tests '*ImuxBundleTest*'` 通过**
- [ ] **Step 3: 文档**：`docs/guide.md` 在缓存倒计时那一节后加「会话保温」一段，覆盖：
  - 按钮位置、时长选项随档位；
  - 三种不能开的情况；
  - Pi 自带保温、Codex 不支持及原因；
  - 只对 imux 启动的会话生效。

  `README.md` 功能列表加一行。`plugin.xml` description 加一句。
- [ ] **Step 4: Commit**：`docs: 会话保温文案与说明`

### Task 10: 整体验证

- [ ] **Step 1**：`./gradlew test`，全部通过
- [ ] **Step 2**：`lint_files` 检查所有改动过的 Kotlin 文件，不能有 ERROR
- [ ] **Step 3**：`./gradlew verifyPlugin`（`.verify/ides/` 下有 IDE 时），不能有 Critical
- [ ] **Step 4: 真实跑一遍**（`./gradlew runIde`）：
  - 5m 档 Claude 会话开 15 分钟，离开 6 分钟回来，弹窗的缓存行仍在倒数，transcript 里有 `☕ [imux-keepalive]` 的 warmed 行，没有保温提示原文的 user 行；
  - 关掉保温后不再出现新的 warmed 行；
  - 关标签再恢复，剩余时间延续。
- [ ] **Step 5**：向用户汇报，按 `AGENTS.md` 交付清单逐项说明，并询问宣传视频要不要加镜头
