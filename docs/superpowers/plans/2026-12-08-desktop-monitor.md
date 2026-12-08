# imux 桌面监视器 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 一个 macOS 菜单栏应用，总览所有 IDE 里 imux 会话的状态与进度，点击跳转；插件只新增只读状态接口与「只选中已开标签」的跳转接口。

**Architecture:** 插件侧新包 `desktop/`：IDE 启动后在 `~/.imux/desktop/instances/<pid>.json` 登记端口与令牌，内置服务器上挂 `GET sessions` / `POST focus`。
桌面应用（`desktop/macos/`，SwiftPM）扫描登记目录，走增强模式；对没有登记的 IDE，用独立模式读 `~/.claude/sessions`、会话记录、`ps`/`lsof` 兜底。

**Tech Stack:** Kotlin + IntelliJ Platform 262（Gson、Netty `HttpRequestHandler`、JUnit 4）；Swift 6.2 + SwiftUI `MenuBarExtra`、XCTest，最低 macOS 14。

**Spec:** `docs/superpowers/specs/2026-12-08-desktop-monitor-design.md`

## Global Constraints

- 不改插件现有功能与逻辑。对现有文件只允许：`plugin.xml` 追加注册；`TerminalHost.kt` **新增**一个方法 `focusOpenTab`；`PackageLayeringSourceTest.kt` 的 `layers` 加 `"desktop" to 5`。
- 接口前缀 `/api/imux/desktop/`；令牌请求头 `x-imux-token`，必须完全相等，否则 403。登记文件权限 0600，`"protocol": 1`。
- 跳转绝不启动会话：标签不存在返回 404。
- 状态只有 `working|waiting|idle`，`waiting` 优先；`working` 以 `SessionMonitor.runningIds` 为准。`lastTurn` 取 `ProgressEndReason`：NORMAL→`normal`、INTERRUPTED→`interrupted`、FAILED→`failed`、UNKNOWN/null→null。
- 桌面应用不发系统通知；不提供发消息/作答/启动/关闭会话。
- 刷新：面板或窗口打开时 1 秒，关闭时 3 秒；独立模式的 `ps`/`lsof` 至多每 3 秒一次。
- 独立模式只显示祖先进程是 JetBrains IDE（`CFBundleIdentifier` 以 `com.jetbrains.` 开头）的 CLI；Claude 跳过 `entrypoint` 以 `sdk-` 开头的；Pi 不支持。
- 测试：插件 JUnit 4、中文反引号命名，全称词须逐支断言（见 AGENTS.md）。Swift 用 XCTest。
- 桌面应用文案中英两套，跟随系统语言。

## Review Focus

1. IDE 崩溃留下的登记文件（pid 已不存在）→ 应用删除该文件并不显示该 IDE。测试放 Task 4（`InstanceRegistry` 清理）。
2. pid 被系统复用为非 IDE 进程，或进程在但端口连不上 → 显示「连接失败 + 重试」，不显示为空列表。测试放 Task 5（`InstanceState.failed`）。
3. 会话记录文件很大（> 1 MB）且最近一次进度上报在很早以前 → 只读尾部 256 KB，找不到就没有进度，不卡顿。测试放 Task 6。
4. 同一 IDE 既有登记文件又被独立模式扫到 → 只列一次（增强优先）。测试放 Task 5（`SessionAggregator`）。
5. 令牌头缺失 / 为空 / 是正确令牌的前缀 → 403。测试放 Task 1。

---

### Task 1: 插件侧纯函数（协议）

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/desktop/DesktopProtocol.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/desktop/DesktopProtocolTest.kt`

**Interfaces:**
- Produces:
  - `const val DESKTOP_SESSIONS_PATH = "/api/imux/desktop/sessions"`, `DESKTOP_FOCUS_PATH = "/api/imux/desktop/focus"`, `DESKTOP_TOKEN_HEADER = "x-imux-token"`, `DESKTOP_PROTOCOL = 1`
  - `enum class DesktopRoute { SESSIONS, FOCUS }`；`fun desktopRouteOf(uri: String, method: String): DesktopRoute?`（GET+sessions / POST+focus，忽略 query）
  - `fun desktopTokenMatches(actual: String?, expected: String): Boolean`
  - `enum class DesktopState(val wire: String) { WORKING("working"), WAITING("waiting"), IDLE("idle") }`；`fun desktopStateOf(waiting: Boolean, running: Boolean): DesktopState`
  - `fun lastTurnWire(reason: ProgressEndReason?): String?`
  - `data class DesktopSessionView(tabId, key, agent: String, title: String, state: DesktopState, lastTurn: String?, percent: Int?, message: String?, reportedAt: Long?, unread: Boolean)`
  - `data class DesktopProjectView(id: String, name: String, path: String?, sessions: List<DesktopSessionView>)`
  - `fun sessionsJson(idePid: Long, ideName: String, projects: List<DesktopProjectView>): String`（Gson，字段名同 spec；进度为空时 `"progress": null`）
  - `data class FocusRequest(val projectId: String, val tabId: String)`；`fun parseFocusRequest(body: String): FocusRequest?`（缺字段/非 JSON → null）

- [ ] **Step 1: 写失败测试**，至少：
  - `` `只有 GET 的 sessions 与 POST 的 focus 被认领` ``：断言 GET sessions→SESSIONS、POST focus→FOCUS、POST sessions→null、GET focus→null、`/api/imux/desktop/sessions?x=1` GET→SESSIONS、其它路径→null。
  - `` `令牌缺失、为空、前缀或多一个字符都被拒绝` ``：`null`、`""`、`expected.dropLast(1)`、`expected + "x"` 各一条断言 false；`expected` 为 true。
  - `` `等待优先于运行` ``：`(true,true)`→WAITING、`(true,false)`→WAITING、`(false,true)`→WORKING、`(false,false)`→IDLE。
  - `` `上一轮结束原因映射到线上取值` ``：四个枚举值与 null 各一条。
  - `` `sessions JSON 含协议号与进度` ``：用 Gson 解析输出，断言 `protocol==1`、`ide.pid`、`projects[0].sessions[0].state=="waiting"`、`progress.percent==40`；另一条会话无进度时 `progress` 为 JsonNull。
  - `` `focus 请求缺字段时解析为空` ``：`{"projectId":"a"}`、`"x"`、`{}` → null；完整 → `FocusRequest("a","t")`。
- [ ] **Step 2:** `./gradlew test --tests 'com.github.izerui.imux.desktop.*'` → 编译失败。
- [ ] **Step 3:** 实现 `DesktopProtocol.kt`。
- [ ] **Step 4:** 同一命令 → PASS。
- [ ] **Step 5:** commit `feat(desktop): 桌面监视器协议纯函数`。

### Task 2: 插件侧登记文件

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/desktop/DesktopRegistry.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/desktop/DesktopRegistryActivity.kt`
- Modify: `src/main/resources/META-INF/plugin.xml`（追加 `applicationService` 与 `postStartupActivity`）
- Modify: `src/test/kotlin/com/github/izerui/imux/PackageLayeringSourceTest.kt`（`layers` 加 `"desktop" to 5`）
- Test: `src/test/kotlin/com/github/izerui/imux/desktop/DesktopRegistryTest.kt`

**Interfaces:**
- Produces:
  - `internal fun desktopInstancesDir(home: Path = Path.of(System.getProperty("user.home"))): Path` → `home/.imux/desktop/instances`
  - `internal fun registryJson(pid: Long, port: Int, token: String, ideName: String, pluginVersion: String): String`
  - `internal fun writeRegistry(dir: Path, pid: Long, json: String): Path`（原子写：临时文件 + move；POSIX 下设 `rw-------`，非 POSIX 文件系统忽略）
  - `internal fun deleteRegistry(dir: Path, pid: Long)`（不存在不报错）
  - `@Service(APP) class DesktopRegistry(dir: Path = desktopInstancesDir()) : Disposable { val token: String; fun publish(port: Int, ideName: String, pluginVersion: String); override fun dispose() }` — `token` = `UUID.randomUUID().toString()`；`publish` 幂等（内容相同不重写）；`dispose` 删除本进程文件。
  - `DesktopRegistryActivity : ProjectActivity`：IO 线程 `BuiltInServerManager.getInstance().waitForStart().port`（>0 才发布），`ApplicationNamesInfo.getInstance().fullProductNameWithEdition` + `ApplicationInfo.getInstance().fullVersion` 拼 ideName，插件版本取 `PluginManagerCore.getPlugin(PluginId.getId("com.github.izerui.imux"))?.version`（插件 id 以 plugin.xml 为准）。任何异常只记日志，不影响工程打开。

- [ ] **Step 1: 写失败测试**（用 `TemporaryFolder`）：
  - `` `登记文件写到 instances 目录且只有本人可读写` ``：断言路径为 `<dir>/<pid>.json`、内容含 port/token/protocol、POSIX 权限 == `rw-------`。
  - `` `重复发布相同内容不改动文件` ``：两次 publish 后 lastModified 不变（先把文件时间设到过去再比）。
  - `` `释放服务时删除本进程的登记文件，不碰别的进程` ``：目录里预放 `1.json`，dispose 后本 pid 文件不在、`1.json` 仍在。
  - `` `删除不存在的登记文件不报错` ``。
- [ ] **Step 2:** 运行 → 失败。
- [ ] **Step 3:** 实现两个文件，plugin.xml 注册，layering 加 `desktop`。
- [ ] **Step 4:** `./gradlew test --tests 'com.github.izerui.imux.desktop.*' --tests 'com.github.izerui.imux.PackageLayeringSourceTest' --tests 'com.github.izerui.imux.PluginXmlRegistrationTest'` → PASS。
- [ ] **Step 5:** commit `feat(desktop): IDE 启动时登记桌面监视器入口`。

### Task 3: 插件侧接口与跳转

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/desktop/DesktopHandler.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/desktop/DesktopSnapshot.kt`
- Modify: `src/main/kotlin/com/github/izerui/imux/terminal/TerminalHost.kt`（只新增 `focusOpenTab`）
- Modify: `src/main/resources/META-INF/plugin.xml`（追加 `httpRequestHandler`）
- Test: `src/test/kotlin/com/github/izerui/imux/desktop/DesktopSnapshotTest.kt`

**Interfaces:**
- Consumes: Task 1 全部；Task 2 `DesktopRegistry.token`。
- Produces:
  - `TerminalHost.fun focusOpenTab(tabId: String): Boolean`（EDT；找到已开标签 → 复用私有 `openSelected(file)` → `invokeLater` 里 `scrollToBottom`；找不到返回 false，**不打开新标签**）。
  - `internal data class TabFacts(tabId: String, key: String, agent: AgentType, title: String?, running: Boolean, unread: Boolean, progress: ProgressSnapshot)`
  - `internal fun sessionViewOf(f: TabFacts): DesktopSessionView` — 标题为空用 `ImuxBundle.message("session.default", key.take(8))`；waiting 取 `progress.waiting`；进度取 `progress.progress` 与 `reportedAt`。
  - `internal fun collectProject(project: Project): DesktopProjectView`（EDT 调用；`id = project.locationHash`，数据来自 `TerminalHost.openTabsByTabId()`、`tabTitleOf`、`agentTypeOfTab`、`SessionMonitor.runningIds`/`isUnread`、`TurnProgressStore.snapshot`）。
  - `DesktopHandler : HttpRequestHandler`：`isSupported` 用 `desktopRouteOf`；令牌不符 403；SESSIONS 在 EDT 收集全部打开的工程（跳过 disposed/default），发 200 JSON；FOCUS 解析 body（null→400），按 `locationHash` 找工程（无→404），EDT 上 `ProjectUtil.focusProjectWindow(project, true)` 后 `focusOpenTab`（false→404），成功后 `SessionMonitor.clearUnread(key)`，200。`focusProjectWindow` 的签名实现前用 262 jar `javap` 确认；不存在则用 `WindowManager.getFrame(project)?.toFront()` + `IdeFocusManager.getInstance(project).requestFocus(frame, true)`。

- [ ] **Step 1: 写失败测试** `DesktopSnapshotTest`：
  - `` `等待中的标签映射为 waiting 并带进度` ``
  - `` `无标题标签用默认标题` ``
  - `` `运行中但不等待映射为 working，空闲映射为 idle` ``：两条断言。
- [ ] **Step 2:** 运行 → 失败。
- [ ] **Step 3:** 实现；plugin.xml 注册 handler。
- [ ] **Step 4:** `./gradlew test` 全量 → PASS；`mcp__idea__build_project` 无错误；`lint_files` 新文件与 `TerminalHost.kt` 无新告警。
- [ ] **Step 5: 真机验证**：`./gradlew runIde`（或 dev.sh），打开一个工程并开一个 Claude 会话，然后
  `TOKEN=$(jq -r .token ~/.imux/desktop/instances/*.json); PORT=$(jq -r .port ...); curl -H "x-imux-token: $TOKEN" localhost:$PORT/api/imux/desktop/sessions` → JSON 含该会话；
  无令牌 → 403；`curl -X POST ... focus -d '{"projectId":"…","tabId":"…"}'` → 窗口与标签被选中；关掉标签后同一请求 → 404 且没有新标签出现。
- [ ] **Step 6:** commit `feat(desktop): 会话状态与跳转接口`。

### Task 4: 桌面应用骨架、模型、登记目录

**Files:**
- Create: `desktop/macos/Package.swift`（目标 `ImuxMonitorCore`（库）、`ImuxMonitor`（可执行）、`ImuxMonitorCoreTests`；platforms `.macOS(.v14)`）
- Create: `desktop/macos/Sources/ImuxMonitorCore/Model.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/InstanceRegistry.swift`
- Create: `desktop/macos/Sources/ImuxMonitor/main.swift`（占位，Task 7 替换）
- Test: `desktop/macos/Tests/ImuxMonitorCoreTests/InstanceRegistryTests.swift`

**Interfaces:**
- Produces:
  - `enum SessionState: String, Codable { case working, waiting, idle }`
  - `struct MonitoredSession: Identifiable, Equatable { id: String; tabId: String?; agent: String; title: String; state: SessionState; lastTurn: String?; percent: Int?; message: String?; unread: Bool }`
  - `struct MonitoredProject: Identifiable, Equatable { id: String; name: String; path: String?; sessions: [MonitoredSession] }`
  - `enum InstanceMode { case enhanced(port: Int, token: String), standalone }`
  - `enum InstanceStatus: Equatable { case ok, failed(String) }`
  - `struct IdeInstance: Identifiable, Equatable { id: Int32 /*pid*/; name: String; appPath: String?; mode: InstanceMode; status: InstanceStatus; projects: [MonitoredProject] }`
  - `struct RegistryEntry: Codable, Equatable { pid: Int32; port: Int; token: String; ideName: String; pluginVersion: String?; protocol: Int }`
  - `struct InstanceRegistry { init(dir: URL, isAlive: (Int32) -> Bool = { kill($0, 0) == 0 }); func load() -> [RegistryEntry] }` — 解析失败的文件跳过；`protocol != 1` 跳过；pid 不活的删除文件并跳过。
  - `func menuBarSummary(_ instances: [IdeInstance]) -> (waiting: Int, working: Int)`

- [ ] **Step 1: 写失败测试**：`testLoadsValidEntries`、`testDeletesEntriesOfDeadProcesses`（isAlive 注入返回 false → 文件被删、结果为空）、`testSkipsUnknownProtocolAndBrokenJson`、`testSummaryCountsWaitingAndWorkingSeparately`（构造 1 waiting + 2 working + 1 idle → (1,2)）。
- [ ] **Step 2:** `cd desktop/macos && swift test` → 失败。
- [ ] **Step 3:** 实现。
- [ ] **Step 4:** `swift test` → PASS。
- [ ] **Step 5:** commit `feat(desktop-app): 桌面监视器骨架与登记目录读取`。

### Task 5: 增强模式客户端与汇总

**Files:**
- Create: `desktop/macos/Sources/ImuxMonitorCore/PluginClient.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/SessionAggregator.swift`
- Test: `desktop/macos/Tests/ImuxMonitorCoreTests/PluginClientTests.swift`, `SessionAggregatorTests.swift`

**Interfaces:**
- Consumes: Task 4 模型。
- Produces:
  - `func decodeSessions(_ data: Data) throws -> [MonitoredProject]`（spec 的 JSON；未知字段忽略）
  - `protocol HTTPTransport { func send(_ req: URLRequest) async throws -> (Data, Int) }`；`struct PluginClient { init(transport: HTTPTransport = URLSessionTransport()); func sessions(_ e: RegistryEntry) async throws -> [MonitoredProject]; func focus(_ e: RegistryEntry, projectId: String, tabId: String) async throws -> Bool /*404→false*/ }`，超时 2 秒。
  - `func aggregate(enhanced: [(RegistryEntry, Result<[MonitoredProject], Error>)], standalone: [IdeInstance]) -> [IdeInstance]` — 失败 → `status: .failed(描述)`、`projects: []`；standalone 中 pid 已在 enhanced 的丢弃；按 IDE 名、工程名排序。

- [ ] **Step 1: 写失败测试**：`testDecodesSpecSample`（spec 样例 JSON → state/percent/lastTurn 正确）、`testFocus404ReturnsFalse`、`testSendsTokenHeader`（假 transport 断言 header `x-imux-token`）、`testFailedInstanceIsShownAsFailedNotEmpty`、`testStandaloneDuplicateOfEnhancedIsDropped`。
- [ ] **Step 2–4:** `swift test` 失败 → 实现 → 通过。
- [ ] **Step 5:** commit `feat(desktop-app): 增强模式客户端与汇总`。

### Task 6: 独立模式数据源

**Files:**
- Create: `desktop/macos/Sources/ImuxMonitorCore/Standalone/ProcessTree.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/Standalone/ClaudeSource.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/Standalone/CodexSource.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/Standalone/ProgressScanner.swift`
- Create: `desktop/macos/Sources/ImuxMonitorCore/Standalone/StandaloneScanner.swift`
- Test: `desktop/macos/Tests/ImuxMonitorCoreTests/StandaloneTests.swift`（fixtures 用测试内字符串写临时文件）

**Interfaces:**
- Produces:
  - `struct ProcInfo { pid: Int32; ppid: Int32; path: String; args: String }`；`func parsePs(_ out: String) -> [ProcInfo]`（`ps -axo pid=,ppid=,comm=` 输出）；`func ideAncestor(of pid: Int32, procs: [Int32: ProcInfo], isJetBrainsApp: (String) -> String?) -> (pid: Int32, appPath: String)?` — `isJetBrainsApp` 接收可执行路径，返回 `.app` 路径（读 `Info.plist` 的 `CFBundleIdentifier` 前缀 `com.jetbrains.`），可注入。
  - `struct ClaudeRuntime: Decodable { pid: Int32; sessionId: String; cwd: String?; status: String?; name: String?; entrypoint: String? }`；`func claudeState(_ status: String?) -> SessionState`（waiting→waiting、busy/shell→working、其它→idle）；`func loadClaudeRuntimes(dir: URL) -> [ClaudeRuntime]`（跳过 `sdk-` 前缀）。
  - `func claudeTranscriptURL(home: URL, cwd: String, sessionId: String) -> URL` — `cwd` 中 `/` 与 `.` 替换为 `-`：`/Users/a/github/imux` → `-Users-a-github-imux`。
  - `func latestProgress(in url: URL, tailBytes: Int = 262_144) -> (percent: Int, message: String)?` — 读尾部，逐行倒序：Claude 行含 `"name":"mcp__imux_session__report_progress"` 取 `input`；Codex 行 `payload.type=="function_call"` 且 `name=="report_progress"` 且 `namespace=="mcp__imux_session"`，`arguments` 是 JSON 字符串。首个不完整行丢弃。
  - `func codexState(tail lines: [String]) -> SessionState` — 倒序找到第一个 `event_msg` 的 `task_started`（→working）或 `task_complete`/`turn_aborted`（→idle），都没有 → idle。
  - `func codexRolloutPath(lsofOutput: String) -> String?`（`lsof -Fn -p <pid>` 输出里匹配 `/.codex/sessions/` 且以 `.jsonl` 结尾的 `n` 行）
  - `struct StandaloneScanner { init(home: URL, run: (String, [String]) -> String = shell); func scan(excludingIdePids: Set<Int32>) -> [IdeInstance] }` — 组装：IDE 名取 `.app` 文件名去后缀；工程 = cwd（`name` = 最后一级目录，`id` = cwd）；会话 `tabId = nil`；`mode: .standalone`。Codex 进程识别：`comm` 末段为 `codex`。

- [ ] **Step 1: 写失败测试**：`testParsesPs`、`testFindsJetBrainsAncestorAndIgnoresTerminalApps`（链 claude→zsh→idea 命中；claude→zsh→iTerm 不命中）、`testClaudeStatusMapping`（四个状态各一条）、`testSkipsHeadlessClaude`、`testTranscriptPathEncoding`、`testLatestProgressClaude`、`testLatestProgressCodex`、`testLatestProgressOnlyReadsTail`（2 MB 填充 + 早期上报 → nil；末尾上报 → 命中）、`testCodexStateFromEvents`（started→working；started 后 complete→idle；aborted→idle）、`testRolloutPathFromLsof`。
- [ ] **Step 2–4:** `swift test` 失败 → 实现 → 通过。
- [ ] **Step 5:** 真机冒烟：写一个临时 `swift run` 调试入口或单测外脚本打印 `StandaloneScanner(home:).scan(excludingIdePids: [])`，确认当前这个 IDEA 里的 Claude 会话出现且状态正确（不提交该脚本）。
- [ ] **Step 6:** commit `feat(desktop-app): 独立模式读取 Claude 与 Codex 状态`。

### Task 7: 界面、轮询、跳转、打包

**Files:**
- Create: `desktop/macos/Sources/ImuxMonitor/ImuxMonitorApp.swift`（替换 main.swift）
- Create: `desktop/macos/Sources/ImuxMonitor/MonitorStore.swift`
- Create: `desktop/macos/Sources/ImuxMonitor/Views/PanelView.swift`, `SessionRow.swift`, `MenuBarLabel.swift`
- Create: `desktop/macos/Sources/ImuxMonitor/Jump.swift`
- Create: `desktop/macos/Resources/en.lproj/Localizable.strings`, `desktop/macos/Resources/zh-Hans.lproj/Localizable.strings`, `desktop/macos/Resources/Info.plist`
- Create: `desktop/macos/build-app.sh`
- Create: `desktop/macos/README.md`

**Interfaces:**
- Consumes: Task 4–6 全部。
- Produces:
  - `@MainActor @Observable final class MonitorStore { var instances: [IdeInstance]; var panelVisible: Bool; func start(); func refreshNow(); func retry(_ pid: Int32); func jump(_ instance: IdeInstance, _ project: MonitoredProject, _ session: MonitoredSession) async -> JumpOutcome }` — 定时器间隔按 `panelVisible` 取 1s/3s；登记目录用 `DispatchSource.makeFileSystemObjectSource` 监听变化立即刷新；网络与 ps 在后台 Task。
  - `enum JumpOutcome { case ok, notFound, failed }`；跳转：`NSRunningApplication(processIdentifier:)?.activate()` → 增强模式 `focus`（false→notFound，并 `refreshNow()`）；独立模式 `open -a <appPath> <project.path>`。
  - 菜单栏：`MenuBarExtra(content:label:)`，`.menuBarExtraStyle(.window)`；label：有 waiting → `bell.badge` + 数字，有 working → `circle.dotted`（动画可选），否则 `square.stack`。
  - 面板：按 IDE→工程分组；行显示 CLI 名、标题、状态文字与颜色、`percent%` 进度条与说明、未读圆点、`lastTurn` 为 interrupted/failed 时的小标记；独立模式实例旁标注「独立模式：无法定位到具体标签」；失败实例显示错误与「重试」按钮；空状态文案；底部「在窗口中打开」（`openWindow(id: "overview")`，`Window` 场景复用同一 `PanelView`）、「开机自启」开关（`SMAppService.mainApp.register()/unregister()`，状态读 `.status`）、「退出」。
  - `build-app.sh`：`swift build -c release` → 组装 `build/Imux Monitor.app`（`Contents/MacOS/ImuxMonitor`、`Info.plist`（`LSUIElement=true`、`CFBundleIdentifier=com.github.izerui.imux.monitor`、`LSMinimumSystemVersion=14.0`、`CFBundleLocalizations=[en, zh-Hans]`）、`Resources/*.lproj`）→ `codesign --force -s - ` 做本地临时签名（`SMAppService` 需要）。
  - 文案用 `String(localized:)`，键在两份 `.strings` 中一一对应。

- [ ] **Step 1:** 实现 store、视图、跳转、资源、脚本。
- [ ] **Step 2:** `swift build` 无错误；`swift test` 仍全绿。
- [ ] **Step 3:** 写一条测试 `testLocalizationKeysMatch`（读两份 `.strings` 的键集合相等）并通过。
- [ ] **Step 4: 真机验证**（runIde 的沙盒 IDE 装了新插件，日常 IDEA 未装 → 正好两种模式都覆盖）：`./build-app.sh && open "build/Imux Monitor.app"`，逐条确认并截图：菜单栏图标出现；沙盒 IDE 的会话以增强模式出现、点击后切到对应标签；日常 IDEA 里本会话以独立模式出现、点击切到工程窗口；让一个会话弹出权限确认 → 菜单栏数字变 1；退出沙盒 IDE → 它从列表消失；`kill -9` 沙盒 IDE → 下一次刷新内消失且登记文件被删；开机自启开关能开能关（`SMAppService.mainApp.status` 来回变化）；「在窗口中打开」可用；系统语言英文下文案为英文。
- [ ] **Step 5:** commit `feat(desktop-app): 菜单栏面板、总览窗口与跳转`。

### Task 8: 文档与收尾

**Files:**
- Modify: `README.md`、`docs/guide.md`（新增「桌面监视器（macOS）」一节：作用、两种模式差别、Pi/Codex 在独立模式下的局限、构建命令 `desktop/macos/build-app.sh`、首次打开方式）
- Modify: `.gitignore`（忽略 `desktop/macos/.build/`、`desktop/macos/build/`）

- [ ] **Step 1:** 写文档；确认 `src/main/resources/messages/` 无需改动（插件侧未新增用户可见文案，仅默认标题复用已有 `session.default`）。
- [ ] **Step 2:** `./gradlew test` 与 `cd desktop/macos && swift test` 全绿；`./gradlew verifyPlugin`（若 `.verify/ides/` 存在）无 Critical。
- [ ] **Step 3:** commit `docs: 桌面监视器使用说明`，同时提交 spec 与本计划。
- [ ] **Step 4:** 交付汇报逐项过 AGENTS.md 清单（入口、说话触发：不涉及、三个 CLI、手机桥接：不涉及、三平台、多语言、文档宣传：宣传视频未改需告知用户、有进有出）。
