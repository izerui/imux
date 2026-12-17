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
- freehand 的缓存保温（它只在执行长命令时自带保温，且只对 Anthropic 接口；imux 不为它做按钮）。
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

## 七、freehand 接入细节

以下结论都来自 freehand 0.1.5 源码，标"实测"的已在本机跑通（tmux 模拟终端 + 用户在 IDE 终端亲测）。

### 7.1 启动注入（核心手段）

freehand 是 Python 程序，启动时会加载 `PYTHONPATH` 指向目录里的 `sitecustomize.py`。imux 在 freehand 标签的环境变量里带上这个目录，注入代码做三件事，**每件都用 try 包住，失败就什么都不做，freehand 照常运行**：

1. **追加提示语**：包装 `freehand.runtime.agent.Agent.load_prompt`，在它读完会话的系统提示后，把环境变量里的 imux 提示语接到末尾。只改内存，不写它的文件；续聊时重新读、重新接上。（实测：一次性与交互两种模式都生效）
2. **普通模式**：包装 `freehand.ui.Interactive.__init__`，没传 `console` 时传一个普通的 rich `Console`，让它走自己代码里现成的非全屏分支（不切备用画面、不接管鼠标）。默认它在真终端里固定全屏、接管鼠标，没有开关。（实测：交互、续聊、Esc、带第一句话都正常；用户在 IDE 终端里确认显示、中文输入、滚动正常）
3. **打开自动压缩**：freehand 没有 `/compact` 命令，自动压缩默认关。给 imux 会话把它的自动压缩打开（从 Pi 移植的那套：保留最近约 2 万 token，更早的压成摘要）。**未实测**，阶段五要跑一个长会话验证触发和缓存命中。

注入代码启动后立刻把自己从 `PYTHONPATH` 里摘掉，并 pop 掉**只给注入用的变量**（提示语、普通模式开关），AI 执行的命令里看不到这些（实测）。工具服务用的通行证类变量**不摘**：AI 调工具时起的 `freehand mcp` 进程要靠它们展开请求头，这和三家里通行证对 AI 命令可见的现状一致。（我的决定）

注入依赖 freehand 内部写法，升级可能失效。要求：
- 每项注入失效时记日志并降级（少这一项能力，不抛错）；
- 补一条测试，用当前安装的 freehand 实际加载注入代码，断言三个被包装的函数仍存在、签名可用；
- 会话信息里显示"提示语注入：生效 / 失效"，失效时用户看得到。

注入代码作为插件资源随包发布，启动时释放到插件的临时目录（参照 Pi 扩展脚本的做法）。

### 7.2 启动命令

- 新建：`freehand`；续聊：`freehand --resume <会话编号>`；`--model` / `--effort` 按需。
- **启动带一句话**：写成位置参数 `freehand "要说的话"`，**不能**像另外三家那样在前面加 `--`（它一看到 `--` 就不认第一句话了）。这句话以 `-` 开头、或正好等于它的某个子命令名（`login`、`status`、`mcp` 等）时，前面加一个空格。（已用它的解析函数验证）
- 不能提前指定会话编号（`preassignsSessionId` 为假）。
- 第一次进一个文件夹会问"信不信任"，由用户在终端里选，和 Claude Code 首次信任确认一样处理。
- Windows：启动前就提示"不支持"，不启动。

### 7.3 认领会话与轮次

- **认领**（同 Codex）：freehand 在一轮进行中会占着 `~/.freehand/sessions/<id>/.state/session.lock`；用 macOS 的 `lsof`、Linux 的 `/proc/<pid>/fd` 查进程打开的这个文件，得到会话编号。空闲时不占锁，所以要等用户发第一句话后才认得出。（macOS 实测；Linux 未测）
- **一轮开始**：`log/journal.jsonl` 追加一条 `kind: "user"`。
- **一轮结束**：交互模式下 journal **不写**正常结束；状态文件 `.state/meta.json` 在一轮结束时被改写，`status` 为 `idle` 或 `error`。出错时 journal 另有 `kind: "turn_end", status: "error"` 并带原因。**更正（2026-12-17 实测）**：`meta.json` 在一轮**中途**也会被改写（工具结果之后写成 `status: "running"`），新会话第一轮跑到一半它才第一次出现；下一轮开始到第一次中途改写之间，它仍是上一轮的值。所以判断规则是：出现 `user` 条目即开始；之后 `meta.json` 改写成 `idle` 为正常结束、`error` 为出错，改写成 `running` 不算结束；journal 出现 `interrupt` 为打断（同时 `meta.json` 写 `idle`）。会话文件夹在 freehand 启动时就建好（早于第一句话），锁文件只在一轮进行中被占用、空闲时进程不持有任何会话文件；进程在进程表里是 Python 解释器，`freehand` 只出现在启动参数里（Java 的 `ProcessHandle` 能读到）。
- **打断**：Esc 立即停下并结束后台命令，journal 写 `kind: "interrupt"`。（实测）
- **出错**：用不存在的模型实测，`status` 为 `error`，journal 有原因。

### 7.4 记录格式

- `journal.jsonl` 每行一条，`kind` 取值见过：`user`、`model_call`（带 `input_tokens`、`cached_tokens`、`cache_write_tokens`、`output_tokens`、`reasoning_tokens`）、`assistant`（`text`）、`tool_call`、`tool_result`、`reasoning`、`interrupt`、`turn_end`、`api_switch`、`cache_keepalive`、`transcript_edit`、`progress_reminder`。
- **第一条 `user` 的 `text` 前面附带一段 `<context>…</context>`**（环境、说明文件、技能、MCP 列表），用户真正说的话在其后。手机转发、消息导航、标题生成要去掉这段。
- 上下文窗口大小：它的配置里 `context_window` 常为空；用量条的分母需另找来源（它的 `models.json` 缓存或 imux 自带的模型表），实施时核实。

### 7.5 后台调用

- 一次性：`freehand --json -p "<任务>"`，**任务必须紧跟 `-p`**。输出每行一个 JSON：首行 `session`（含 `id`），中间 `text` 增量，末行 `result`（`status`、`summary`、`usage`）。（实测）
- 多轮（先聊再做）：`freehand --json --resume <id> -p "<下一句>"`。（实测）
- 跑完用 `freehand sessions rm -y <id>` 删除，否则会出现在用户的会话列表里（同 Codex 的做法）。（实测）
- 提示语照样通过注入带上（实测）。

### 7.6 接上 imux 工具服务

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

### 7.7 代码智能（pi-lens）

照 Codex 的办法走 MCP：登记 pi-lens 的 MCP 服务，**必须加常驻**（`--persistent`），否则每次调用都重启语言服务器。实测：首次约 1 秒，之后约 0.14 秒。

Pi 自己装的那份 pi-lens 单独跑会报缺依赖，不能用；实测用的是 Codex 的隔离安装。正式做法：imux 在自己管理的目录下做一份隔离安装（位置由实施者定，不放进 `~/.freehand`），供 freehand 和以后接入的智能体使用；**Codex 继续用它现在的 `~/.codex/mcp/pi-lens`，不迁移**，以免改变 Codex 的体检与修复命令。体检页给 freehand 加一组检查，修复命令负责安装，撤销时删除这份安装。（我的决定）pi-lens 同样按 7.6 在启动时带进去（常驻），不写全局配置（已实测）。

### 7.8 其余

- 技能：`freehand skills` 能列出；文件夹不受信任时不列工程技能。会话信息弹窗可直接按它的目录规则读。
- 手动"压缩上下文"按钮：freehand 置灰并说明原因。
- 进度提醒：freehand 自带"隔一会儿提醒 AI 说进度"；imux 的悄悄提醒不做（同 Codex）。
- 手机权限确认：freehand 不问权限，"不涉及"。
- 保温：不做（同 Codex；它自带的长命令保温照常工作）。

### 7.9 逐项结论（对标三家）

| 功能 | freehand | 对标 |
|---|---|---|
| 新开、续聊、恢复标签 | 行 | 三家 |
| 认领会话 | 行（第一句话后） | Codex |
| 一轮开始 / 结束 / 出错 / 打断 | 行 | Codex（读文件） |
| 提示语 | 行（注入） | 三家 |
| IDE 工具、会话工具、手机工具 | 行（7.6，启动时带入，已实测） | 三家 |
| 手机送话、收回复、停止 | 行 | 三家 |
| 结对（审查别人 / 被审查） | 行 | 三家 |
| 先聊再做、起标题、汇总 | 行 | Codex（会留记录，需删） |
| 启动带一句话 | 行 | 三家 |
| 会话信息、技能、MCP 列表 | 行 | 三家 |
| 用量 | 行（窗口大小待定） | 三家 |
| 消息导航 | 行 | 三家 |
| 进度提醒 | 行（自带） | Codex |
| 代码智能 | 行（pi-lens 常驻，7.6 已实测） | Codex |
| 自动压缩 | 行（注入打开，未测） | 三家 |
| 手动压缩按钮 | 不支持，置灰 | — |
| 保温 | 不做 | Codex |
| Windows | 不支持 | — |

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

- 7.6 在交互模式下的完整流程，以及带通行证的 `imux_session` / `imux_mobile` 服务。
- 7.1 第 3 项自动压缩的触发与缓存表现。
- Linux 上的认领、注入、显示。
- freehand 升级（0.1.x 变化快）后注入与记录格式是否仍有效——靠 7.1 的测试发现。
