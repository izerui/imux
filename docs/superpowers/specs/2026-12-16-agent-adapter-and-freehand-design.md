# 智能体适配层与接入 freehand

## 一、为什么做

用户的目的：**让 imux 支持更多智能体**。freehand（微软开源，0.1.5）是第四个，但不只是"多接一家"，要当成以后接第五、第六家的样板。

现状：imux 有 52 个代码文件直接写着按 Claude Code / Codex / Pi 分支的逻辑（36 处三家并列的 `when`，73 处"是不是某一家"的判断）。每个功能都认识三家各自的细节，加第四家就要满项目找、逐处补，漏一处不会报错，只会被悄悄当成别家处理。

所以本项目分两件事：
1. 建一套**智能体适配层**：每家一个适配器，把"各家怎么做"关在里面，上层功能只说"要做什么"。
2. 用这套适配层**接入 freehand**，顺带验证它对第四家是否好用。

## 二、目标、非目标、反目标

**目标**
- 上层功能（终端、会话面板、轮次、手机、结对、先聊再做、用量、消息导航、会话信息……）不再出现"如果是某一家"的判断，改为调用适配器或看能力开关。
- 加一个新智能体的工作量收敛为：写一个适配器 + 填能力开关 + 图标文案，不需要改上层功能。
- freehand 在 macOS、Linux 上，每一项功能至少达到 Claude Code / Codex / Pi 其中一家的水平（逐项结论见第七节）。
- 三家（Claude Code、Codex、Pi）的行为在整个过程中保持不变。

**非目标**
- freehand 支持 Windows（freehand 本身拒绝在 Windows 上运行，只能在 WSL 里跑）。只做"不支持"的明确提示。
- freehand 的缓存保温（它只在执行长命令时自带保温，且只对 Anthropic 接口；imux 不为它做按钮）。**2026-12-17 已改为支持，见 2026-12-17-freehand-cache-keepalive-design.md。**
- Codex 的保温或缓存时长设置（另议，不在本项目）。
- 为旧版 IntelliJ Platform 做兼容（项目只支持 262+）。

**反目标**（技术上能跑，但发生了就算失败）
- 三家中任何一家的启动命令、会话识别、轮次判断、手机消息、用户设置发生了变化。
- 对外扩展点的已编译调用方（别的插件）在新版 imux 下出错。
- 往任何智能体（Claude Code / Codex / Pi / freehand）的全局配置写任何东西。
- 替 freehand 预先创建会话文件夹、再让它续聊（用户明确禁止）。
- imux 注入给 freehand 的代码泄漏进 AI 执行的命令（比如影响工程里的 Python 程序）。
- 注入失效时 freehand 无法启动（失效只能是"少了某项能力"，不能是"整个用不了"）。

## 三、约束（不能改的）

1. **对外扩展点二进制兼容。** `plugin.xml` 开放了 `terminalLaunchContributor`、`sessionDecorator`、`implicitUsageSupplement` 三个扩展点，外部插件按已发布的签名编译：
   - `TerminalLaunchContributor.prepare(project, tabId, agentType: AgentType)` 签名不变；
   - `TerminalLaunchContribution` 已有的构造参数与字段（含 `piExtensions`、`claudeSettings`、`claudePluginDirs`）不删不改，新增字段沿用现有做法：加默认参数，并保留一个 `@Deprecated(level = HIDDEN)` 的旧签名构造方法；
   - `AgentType` 是公开枚举，只能**新增**常量，已有常量和属性不改名不删除。
   - 已知后果：外部插件若对 `AgentType` 写了不带 `else` 的 `when`，遇到 `FREEHAND` 会抛异常。imux 无法替它们处理，在发布说明里写明。
2. **已保存的设置不变。** `ImuxSettings` 里 `claudeEnabled`、`codexEnabled`、`piEnabled` 等字段名与含义不变；freehand 新增自己的字段，适配器负责把"某智能体开没开"映射到对应字段。
3. **三家的启动命令逐字不变。** 现有测试（`AgentCommandTest`、结对、一次性命令等）把命令逐字钉住，迁移时这些测试不许改预期值。
4. **对外的名字不变。** `imux_session` 工具里结对伙伴的取值 `claude` / `codex` / `pi`、手机端文案、文档用词保持；freehand 只做新增（取值 `freehand`）。
5. 不改任何智能体的全局配置（含 `~/.freehand/config.json`）；freehand 会话文件夹由 freehand 自己创建。
6. 仓库规矩照旧：JUnit 4、中文测试名、测试名有"三个 / 各 / 都"等全称词时每一支独立断言（这次会出现大量"三个"改"四个"）；读源文件的结构测试用 `SourceCode`，被读文件进 `tasks.test` 的 `inputs`；反射规则见 `AGENTS.md`。

## 四、方案取舍

考虑过三种：

| 方案 | 做法 | 取舍 |
|---|---|---|
| A. 只接 freehand | 52 个文件里逐处补分支 | 最快；但下一家照样满项目找，不符合"支持更多智能体"的目的 |
| B. 开关 + 局部抽接口 | 先做能力开关，再把最散的两块（接工具服务、读会话记录）改成每家一个实现，然后接 freehand | 风险分块可控；但启动、轮次等仍是分支 |
| C. 完整适配层 | 所有按智能体的差异都进适配器 | 最干净；一次性搬三家风险最大 |

**用户选定：目标是 C（完整适配层），分阶段走；后又决定先做完适配层再接 freehand（见第六节）。** 每个阶段单独可交付，三家始终可用；某阶段搬不动就停在该阶段。

## 五、适配层设计

### 5.1 原则

- 接口按 **imux 要做的事**定义，不按各家提供了什么定义。各家参数、插件、文件格式的差异都关在适配器里。
- 某家没有的功能，适配器回答"不支持"（能力开关为假，或方法返回空），界面据此隐藏或置灰。上层不写"如果是某家"。
- "推送"和"轮询"统一成**事件**：Claude、Pi 是它们主动报（钩子、扩展），Codex、freehand 要读文件；适配器内部各用各的办法，对外只发事件。
- 会话编号按"**可能稍后才到**"设计：Claude、Pi 启动前就定好，Codex、freehand 要等第一句话之后才能从进程认领出来。

### 5.2 适配器负责的事（分面）

每家一个适配器对象，按下面的分面组织（类名、文件位置由实施者定，建议放 `agent/adapter/` 下，每家一个文件）。本节已按 2026-12-16 对代码的复核修正。

| 分面 | 负责什么 | 现在散在哪（迁移来源） | 现有测试 |
|---|---|---|---|
| 身份与外观 | 名称、命令名、厂商、图标、品牌色 | `AgentType`、`AgentBrand`、`AgentIcons`（已是三家并列的 `when`，编译器会逼着补全） | — |
| 能力开关 | 见 5.3 | 73 处二选一判断中的 25 处 | — |
| 启动（含工具服务与提示语） | 新建、续聊、启动带一句话；把各功能交来的 MCP 服务、环境变量、会话引导与工具引导、Claude 设置与插件目录、Pi 扩展，翻译成这一家的启动参数 / 扩展 / 环境变量 | `AgentCommand.launchCommand`、`launchEnvironment`、`ideaMcpEnvironment`、`ideaMcpCliArgument`、`systemGuidanceArgument`、`TerminalHost.piExtensionsFor`、各 contributor 里的 Pi 脚本分支 | `AgentCommandTest` 61 |
| 后台调用 | 一次性任务、多轮对话、结对审查的命令与输出解析 | `OneShotAgentCommand`、`OneShotAgentEvents`、`AgentConversation`、`PeerCli` | 46 + 23 + 32 |
| 记录读取（按用途） | 见 5.4 | 见 5.4 | 见 5.4 |
| 会话库 | 列会话、读标题、会话文件位置 | `ClaudeSessionReader`、`CodexSessionReader`、`PiSessionReader`（三者现在没有共同接口） | 有 |
| 认领 | 进程号 → 会话；漂移检测用哪套进程探测 | `LiveSessionProbe`、`CodexRuntimeIndex`、`DriftCoordinator`（"Claude 用一套、其余都走 Codex 那套"） | `LiveSessionProbe` 32 |
| 轮次事件 | 开始、结束、出错、打断 | `TurnSignalParser`（已按家分函数）、`TurnWatcher`、Claude 钩子、Pi 上报 | 26 |
| 终端操作 | 停止的按键序列、手动压缩命令 | `ImuxTerminalSessionPort.stopKeys`、会话信息里的压缩 | 端口**无直接测试**，迁移前先补 |
| 代码智能体检 | 这家的 LSP 配置检查与修复建议 | `lsp/*Probe.kt`（已是每家一个检查器） | 有 |

**复核修正一：工具服务与启动是同一件事。** 各功能交出的服务、提示语、Claude 设置与插件目录、Pi 扩展，全部汇总到 `launchCommand` 里按智能体翻译，拆不开。原稿把"接上工具服务"和"交互启动"分到两个阶段是错的，现合并为一个分面。好处是这一块被 `AgentCommandTest` 逐字钉住，搬的时候改坏会立刻被发现。

**复核修正二：Pi 扩展脚本的失败范围要保持。** 手机、会话工具、代码工具三个 contributor 各自写了"是 Pi 就带 `piPluginMcpScript()`"（同一个脚本，`merge` 时去重）。挪进 Pi 适配器后改为"有内置服务就带一次"。但现状是脚本缺失时**单个 contributor 失败**（手机、会话工具用 `checkNotNull` 抛出，代码工具返回 null），影响面是那一个功能；迁移后失败范围必须一致，不能变成整个 Pi 会话起不来，也不能变成默默少了服务却不报。迁移前先补测试钉住现状。

**阶段三结论（2026-12-16）：contributor 里的 Pi 脚本不挪。** 阶段一之后这三处已改为看 `mcpViaExtension` 开关、不点名 Pi；不挪进 Pi 适配器，失败范围（单个 contributor 失败、标为不可用、会话照常启动）就保持不变，上面"先补测试"的前提随之不成立。

对外扩展点不动：`TerminalLaunchContributor` 照旧拿到 `agentType`；imux 自己的 contributor 迁移后不再按智能体分支，只交出"服务 + 环境变量 + 提示语 + 想要的生命周期钩子"，由"启动"分面去适配。外部 contributor 交来的 `piExtensions` / `claudeSettings` / `claudePluginDirs` 继续被对应适配器原样消费。

### 5.3 能力开关（阶段一的内容）

把下面这些"是不是某一家"的判断换成有名字的开关，开关值对三家**逐一等于原判断**，所以三家行为不变：

| 开关 | 现在为真的 | freehand | 位置 |
|---|---|---|---|
| 支持缓存保温 | Claude | 否 | `CacheKeepaliveLaunchContributor` 2 处、`SessionMcpService.keepaliveMod` 1 处、`PromptCacheReminder` 2 处、`AgentTerminalFileEditor` 保温按钮 2 处（`CacheKeepaliveService` 里按 Claude 记录格式读档位的那处属格式而非能力，归阶段二） |
| 有审查菜单（手机能答 /review） | Codex | 否 | `ImuxTerminalSessionPort` 4 处、`PhoneHelpDialog` 1 处 |
| 手机能答复权限确认 | Claude | 否（它不问权限） | `PhoneHelpDialog` 1 处 |
| 通过设置文件挂钩子 | Claude | 否 | `SessionLaunchContributor`、`MobileLaunchContributor` 各 1 处；`SessionMcpService.lifecycle`（Claude 钩子报来的轮次事件）1 处 |
| 工具服务靠扩展脚本加载 | Pi | 否 | 手机、会话工具、代码工具、`TerminalHost.piExtensionsFor`（3 处）、`PeerCoordinator`、`ideaMcpEnvironment` |
| 有状态上报通道 | Pi | 否 | `TerminalHost` 2 处、`SessionInfoCapabilities` 1 处、`TurnWatcher` 2 处 |
| 有运行状态文件（已有） | Claude | 否 | `SessionMonitor` 1 处改用已有开关 |
| 需要检测"等待用户输入" | Codex | 否 | `AgentTerminalFileEditor` 1 处 |

阶段一**不动**的：
- `preassignedSessionId`（对 Claude、Pi 为真）与已有 `preassignsSessionId`（只对 Pi 为真）含义不同，归"认领"分面理清；
- `DriftCoordinator` 的进程探测分支，归"认领"；
- 设置页里"只给第一个复选框挂校验"那一处，它不是能力差异，改成"第一个智能体"即可，不需要开关；
- 一次性任务结束判断（`OneShotAgentEvents`）、启动命令里的分支，归各自分面。

阶段一会把"工具服务靠扩展脚本加载"做成开关，但阶段三会把这些分支整个挪进 Pi 适配器；做开关仍有意义，因为它先让每一处都显式回答"freehand 走哪一支"。

### 5.4 记录读取：按用途拆，不做统一记录格式

复核结论：**不要**先把各家记录统一成一种中间格式。以用量统计为例，Codex 一支完全是另一套逻辑（读 `token_count`、`turn_context`、`world_state`、子线程事件）；Claude 与 Pi 共用一支，但夹着大量细规则（跳过 `<synthetic>` 占位回复、跳过子代理、用量为 0 的不算一次请求、模型名与工作目录只取同一行），注释里反复要求与终端图标组"口径一致"。先统一成中间格式，这些规则要重新表达一遍，最容易出偏差，用户看到的就是数字对不上。

做法：每个用途定义"要得到什么结果"，每家一个实现，把现有函数里属于这一家的那段**原样挪过去**，规则一条不改。

| 用途 | 阶段二后的接口（每家一个 object） | 原来的代码 | 现有测试 |
|---|---|---|---|
| 用量与工具调用统计 | `UsageFormat`（`SessionUsage.kt`） | `SessionUsage.parseUsage` 等 | 19 |
| 缓存估算 | `CacheRecordFormat` + 每家账本状态（`PromptCacheEstimate.kt`） | `CacheLedger` / `requestOf` | 35 |
| Token 账本 | `TokenUsageFormat`（`TokenUsageLedger.kt`） | `TokenUsageLedger.refresh` | 16 |
| 会话正文、消息导航的树结构、结对的工具调用识别 | `ConversationRecordFormat`（`ConversationRecordFormat.kt`） | `SessionTranscript`、`NavigationTranscriptIndex`、`PeerCoordinator.isToolCallRecord` | 间接覆盖较多；阶段二补了三家特例的直接测试 |
| 手机转发 | `TranscriptDecoders`（阶段二之前已是每家一个实现） | — | 22 |
| 汇总报告 | `ReportFactsFormat`（`TranscriptFacts.kt`） | `transcriptFacts` | 12 |

阶段二探查后移出的三项（不是读会话记录）：
- 标题生成 `SessionTitleRegenerator`：拼命令、读写标题存储——归阶段三（后台调用）/阶段四（会话库）；它读记录只经 `SessionTranscript`。
- 结对进度 `PeerProgress`、一次性任务事件 `OneShotAgentEvents`：解析 CLI 标准输出事件流——归阶段三。
- `TokenUsageLedger.tokenUsageRoots`（各家会话目录在哪）：目录布局——归阶段四。

适配器对外暴露"这一家的各用途读取器"。新智能体逐个实现；某用途它给不出（例如没有缓存信息），就返回"不支持"。

## 六、分阶段

**用户决定（2026-12-16）：先把适配层做完，再接 freehand。** 每个阶段的完成标准：编译通过、全量测试通过（目前 4155 个用例）、三家原有测试的预期值一个没改、`./gradlew verifyPlugin` 无新增问题。

1. **阶段一：能力开关。** 只做 5.3 的替换。改动记录里除了判断条件，其他代码不变。
2. **阶段二：记录读取按用途拆。** 先给 `SessionTranscript` 补测试钉住现状；然后按 5.4 一个用途一个用途地搬，从测试多、范围小的开始（手机转发已是现成样子，可作模板），每搬一个跑全量测试。
3. **阶段三：启动（含工具服务与提示语）与后台调用。（已完成）** 交互启动的命令、参数、环境变量收进 `launch/AgentLaunchFormat`；一次性任务、需求澄清、结对审查的命令收进 `agent/BackgroundCommandFormat`（结对与一次性任务共用一份命令）；起标题命令收进 `session/SessionTitleFormat`（`session` 层不能引用 `agent` 层）；三处"跑完清理 Claude 临时目录"改看 `leavesScratchDirs`。入口函数签名与 `TerminalHost` 都没动。未动：contributor 的 Pi 脚本（见 5.2 阶段三结论）、两份 CLI 输出事件解析器（`AgentJsonEventParser`、`PeerJsonEventParser`，失败判定与截断规则不同，合并会改行为）、需求澄清的长连接收发协议。
4. **阶段四：认领、轮次事件、终端操作、会话库、体检。（已完成，2026-12-17）** 盘点剩余 77 处点名后按三类处理：①本来就该点名的（每家自己的会话读取器、LSP 检查器、Codex 专用的停止序列与对话类）不动；②三家列全的 `when`（停止键、轮次解析、记录格式说明、手机帮助文案、活会话探测）不动——加智能体时编译器会逼着补；③`== / != AgentType.X` 比较与「其余一律按某家」的 `else` 兜底全部消灭：新增开关 `acceptsSessionIdAtLaunch`（与 `preassignsSessionId` 分清）、`watchesSessionFileDirectly`；标题读写并入 `SessionTitleFormat`、各家会话目录并入 `TokenUsageFormat`；需求澄清长连接按 `LiveProtocol` 分派；漂移检测、LSP 状态与文案、设置页校验、保温服务改为开关或三家列全。`AgentTypeComparisonSourceTest` 全项目拦截新写的相等比较。两份 CLI 输出事件解析器仍各自维护（规则不同，合并会改行为）。
4.5. **阶段四补漏（已完成，2026-12-17）。** 复查发现四处加新智能体时编译器提醒不到、会悄悄漏掉的地方，已改成编译器会逼着表态：①会话来源——列表与会话库监听原先写死三家的读取器和目录，改为每家一份会话库 `session/AgentSessionStore`（读本项目会话 + 要盯的目录），列表和监听都按全部智能体取；②设置里「启用哪些智能体」——读和写原先各写一处，写的那处不会被提醒，改为两边都经同一个三家列全的字段映射；③代码智能体检页——原先手写三份报告拼成列表，改为按家列全的 `when`（先后不变）；④按钮文字颜色去掉「其余一律白字」的兜底。保温按用户决定保持现有规则，把 Claude 专属的部分拆成每家一份接法 `keepalive/KeepaliveFormat`（启动时怎么带上续问器、怎么认出别的保温插件、空闲压缩、去哪找会话记录），续问器与 imux 之间的报文约定写在它的注释里；空闲压缩改为按家记；`supportsCacheKeepalive` 与有无接法由测试钉成一致。别家要支持保温：写它自己的续问器（照报文约定）和一份接法，打开开关即可，规则、按钮、倒计时直接复用。**未拆的**：运行态文件只有 Claude 一种读法（总调度整体按 Claude 格式读），`hasRuntimeStatusFile` 由测试钉成只有 Claude 能开，别家有运行态文件时要先把读取按家拆开。
5. **阶段五：接入 freehand。** 只写 freehand 适配器、能力开关取值、图标文案和第七节的 freehand 专属部分（注入脚本、记录格式、认领），上层不再需要改。这也是对适配层好不好用的验收：如果接 freehand 还得改上层，说明适配层漏了东西，回头补。 新增 `AgentType.FREEHAND` 后，编译器会列出所有需要表态的地方：无默认值的能力开关、各 `XxxFormat.forAgent` 工厂（含会话库 `AgentSessionStore`、保温接法 `KeepaliveFormat`）、三家列全的 `when`；逐一补上即可，上层不应再需要改。例外是 `AgentHomes` 里每家的数据目录字段：它是普通字段，加新家时要自己加上（会话库、读记录的格式会用到它，漏了会在那里编译不过）。

阶段一到四可以各自单独合入；任何一个阶段搬不动，停在上一阶段，三家始终可用。

## 七、freehand 接入细节（2026-12-17 按当前代码结构重写，逐条核实）

标注：【实测】本机跑通（模拟终端 + 用户在 IDE 终端亲测）；【源码】读 freehand 0.1.5 源码确认；【待实测】接入时验证。
总原则：不写任何全局配置（`~/.freehand/config.json` 一字不改），imux 要带给它的都在启动时经环境变量与注入脚本带入；
freehand 的东西一律登记在各功能模块里，公共部分只改 7.0 列的三处；三家原有测试的预期一条不改。

### 7.0 要改公共部分的三处（先做，三家行为不变）

| # | 改什么 | 原因 | 三家怎么不受影响 |
|---|---|---|---|
| 1 | 认领时机：只在干活时查得到会话的家，没认上时，它的无主会话每有新动静就再开一次探测窗口 | freehand 只在一轮进行中占着锁文件；第一轮过短可能错过 | 认领方式加一项「只在干活时可查」，三家为否，新逻辑只对为是的生效 |
| 2 | 压缩按钮：现在默认三家都有 `/compact`，直接往终端发 | freehand 没有这条命令【源码】，发过去就成了一句普通的话 | 名单加一栏「有 /compact」，三家为有；没有的置灰并写明原因 |
| 3 | 不支持的平台：新建菜单、设置页能藏掉或置灰某一家 | freehand 官方只支持 macOS、Linux（「Native Windows: coming soon」）【源码 METADATA】 | 名单加一栏「Windows 可用」，三家为可用，现有行为不变 |

### 7.1 名单上的一行（档案卡）

没有运行态文件；不能预先指定会话编号；保温为有（2026-12-17 起，只在 anthropic 接口上续得了，见 2026-12-17-freehand-cache-keepalive-design.md）；没有审查菜单、手机权限答复（它不问权限）、设置文件钩子、扩展脚本、扩展上报、屏幕等待检测；单独盯会话文件为有（续聊旧会话时文件不在「今天」的范围）；没有 `/compact`；Windows 不可用；输入法覆盖层为需要（与 Codex、Pi 一样；2026-12-17 用户在开发环境的 imux 标签里实测中文输入正常）。

### 7.2 启动（AgentLaunchFormat 登记一份）

- 新建 `freehand`，续聊 `freehand --resume <编号>`，`--model`、`--effort` 按需【源码 help】。
- 启动带一句话：位置参数 `freehand "话"`，**不能**加 `--`（它一见 `--` 就不认第一句话）；以 `-` 开头或正好是子命令名时前面补空格；续聊带话时必须带编号，否则那句话会被当成编号【实测：调用它的 `first_message`】。
- 注入：环境变量 `PYTHONPATH` 前置 imux 释放的注入目录（用户原有的 `PYTHONPATH` 保留在后），注入脚本 `sitecustomize.py` 跑完后接着加载原来的同名脚本（freehand 本机环境里没有【已查】，别人的环境里可能有）。脚本做四件事，每件 try 包住、失败只少这一项：
  1. 提示语接到系统提示末尾（包装 `Agent.load_prompt`，只改内存）【实测】；
  2. 普通显示模式（包装 `Interactive.__init__` 传普通 `Console`：不切全屏、不抢鼠标）【实测】；
  3. 服务列表补进 imux 的工具服务、工具调用入口换成 imux 的小脚本（见 7.9）【实测】；
  4. 环境变量过滤放行 imux 自己的变量：freehand 的 `shell_environment_policy` 默认不过滤，但用户设成只留基本变量或排除 `*TOKEN*` 等时，AI 调工具的命令里 imux 的变量会被滤掉、工具全部失效；包装 `shellenv.filter_env`，只放行 imux 的变量，用户规则对其余变量照常【源码】；
  （原第 5 项「打开自动压缩」已删除，见下方说明。）
- 注入脚本随插件打包，启动时释放到插件临时目录（同 Pi 扩展脚本）；脚本启动后摘掉只给注入用的变量，命令里看不到【实测】。
- 注入是否生效：脚本把结果写进 imux 临时目录（每个标签一份），会话信息弹窗显示「提示语注入：生效 / 失效」；另有一条测试用本机安装的 freehand 实际加载脚本，断言被包装的函数仍在。

### 7.3 会话列表（AgentSessionStore 登记一份）

- 读 `$FREEHAND_HOME/sessions/<编号>/`（默认 `~/.freehand`，`AgentHomes` 加一个字段）：`session.json` 的 `cwd`、`title`、`created`、`interactive`，`log/journal.jsonl` 的活动时间与第一句话【源码】。
- 只列交互会话（`interactive` 为真，后台 `-p` 开的不列，与它自己的列表一致），且只列说过话的（与认领时机对齐）。
- 要盯的目录：编号以本地日期开头（`20261217-…`），只盯今天、昨天建的会话的 `log/` 目录，每轮重算（新会话的 journal 一出现就进指纹）；续聊旧会话靠「单独盯会话文件」。不用改监听本身。

### 7.4 轮次判断（TurnSource 登记一份，盯两个文件）【实测】

- `log/journal.jsonl` 追加读：`user` 为开始；`interrupt` 为打断；`turn_end` 且 `status: error` 为出错（同时状态文件写 `error`）。
- `.state/meta.json` 整份改写重读：开始之后改写成 `idle` 为正常结束、`error` 为出错、`running` 不算结束。它在一轮**中途**也会改写（工具结果之后写成 `running`），新会话第一轮跑到一半才第一次出现；下一轮开始到第一次中途改写之间仍是上一轮的值。交互模式下正常结束 journal **不写**结束标记。
- 打开标签时的初始状态：journal 最后一条有效记录是 `user`，且状态文件在那之后没改写过、或改写成了 `running`，算执行中；否则空闲。

### 7.5 认领（LiveSessionLookup 登记一份）

- 找进程：按启动参数里的 `freehand` 脚本名（进程表里是 Python 解释器【实测】，Java `ProcessHandle.Info.arguments()` 读得到【实测】）。会连带找到它自己起的 `mcp` 子进程、网页服务进程：它们要么没有 `IMUX_TAB`、要么不占会话锁，按「认不出就跳过」略过。
- 认会话：进程占着哪个会话的 `.state/session.lock`（macOS `lsof`【实测】、Linux `/proc/<pid>/fd`【待实测】）。只在一轮进行中占着，空闲时不持有任何会话文件【实测】；会话文件夹在启动时就建（早于第一句话）【实测】。
- 时机：「只在干活时可查」，见 7.0 第 1 条。`/new`（`/clear` 是它的别名）、`/resume`、`/fork` 换了会话，下一轮照样认到【源码】。
- 新写「按启动参数找进程」「查进程占着的文件」两个查询，不动 Codex 用的那两个。

### 7.6 读记录的各用途（各登记一份）

| 用途 | 读什么 | 依据 |
|---|---|---|
| 消息导航、结对看工具调用 | journal 的 `user`、`assistant`、`tool_call`、`tool_result` | 【实测】 |
| 用量、Token 账本 | `model_call` 的 `input_tokens`、`cached_tokens`、`cache_write_tokens`、`output_tokens`、`reasoning_tokens` | 【源码 + 本机会话】 |
| 缓存倒计时 | 同上；Anthropic 接口为 5 分钟（`cache_control: ephemeral`，它自己在第 240 秒续），其他接口【待实测】 | 【源码】 |
| 汇总报告 | `tool_call`、`tool_result` | |
| 手机转发 | `assistant` 的 `text`；第一条 `user` 前面的 `<context>…</context>` 要去掉 | 【实测】 |
| 标题 | 读 `session.json` 的 `title`（它会自己起）；改标题写同一字段，与它的 `/rename`（`set_title`，原子写）一致——写的是这个会话自己的数据，不是全局配置 | 【源码】 |
| 上下文窗口 | 会话自己的 `config.json` 的 `context_window` | 【本机会话】 |
| 记录格式说明（给模型看） | journal 每行一个 JSON，`kind` 区分记录种类 | |

### 7.7 后台调用

- 一次性（结对审查、起标题、一次性任务）：`freehand --json -p -`，任务经标准输入，与三家同一种喂法【源码 help】；输出每行一个事件：首行 `session`（含 `id`），中间 `text` 增量，末行 `result`（`status`、`summary`、`usage`）【实测】。一次性任务与结对的事件解析各加一支。
- 需求澄清：用通用的「每轮起进程续聊」，只填三样：续聊命令 `freehand --json --resume <id> -p -`、从首行事件取会话编号、关闭时 `freehand sessions rm -y <id>`（真删，连调用记录一起删，不进回收站【源码】）【实测：续聊记得上一轮】。
- 残留：输入历史、快照库只由交互界面写，后台不写【源码】。

### 7.8 手机桥接、结对、会话信息、保温、代码智能

- 手机：送话同三家（往终端输入）；收回复见 7.6；停止发 Esc（立即停下并结束后台命令【实测】）；权限确认不涉及；帮助页加 freehand 一段。多行文字【待实测】。
- 结对：当审查方走一次性调用；被审查靠 7.4 的开始、结束、打断。
- 会话信息：工具调用历史来自用量记录（通用）；服务列表来自启动时带入的；技能来源【待实测】；显示注入是否生效。
- 保温：~~不做~~。2026-12-17 改为支持（只在 anthropic 接口上续得了），见 2026-12-17-freehand-cache-keepalive-design.md。
- 代码智能：pi-lens 在 imux 管理的目录里独立安装，作为常驻服务带入（不常驻每次调用都重启语言服务器【实测】）；Codex 继续用它现在那份；体检页加 freehand 一组，修复负责安装、撤销时删除。

### 7.9 接上 imux 工具服务（机制不变）

freehand 只认 `~/.freehand/config.json` 里 `mcp_servers` 登记的服务，没有"启动时带一个进来"的参数。它告诉 AI 的是服务名，AI 用 `freehand mcp tools/call` 命令去调。

**用户决定：imux 不改任何智能体的全局配置，freehand 也不例外。** 所以只有一条路——启动时带进去：

做法（**已实测跑通**，见下）：

- **服务列表**：imux 把本标签要带的服务（地址、请求头、通行证、常驻与否）写成 JSON 放进环境变量（试验用名 `IMUX_FREEHAND_MCP`）。注入代码包装 `freehand.mcp.servers(settings)`，在它从全局配置读出的结果上补进这些服务。freehand 内部列服务、调用、常驻进程查找（含 `acp_mcp.servers`、`cli` 的 `mcp` 子命令、`session.context_block`）都经这个函数，所以一处替换处处生效。
- **调用入口**：注入代码把 `freehand.session.own_command` 换成 imux 提供的一个小脚本的路径。它告诉 AI 的调用命令就变成 `<小脚本> mcp tools/call …`。小脚本只做一件事：带上注入目录的 `PYTHONPATH`，用 freehand 自己的 Python（注入代码把 `sys.executable` 放进环境变量）去跑 `-m freehand "$@"`。
- **哪些进程保留注入**：命令行里带 `mcp` 子命令的 freehand 进程（AI 调工具时起的，以及它再起的常驻进程）保留 `PYTHONPATH`；其余进程启动即摘掉。服务列表变量与通行证不摘（子进程要用）。
- 请求头、`env` 里的 `${变量}` 照常由 freehand 在调用时展开，所以每个标签的地址和通行证各用各的，端口不固定、多开 IDE 都不受影响。

**试验结果**（临时主目录，全局配置里没有任何服务）：
- 不经注入看全局：没有服务；经小脚本：列出 `idea`（IDE 工具，网址型）和 `pi-lens`（命令型、常驻）。
- 小脚本直接调用：IDE 工具查到 `TurnSignalParser.kt`；pi-lens 符号搜索正常，后台常驻进程正常起来。
- 端到端（一次性模式）：第一条消息里告诉 AI 的服务列表正是这两个、调用命令是小脚本；AI 自己先列工具、再查参数、再调用，答对了文件和行号，pi-lens 结果也对；AI 执行普通命令时 `PYTHONPATH` 为空。
- 用户真实的 `~/.freehand/config.json` 全程未改。
- 未测：交互模式下同一流程（走的是同一个 `context_block`，预计一致）、`imux_session` / `imux_mobile` 这类带通行证的服务（机制与带请求头的 IDE 工具相同）。

细节留给实施者：判断"是不是 mcp 子进程"的方式（试验用的是看 `sys.orig_argv` 里有没有 `mcp`，过于宽松）、小脚本由插件生成到哪里、在 Linux 上的路径。

AI 一开始只知道服务名不知道工具。工具用法写进 7.1 注入的提示语里，避免它想不起来用。

风险提示：freehand 的 `shell_environment_policy` 若被用户打开默认屏蔽，名字含 `KEY`、`SECRET`、`TOKEN` 的环境变量会被挡。处理：**只给 freehand 标签**额外带一份不含这些字样的通行证变量（例如 `IMUX_SESSION_PASS`），freehand 的服务列表用它；三家的变量名不变，启动命令逐字不变。（我的决定）

### 7.11 进度（2026-12-17）

- 自动压缩不注入（2026-12-17 用户决定）：freehand 的压缩开关默认关，但关着时上下文快满也会自动压缩（`compact_context` 的兜底，与 Pi 同一套：预留 16384、保留最近 20000），开关只在另设更早阈值时起作用；与另外三家一样交给它自己，注入只剩四项。
- 已完成：7.0 公共三处；名单一行与 33 处登记（启动注入、会话列表、轮次、认领、读记录、后台、手机，加名单时编译器逼着一次补全，原 7.10 的 2～4 步合成一次提交）；pi-lens（装在 `~/.imux/mcp/pi-lens`，启动时常驻带入）；技能栏；文档。
- 接入时又发现两处公共前提并挪进各家格式（默认即原写法）：启动时第一句话的拼法（三家加 `--`）；缓存估算与汇总报告的取时刻和筛行（三家是 ISO 的 `timestamp`）。
- 实测通过（macOS，本机 freehand 0.1.5）：交互模式下注入各项生效、经注入的调用命令调通 IDE 工具、提示语生效、普通显示模式、括号粘贴的多行消息。
- 仍待实测：Linux；在 IDE 里由 imux 实际启动的完整流程（标签、认领、提醒、手机、结对、先聊再做）；非 Anthropic 接口的缓存时长。

### 7.10 分步实施（每步单独提交，三家原有测试全部通过才进下一步，每步做完给用户看结果）

1. 公共部分三处（7.0），三家行为不变。
2. 名单一行、启动与注入脚本、会话列表、轮次判断、认领：到这一步能在 IDE 里开 freehand、看到运行中与完成提醒。
3. 读记录的各用途、标题、手机桥接。
4. 后台调用：结对、需求澄清、一次性任务、起标题。
5. 代码智能与体检页。
6. 文案（全部语言）、图标、文档、宣传。
7. 按「十、尚未验证」逐项实测。

## 八、交付检查清单（按 AGENTS.md）

- **入口**：新建会话弹窗、会话面板、标签图标组、终端右键、消息导航、设置页（Settings → Tools → Imux 里加 freehand 开关、pi-lens 体检组）。
- **说话就能触发**：`imux_session` 的结对伙伴取值加 `freehand`；三家会话里 AI 看到的工具说明会多这一项，属预期。
- **四个 CLI**：每个功能对 freehand 有明确结论，写进代码注释与文档（第七节表格）。
- **手机桥接**：按"手机桥接约定"逐条核对 freehand：送话、回复、完成 / 失败 / 打断、离线与断开。
- **三个平台**：macOS（实测）、Linux（`/proc` 认领、注入路径，需验证）、Windows（明确不支持的提示）。
- **多语言**：`src/main/resources/messages/` 全部语言文件同步；提示词资源成对修改。
- **文档与宣传**：`README.md`、`docs/guide.md`、`plugin.xml` 描述、`docs/marketplace/`；宣传视频是否加 freehand 镜头交付时问用户。
- **有进就有出**：注入可关（设置项）、pi-lens 安装可删除、注入失效状态可见、启动失败如实显示并可重试。

## 九、留给实施者

- 适配器的类名、文件位置、分面拆成几个接口还是一个，按代码实际情况定，遵循"上层不写智能体分支"。
- `AgentType` 和适配器怎么关联（枚举上挂一个属性，或一张表），保证新增常量时编译器能逼着补全。
- 阶段二到四里每个上层功能的迁移顺序。
- 注入代码的打包与释放方式（参照 Pi 扩展脚本）。
- freehand 上下文窗口大小的来源。
- 测试名里"三个"改"四个"的批量修改，逐条确认断言覆盖到四家。

## 十、尚未验证

- Linux：认领（`/proc` 查锁文件）、注入路径、显示。
- 交互模式下带入的工具服务（7.9），以及带通行证的 `imux_session` / `imux_mobile`。
- 手机发来多行文字。
- 技能列表来源；非 Anthropic 接口的缓存保留时长。
- freehand 升级（0.1.x 变化快）后注入与记录格式是否仍有效——靠 7.2 的测试发现。
