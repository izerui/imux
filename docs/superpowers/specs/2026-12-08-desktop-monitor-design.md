# imux 桌面监视器（macOS 菜单栏应用）设计

## 意图

用户常同时开着多个 IDEA 工程，每个工程里有若干 imux 会话（Claude Code / Codex / Pi）在跑。
两个场景：

1. 在别的软件里干活时，想随时瞄一眼：有没有会话在等我、谁还在跑、跑到哪了。
2. 工程多的时候，想要一个总览页挨个管。

两种场景下，点一下某个会话，都要切到对应的 IDEA 窗口并选中那个会话标签。

**独立性（用户明确要求）**：这是一个独立应用，不能影响 imux 插件自身。具体落实为：
- 桌面应用不依赖插件也能工作（「独立模式」：直接读 CLI 留在本机的状态与会话文件）。
- 插件只**新增**一个只读的状态接口 + 一个只选中已开标签的跳转接口（「增强模式」），现有功能、现有代码逻辑一律不改；
  对现有文件的唯一改动是在 `plugin.xml` 里挂上新的 handler / service。
- 桌面应用对每个 IDE 自动判断：该 IDE 有新接口就走增强模式，没有就退回独立模式。

成功的样子：不用切回 IDEA，看菜单栏就知道有没有会话在等自己；点进去一步到位。

## 目标

- macOS 菜单栏常驻图标：有「等你确认」的会话时显示数量，有会话在干活时有区分（图标变化）。
- 点图标展开面板：按「要不要你管」分组（等你确认 → 做完待看 → 干活中 → 空闲）列出全部 imux 打开着的会话标签（实现后调整，见文末），
  每行显示：CLI 类型、会话标题、状态（干活中 / 等你确认 / 空闲；上一轮被中断或失败时附一个小标记）、进度百分比与进度说明、是否有未读。
- （用户后来决定：不要独立总览窗口，只保留菜单栏面板。）
- 点击任一会话：IDE 窗口来到前台，该会话标签被选中（并按插件现有行为滚到底、清未读）。
- 多个 IDE 实例同时开着（IDEA、IDEA EAP、其它装了 imux 的 JetBrains IDE）都能看到。

## 非目标

- 不显示历史会话、不显示没开标签的会话；只显示 imux 当前打开着的会话标签。
- 不在桌面应用里发消息、作答确认、启动/关闭会话（只看和跳转）。
- 不做 Windows / Linux 版本（插件侧接口三平台通用，桌面应用只做 macOS，文档写明）。
- 不发系统通知：插件已经在会话等待确认、回合完成时发 macOS 系统通知，桌面应用再发就重复了。
- 不支持没装 imux 的 IDE、系统终端里直接跑的 CLI。

## 反目标（技术上能用也算失败）

- 常驻后台明显耗电、耗 CPU，或让 IDE 变卡。
- 状态与 IDE 里看到的不一致（IDE 显示在等确认，菜单栏却说空闲）。
- IDE 关了、崩了以后菜单栏还挂着它的「幽灵」会话。
- 本机任意进程都能调「跳转」接口（需要令牌）。

## 约束

- 插件只支持 IntelliJ Platform 262+；HTTP 接口挂在 IDE 内置服务器上（沿用 `HttpRequestHandler`，同 `PiSessionReportHandler`）。
  内置服务器只接受本机回环访问（父类 `isAccessible` 保证），但本机任意进程都能打进来，所以接口要令牌。
- 本机：Xcode / Swift 6.2，macOS 26，Apple Silicon。
- AGENTS.md 的交付清单（入口、三个 CLI、手机桥接、三平台、多语言、文档宣传、有进有出）全部要过。

## 方案比较（用户已选 A；并选定「独立应用 + 插件小接口」）

| 方案 | 说明 | 取舍 |
|---|---|---|
| **A. 原生 Swift 菜单栏应用（已选）** | SwiftUI 界面 + 自己的 `NSStatusItem` / 面板（最初用 `MenuBarExtra`，见文末），通过 HTTP 访问各 IDE | 体积小、常驻省资源、菜单栏/激活窗口原生；只能 macOS |
| B. Electron | 网页技术跨平台 | 一两百 MB、常驻吃内存，菜单栏体验差；用户只要本机 |
| C. 只在插件里做总览 | 不出独立应用 | 在别的软件里干活时看不见，不解决核心场景，否掉 |

数据来源另比较过：只读 CLI 文件（不改插件，但跳不到具体标签、看不到 Pi、Codex 等待态不准）／只靠插件接口（精确，但旧版插件下完全不能用）。
用户选两者结合：独立模式兜底，增强模式优先。

## 设计

### 1. 插件侧：登记自己

- 应用级服务，IDE 启动（内置服务器起来后）写一个登记文件：
  `~/.imux/desktop/instances/<IDE 进程 pid>.json`，权限 0600，内容：
  `{ "pid", "port", "token", "ideName"（如 "IntelliJ IDEA 2026.2"）, "protocol": 1 }`。（不写插件版本：读它的平台 API 都是 Internal，会被插件验证器报出。）
- 令牌：每次 IDE 启动随机生成（同 `PiReportTokenHolder` 的做法）。
- IDE 正常退出时删除文件（应用级 `Disposable`）；崩溃留下的文件由桌面应用按「pid 不存在 / 连不上」清理。
- 内置服务器端口变化（极少）时重写文件。

### 2. 插件侧：两个接口

前缀 `/api/imux/desktop/`，请求头 `x-imux-token` 必须与登记文件中的令牌完全相等，否则 403（判定抽成纯函数并测试，同 `piReportTokenMatches`）。

- `GET /api/imux/desktop/sessions` → 当前 IDE 所有打开着的工程，每个工程的打开标签：
  ```json
  { "protocol": 1, "ide": {"pid":123, "name":"IntelliJ IDEA 2026.2"},
    "projects": [ { "id": "<projectLocationHash>", "name": "imux", "path": "/Users/…/imux",
      "sessions": [ { "tabId": "<tabId>", "key": "<sessionKey>", "agent": "claude|codex|pi", "title": "…",
        "state": "working|waiting|idle", "lastTurn": "normal|interrupted|failed" | null,
        "progress": {"percent": 40, "message": "…", "reportedAt": 1733…} | null,
        "unread": true, "selected": false } ] } ] }
  ```
  数据来源：`TerminalHost.openTabsByTabId()`（打开的标签）、`SessionMonitor`（运行/干活、未读、标题）、`TurnProgressStore.snapshot()`（进度、等待、结束原因）。
  状态映射：`waiting` 优先 → `working`（以 `SessionMonitor` 的 `runningIds` 为准，与 IDE 标签转圈、窗口标题同源，含后台任务）→ 其余 `idle`。
  不设「已结束」：CLI 退出时插件会自动关标签（`TerminalHost.closeTabWhenTerminated`），这种状态在列表里只会闪一下；
  改为用 `ProgressSnapshot.endReason` 给出 `lastTurn`（上一轮正常 / 被中断 / 失败）。（实现者决定，经审阅后改）
  在 EDT 读、组装后在 IO 线程序列化，不阻塞请求线程过久。
- `POST /api/imux/desktop/focus`，body `{ "projectId", "tabId" }` →
  用 `tabId` 定位，因为会话 key 会在落盘、`/clear`、`/new` 时改变，tabId 在标签存续期内不变；
  把该工程的窗口带到前台（平台公开 API，如 `ProjectUtil.focusProjectWindow` / `IdeFocusManager`），
  然后**只选中已打开的标签**（新写一条路径：按 tabId 找到已打开的标签 → 选中 → 滚到底 → 清未读），返回 200；
  找不到返回 404。不复用 `SessionMonitor.openSession`：它走 `openResume`，标签已关时会重新启动会话（违反「不启动会话」），
  且对还没落盘的新会话（pending key）查不到。
- macOS 不允许后台进程抢前台，所以**桌面应用自己负责激活 IDE 进程**（见下），插件只负责把正确的窗口/标签摆好。

### 3. 桌面应用（通用部分）

- 位置：仓库 `desktop/macos/`，Swift Package（不建 Xcode 工程），`swift build -c release` 后用脚本组装成
  `Imux Monitor.app`（`Info.plist` 设 `LSUIElement=YES`，只在菜单栏出现、不占 Dock）。最低 macOS 14。
  不签名、不公证，本机自用；README 写明首次打开方式。
- 发现：监视 `~/.imux/desktop/instances/` 目录（文件系统事件 + 启动时扫描），每个文件一个 IDE 实例。
- 刷新：对每个实例 `GET sessions`。面板/窗口打开时每 1 秒一次，关着时每 3 秒一次（本机回环请求，开销可忽略；
  需要菜单栏数字实时，所以关着也要拉）。
- 连不上：先看 pid 是否还活着；进程不在 → 删掉登记文件、移除该实例；进程在但请求失败 → 该实例显示「连接失败」
  并带「重试」按钮，不冒充为空列表。
- 跳转：点击 → `NSRunningApplication(processIdentifier: pid).activate()` 把 IDE 拉到前台 → `POST focus`。
  失败（404 / 连不上）在该行提示，并立即刷新列表。
- 菜单栏图标：imux 插件自己的图标画成一张会动的小脸（实现后调整，见文末）。右下角圆点报最急的一档：橙（等你确认，旁边写数量）> 绿（做完待看）> 蓝（干活中）；都没有时无圆点。
  没有任何 IDE 实例时面板显示空状态说明（「没有发现开着 imux 的 IDE」）。
- 面板底部：退出。（用户后来决定：不要开机自启、不要「在窗口中打开」。）
- 文案：中文 + 英文（`Localizable.xcstrings` 或 `.strings`），跟随系统语言。

### 3b. 独立模式（IDE 没有新接口时）

只覆盖 IDE 内运行的 CLI 进程；判断方法：从 CLI 进程沿父进程链（`ps -o ppid=`/`sysctl`）向上找，
遇到可执行文件位于某个 `.app` 包内且是 JetBrains IDE（`Contents/Info.plist` 的 `CFBundleIdentifier` 以 `com.jetbrains.` 开头）即归属该 IDE；
找不到 IDE 祖先的进程不显示。分组：IDE（pid）→ 工程（CLI 的 cwd）。

- **Claude Code**：`~/.claude/sessions/<pid>.json`（字段 `pid`、`sessionId`、`cwd`、`status`：busy/shell/idle/waiting、`name`、`kind`、`entrypoint`）。
  `entrypoint` 以 `sdk-` 开头的无头进程跳过（插件自己的审查/轨迹进程）；pid 已不存在的跳过。
  状态映射：waiting → 等你确认；busy/shell → 干活中（与插件 `runningIds` 一致，含后台任务）；idle → 空闲。
  标题：插件的会话标题拿不到，用 `name` 字段，或会话文件里首条用户消息截断。
- **进度**：在会话记录文件（Claude：`~/.claude/projects/<cwd 编码>/<sessionId>.jsonl`）里从尾部往回找最近一次
  `report_progress`（`mcp__imux_session__report_progress`）工具调用的 `percent` / `message`。只读尾部若干 KB，按文件修改时间缓存。
- **Codex**：`ps` 找 IDE 下的 codex 进程，`lsof -p <pid>` 找它正在写的 `~/.codex/sessions/**/rollout-*.jsonl`；
  从尾部事件推断 干活中 / 空闲（这一轮开始未结束 = 干活中）；等你确认可能认不出，按空闲显示（已知局限）。进度同样从记录里找 `report_progress` 调用。
- **Pi**：独立模式不支持（Pi 只向插件上报，本机无可读状态），文档写明。
- **跳转**：只能到工程窗口——用 IDE 自带的启动器 `<IDE.app>/Contents/MacOS/<可执行文件> <工程根目录>`（工程根 = 从 CLI 工作目录往上第一个含 `.idea` 的目录），IDE 会把已打开的该工程窗口提到前台；不能选中具体标签。实测 `open -a` 在多个工程合并成窗口标签时切不过去。
- 刷新节奏同通用部分；`ps`/`lsof` 调用只在独立模式实例存在时进行，且节流（例如每 3 秒）。
- 同一 IDE 若已走增强模式，则不再对它做独立模式扫描，避免重复列出。

### 4. 交付清单逐项

- 入口：新入口就是桌面应用本身；插件 UI 不加入口（v1）。设置页不加开关——接口有令牌保护，不开放给外部。
  （若需要，后续可在设置页加「允许桌面监视器」开关。）
- 说话就能触发：本功能是只读监视 + 跳转，不涉及 MCP 工具。
- 三个 CLI：增强模式下三者都支持，状态与 IDE 内一致；独立模式下 Claude 完整支持，Codex 不认等待态，Pi 不支持（应用内与文档都写明）。
- 手机桥接：不涉及。
- 三平台：插件侧登记文件与接口三平台通用（路径用 `user.home`）；桌面应用只 macOS，文档写明。
- 多语言：插件侧无新增用户可见文案（如有日志之外的提示，同步 `messages/` 全部语言）；桌面应用中英两套。
- 文档宣传：`README.md`、`docs/guide.md` 增加「桌面监视器」一节（构建与使用）；宣传视频暂不改，交付时向用户说明。
- 有进有出：应用可退出；实例连接失败可重试；IDE 退出后该实例从列表消失。

## 留给实现者决定

- Swift 侧并发模型（`async/await` + `@Observable` 即可）、具体图标选择、行布局细节。
- 插件侧类与文件命名，放在新包 `desktop/` 下。
- 测试：插件侧路径判定、令牌校验、状态映射、JSON 组装用 JUnit 4 纯函数测试；
  Swift 侧对登记文件解析、状态汇总（菜单栏数字）做单元测试。

## 实现后的调整（按用户反馈）

- **面板分组**：从「IDE → 工程」改为按「要不要你管」分四组：等你确认 → 做完待看 → 干活中 → 空闲（空闲压成单行）。
  「做完待看」= 空闲且未读（插件 `SessionMonitor.isUnread`），只有增强模式有；基础模式读不到「看没看过」，不做猜测。
  工程多时顶部有工程标签（含「全部」），标签下迷你进度条按同一优先级着色。原因：用户要的是「瞄一眼知道谁要我管」，按 IDE 分会让两层标题喧宾夺主。
- **菜单栏图标与面板**：不用 `MenuBarExtra`，改为自己的 `NSStatusItem` + 面板（`StatusBarController`）。原因：`MenuBarExtra` 的面板只能左对齐图标，用户要求居中自适应。
  自己补齐了系统原来负责的行为：点图标开关、点外面 / Esc / 失焦 / 跳转后收起、打开期间图标按下、弹出后键盘可用。
- **图标**：菜单栏与应用图标都用 imux 插件自己的图标（`pluginIcon.svg` 的图形），不用 SF Symbols、也不借用 IDEA 图标（JetBrains 商标）。
- **基础模式会话名**：取法与 IDE 标签一致（`/rename` 名 → CLI 自动标题 → 最后一句用户消息），不用 `~/.claude/sessions/<pid>.json` 里 `name` 那个内部代号。
- **滚动条**：列表放得下时关闭滚动（系统设成「始终显示滚动条」时，动画中内容短暂变高会让滚动条闪）。切换工程标签用整页淡入淡出（不逐行挪动，避免重影）。

