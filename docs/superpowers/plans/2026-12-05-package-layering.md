# 包结构分层技改 Implementation Plan

**Goal:** 在不改变任何功能逻辑的前提下，把放错位置的十几个文件和函数搬到该在的包里，解开包之间互相引用的大圈；之后再单独修复复查中发现的缺陷。

**依据:** 2026-12-05 全工程复查（启动链路、会话工具服务、终端宿主耦合、会话监控与进程探测四路），以及按符号引用计算的包依赖图。

## 保留不动的既有设计

- 终端是宿主，功能通过 `sessionDecorator` / `terminalLaunchContributor` 扩展点挂进来（`TerminalDecouplingSourceTest`）。
- 手机桥接是旁路：别处不得引用 `bridge`；`bridge/core` 不碰 IntelliJ API 与 `AgentType`；渠道子包互不引用（`BridgeIsolationSourceTest`、`ChannelIsolationSourceTest`）。
- `mcp/` 是中立的 MCP 底座。
- 设置页集中在 `settings` 下（本次只把页面挪进 `settings/ui` 子包，约定不变；桥接的设置页因隔离规则仍在桥接内）。
- `SessionMonitor` 是每个工程的总调度（创建 `PeerCoordinator`、指挥 `TerminalHost`），它与终端互相引用属于总调度的本性，保留。
- 进度总览浮层（`SessionTrailOverlay`）继续直接写在终端里：为唯一使用者造叠加层接口得不偿失。

## 目标分层（下层不得引用上层）

| 层 | 包 |
| --- | --- |
| 0 基础 | 根包（`ImuxBundle`）、`model`、`settings`（数据）、`shell`（新）、`mcp`、`project`、`icons`、`watch` |
| 1 数据 | `session`、`turn`、`progress` |
| 2 启动 | `launch`（新） |
| 3 调度 | `monitor` |
| 4 宿主 | `terminal` |
| 5 功能 | `agent`、`code`、`lsp`、`speech`、`voice`、`peer`、`overview`、`clarification`、`toolwindow`、`frame`、`update`、`bridge` |
| 6 汇总 | `sessiontools`（新）、`settings/ui` |

有意保留的跨层引用（记入护栏白名单并写明理由）：根包 ↔ `settings`（文案要读插件语言）、`monitor` ↔ `terminal` / `peer`（总调度）、`terminal` → `peer` / `overview` / `clarification`（结对按钮与总览浮层直接挂在编辑器上，见下文「本轮不做」）。

## 约束

- **只搬家与改名**：函数体不改；只改 `package`、`import`、`plugin.xml` 的类名、测试里写死的源文件路径。
- **对外名字一律不变**：MCP 服务名 `imux_session`、工具名、路径 `/imux/session-mcp`、环境变量 `IMUX_SESSION_URL/TOKEN`、钩子匹配名、扩展点 `qualifiedName`、文案键、界面文字。
- 现有测试的断言一条不改；测试文件随被测代码搬到对应包。
- 每步一个提交，提交前：`./gradlew test` 全绿、IDE 编译与 lint 通过、护栏白名单删去该步对应条目。

## 步骤

### 第 0 步：结构护栏测试
`src/test/kotlin/com/github/izerui/imux/PackageLayeringSourceTest.kt`：按目标分层扫描 `src/main/kotlin` 的 import 与全限定名引用，凡下层引用上层且不在白名单里即失败。白名单先登记现状，之后每步删条目。另有断言防恒真：扫到的文件数、每个包都有层级归属（新出现的包未归层直接失败）、白名单里不得有已不存在的条目。

### 第 1 步：`shell` 包
搬入：`terminal/ShellDialect.kt` 全部；`terminal/AgentCommand.kt` 中的 `resolveShell`、`shellExecutableOf`、`looksLikePosixShell` 及其常量、`singleQuote`；`lsp/BinaryProbe.kt` 中的 `buildProbeScript`、`parseProbeOutput`。解开 `session → terminal`、`lsp ↔ terminal`。

### 第 2 步：`launch` 包
搬入：`terminal/AgentCommand.kt` 其余部分、`terminal/IdeaMcpSupport.kt`、`terminal/PiReporterScript.kt`、`TerminalMcpServer` 数据类。扩展点接口 `TerminalLaunchContributor` 留在终端。

### 第 3 步：统一「往终端提交一段文字」
`peer.trySendPeerFeedback`、`bridge/terminal/ImuxTerminalSessionPort.submitText`、`voice/VoiceTerminalSink` 内联的同一写法（`requireBracketedPasteMode` + 可选 `shouldExecute` + `trySend`）收拢为终端宿主提供的一个函数，调用方逐字节等价。澄清不再借结对的函数。

### 第 4 步：`sessiontools` 包
`peer/mcp` 的通用部分（`PeerMcpHandler`、`PeerMcpProtocol`、`PeerMcpService`、`PeerLaunchContributor`）搬入并改名为 `SessionMcp*`；`PeerToolResult` 改通用名放进 `sessiontools`；`SpeechToolAction` 搬回 `speech`；`PeerSessionTools`、`defaultPeerPartner` 留在 `peer`。同步 `plugin.xml` 两处注册与 `ProgressWiringTest`、`ContinuousDictationWiringTest` 里的源文件路径。

### 第 5 步：零散反向引用
- `defaultPeerPromptForLanguage`：从设置页文件搬到设置数据层。
- `session/PiSessionReportHandler` → `monitor`（同步 `plugin.xml`）。
- `overview.toolActionText` 及其依赖 → `agent`（澄清与总览共用）。
- `icons` 不再引用 `terminal.NoticeTone`。
- `closeNonSessionEditors` / `hasClosableEditors` → `terminal`。
- 各 `*Configurable` → `settings/ui`（同步 `plugin.xml` 与读源码的测试路径）。

### 本轮不做
- 结对按钮改成挂件：需要给挂件接口补单个按钮刷新、结果小标签、提示可见性等能力，会碰到刷新时机，下一轮单独做。
- 三套「后台跑一次 CLI」合并：合并即改逻辑。
- 总览浮层改成挂件。

## 缺陷修复（技改完成后单独提交，每条先写失败测试）

第一档（已对过代码）：
1. 模态窗口打开时 `report_progress`、朗读开关、结对四个工具被卡住：`PeerMcpService` 中这几处 `Dispatchers.EDT` 未带 `ModalityState.any()`。
2. 挂件按钮 `state()` / `visible()` / `perform()` 出错会让终端标签打不开：`TerminalNoticeOverlay` 未像 `collectSafely` 那样容错。
3. Windows PowerShell 下重新生成标题：空参数与双引号未走 `quoteEmbeddingDoubleQuotes`；stderr 被丢弃。
4. Windows 上 Pi 会话归属判断未归一化路径（`PiSessionReader`、`piReportBelongsToProject`）。
5. 副驾驶不追踪审查中起的后台进程；Claude 副驾驶不清理临时目录。

第二档（修前再核实）：macOS `lsof` 未加 `-n -P`；漂移重试窗口实际约 5 秒；换 key 时进度被清零；设置页开着时 MCP 改听写被写回；续聊旧 Codex 会话列表不刷新；`review_once` 取消路径说明缺失、单次审查时结对状态显示已开启。

第三档（影响小）：拖动标签后已收起提示重现；点提示条收不起轨迹；快捷键可展开不可用的轨迹；Pi 上报端点失败后永不重试；副驾驶提示词写入失败被静默；几个按会话存的表只增不减。

## 验证

- 每步：`./gradlew test` 全绿，IDE 编译与 lint，护栏白名单收缩。
- 全部完成：`./gradlew verifyPlugin`；沙箱 IDE 手动走一遍——三种 CLI 各开会话、LSP 体检页、结对与单次审查、重新生成标题、AI 上报进度与开关朗读、手机绑定收发。
- Windows 相关修复需在真机验证。

## 进度（2026-12-05）

- [x] 第 0 步 护栏测试（`PackageLayeringSourceTest`，已用临时插入的反向 import 验证能抓到）
- [x] 第 1 步 `shell` 包
- [x] 第 2 步 `launch` 包
- [x] 第 3 步 `terminal.submitPromptText`（新增单测覆盖提交与不提交两种形态；三处源码断言里的函数名随之改名）
- [x] 第 4 步 `sessiontools` 包（`McpToolResult` 落在 `mcp`，`SpeechToolAction` 回到 `speech`，`peer.mcp` 包取消）
- [x] 第 5 步 零散反向引用、设置页移入 `settings/ui`
- 与计划的出入：`icons → terminal`（按 `NoticeTone` 上色）与 `voice/ui → settings.ui`（右键菜单按页面类打开听写设置页）改为有意保留并写明理由——改掉它们要么改调用形态、要么改打开设置页的方式，超出纯搬家范围。
- 待办：缺陷修复（见上文三档）、结对按钮改挂件（下一轮）。

## 缺陷修复进度（2026-12-05）

第一档（全部完成，每条先写失败测试）：
- [x] 1 模态窗口开着时会话工具被卡住 — `SessionMcpService` 全部 EDT 切换带 `ModalityState.any()`
- [x] 2 挂件按钮出错让终端标签打不开 — `GuardedSessionTool` 包住每个挂件按钮
- [x] 3 Windows 重新生成标题参数被拆坏 — 提出 `shell.quoteNativeArgument` 与终端启动共用；失败提示附 stderr
- [x] 4 Windows 上 Pi 会话与上报路径比较 — 改用 `sameCodexCwd`
- [x] 5 副驾驶残留后台进程与 Claude 临时目录 — 改用 `TrackedProcess`，结束后按会话编号清理

第二档：
- [x] macOS `lsof` 加 `-n -P`
- [x] 换编号时进度清零 — `TurnProgressStore.migrate`
- [x] 设置页开着时外部改持续听写被写回 — 复选框跟随偏好
- [x] 「审查一次」取消路径写进工具说明
- [x] 漂移重试窗口实际约 5 秒 — 探测与迁移重试都改为 15 秒时间窗口（`RetryWindow`）。原记录：漂移重试窗口实际约 5 秒（已核实：有标签开着时每秒一拍、每拍消耗一次）。`DriftCoordinator` 与 `SessionDriftApplier` 两个计数要一起改成按时间计，且要更新 `SessionKeyMigrationTest` 钉住的写法，单独做。
- [x] 续聊几天前的 Codex 会话列表不刷新 — 开着标签的 Codex 会话文件单独纳入比对。原记录：续聊几天前的 Codex 会话列表不刷新（`SessionStoreWatcher` 只盯今天、昨天的目录），涉及监听范围设计，单独做。
- [x] 单次审查进行中 `get_pair_status` 返回 `enabled=true` — 新增 `one_time_review`，单次审查时 `enabled=false`。原记录：单次审查进行中 `get_pair_status` 返回 `enabled=true`，需要在协调器暴露「是否单次审查」，单独做。

第三档：未动。

## 第三档与顺手整理（2026-12-05，分支 fix/minor-issues）

- [x] 拖动标签后已收起提示重现 — 收起记录放到会话上（`AgentTerminalVirtualFile.dismissedNotices`）
- [x] 点提示条文字收不起轨迹 — 固定组件跟着补挂后加入的子组件
- [x] 快捷键展开不可用的轨迹 — 与按钮共用 `trailToggleAllowed`
- [x] Pi 上报端点失败后永不重试 — `RetryingEndpoint` 后台重试
- [x] 副驾驶提示词没写全、输出超长不报错 — 两种情况都报 `PeerCliException`
- [x] 只增不减的按会话记录 — 运行时长随会话消失清理，换编号时删旧编号的记录代数
- [x] 会话工具不可用时文案写成「结对」— 键改 `terminal.tools.session`，十种语言同步
- [x] 测试文件归位 — Pi 上报入口、设置页界面、结对默认提示词的测试随代码移动
- 仍未做：结对按钮改挂件、三套后台 CLI 合并、两处有意保留的跨层引用、检查中标「存疑」的几条

## 存疑项核实（2026-12-05，分支 fix/turn-signals）

- 核实不改：`/clear` 后到换上新编号前，Claude 钩子的轮次开始、结束信号因编号对不上被丢弃——属实，但进度与完成都有运行态轮询（约 1 秒一拍）兜底，丢的只是起点精度；放开校验又会让迟到的旧会话信号误伤新会话，得不偿失。
- [x] 写到一半的行漏读完成信号 — 按字节只解析到最后一个换行符，没有换行符的末行连两拍不增长才解析
- [x] Pi 扩展脚本缺失时引导词仍讲 IDEA 工具 — `ideaMcpAttached` 三处共用
- [x] 后台进程占着输出管道导致报错 — 副驾驶与一次性调用在 CLI 退出后读不完输出时先结束后台进程再读
- 未做：会话库改用平台文件变化通知（设计改进）；结对按钮改挂件、三套后台 CLI 合并（单独一轮）

## 收尾（2026-12-05，分支 refactor/remaining）

- [x] 两处有意保留的跨层引用都已解决：`NoticeTone` 移到 icons；听写通知按页面 id 打开设置页
- [x] 三套「后台跑一次 CLI」改用同一套进程处理：新增最底层的 `process` 包（`runCliProcess` 与 `TrackedProcess` 等），各调用方只保留自己的错误先后与异常类型
- [x] 结对按钮的状态、状态段、菜单动作移入 peer 包；终端包只剩编辑器接线一处
- 评估后不做：结对按钮完全改走挂件扩展点——结果小标签、提示条可见性、单按钮刷新这几项接口只有结对一个用户，与进度总览浮层同理，为它扩扩展点得不偿失；编辑器里与结对相关的接线（刷新、提示、结果小标签、菜单）保留在编辑器里
- 评估后不做：会话库改用 VFS 事件，理由写在 `SessionStoreWatcher` 的说明里
- 仍有意保留的跨层引用（护栏登记）：总调度与终端互相引用；编辑器挂结对、总览、先聊再做；消息导航标出审查意见；总览浮层
