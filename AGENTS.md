# AGENTS.md

## 工作方式

- 基于项目交付层面理解用户需求；如果可以一次完成，就一次性完成。
- 主动定位、实现并验证问题，不把可以自行确认的事项反复交给用户决定。
- 修改前先阅读现有代码和项目约定，优先沿用已有架构与实现模式。
- 交付要业务闭环、逻辑闭环。
- 别捡了芝麻丢了西瓜：先保主线走通，再打磨细节；修边角时不能让主要功能没做、做偏或被弄坏。

## 按用户体感设计与审查

- 实现、修 bug 和代码审查都按用户的直观感受判断：用户切到了哪个就是哪个；切换、取消、断开等动作，以简单明确、用户能理解的规则处理。
- 极端情况优先采用一致、直接的处理方式，不追求每个交接瞬间都完美。用户恰好在边界时刻做了动作，结果符合这条规则、用户能理解为什么会这样，就可以接受，不仅因为存在时序窗口就认定是缺陷。
- 不为收益很小的极端情况堆补丁、特例、标志位、重试或多处同步机制。先衡量实际体验能改善多少，以及新增复杂度是否值得；不要为了理论上的完整性把主线弄复杂。
- 审查意见先说清触发场景、用户实际会看到什么、为什么违背直觉或已约定的行为。仅在极端时序下出现、符合上述简单规则、修复又明显增加复杂度且体验收益很小的问题，不列为要求修复的审查发现。
- 正常使用路径上的错误、用户无法理解的行为、状态显示与实际不符，仍需如实指出；“按体感处理”不意味着忽略真正影响使用的问题。

## 工具调用显示

Claude Code、Codex、Pi、Freehand 都以原有 Claude Code 折叠模式的第一行为准。每个智能体的隐藏和折叠模式共用同一份首行摘要，原样显示仍交给 CLI。

- 终端命令有非空用途说明时，首行显示用途。Claude Code 折叠时在第二行显示实际命令和参数，隐藏时只取首行。没有用途说明或说明只有空白时，首行直接显示命令和参数，保留引号内的空格。
- 文件操作写明动作和路径，如 `Edit src/a.go`。一次调用处理多个文件时，把每个动作和路径用 ` · ` 串在同一行，整次调用只显示一份状态和耗时。搜索、MCP 等工具显示工具名和可用的操作目标或参数，避免把凭据、文件正文或补丁内容带入摘要。
- 先为行尾的运行状态、执行结果和耗时留位置，再按可用宽度截短前面的文字。沿用已有的增删行数、退出码、转后台等提示。输入框旁的时钟等控件占用空间时，隐藏行可以更早截短。
- 折叠逐条保留摘要。隐藏只留最近开始的一次，新调用原地替换，较早的调用晚结束不覆盖。正文或进度说明开始前收起，后续新调用可以再显示，整轮结束、失败或中断时清行。保留 Ctrl+O 查看详情的入口。
- 修改时用同一条调用对照隐藏行和折叠首行，核对运行中和完成后的内容。覆盖有用途和无用途的命令、一次改多个文件、窄窗口截断以及并行调用先后结束的情况。

## 交付前检查清单

本仓库最常见的缺陷是：测过的那条路能用，别的地方漏了。改完功能、交付之前，逐项过一遍下面两张清单，并在汇报里说明**哪些适用、各自怎么处理的**；不适用的也要说一句「不涉及」，不能默不作声跳过。

### 每个地方都照顾到

- **入口**：会话面板（双击、右键）、标签右上角图标组、终端右键菜单、消息导航横线、设置页（Settings → Tools → Imux）。一个功能有几个入口，就要改几个；只修好其中一个，不算修好这个功能。
- **说话就能触发**：用户能在对话里、手机上直接说出来的能力（结对开关、审查一次、发文件到手机……），要通过 `imux_session` / `imux_mobile` 的 MCP 工具提供，不能只挂在菜单上。
- **各个 CLI**：Claude Code、Codex、Pi、Freehand，每个都要有明确结论，哪怕结论是「不支持」，也要在代码或文档里写清楚（Freehand 不支持 Windows，名单上 `runsOnWindows` 为否）。三者的能力差别（hook、`--settings`、扩展、会话文件格式）见 `AgentCommand.kt`、`TurnSignalParser.kt`。各家能力的有无优先看 `AgentType` 上的能力开关（`supportsCacheKeepalive`、`mcpViaExtension` 等）；新增按智能体区分的逻辑时加开关，不要写 `== AgentType.X`（已替换过的文件由 `CapabilityCallSitesSourceTest` 钉住剩余数量；它只扫这些文件、只认 `== / != AgentType.X` 写法，别处新写的点名判断它拦不住，靠审查把关）。各家会话记录格式的差异在各用途的 `XxxFormat.forAgent` 里（`UsageFormat`、`CacheRecordFormat`、`TokenUsageFormat`、`ConversationRecordFormat`、`ReportFactsFormat`，以及更早的 `TranscriptDecoders`），新增读记录的逻辑加到对应 Format，不在上层按家分支（`TranscriptFormatSourceTest` 钉住前五个所在文件与其使用方的点名次数，不含 `TranscriptDecoders`）。轮次判断（运行中图标、完成提醒、结对触发）按每家一份的 `TurnSource` 取（盯哪些文件、怎么读、读到什么算开始结束），认出终端在跑哪个会话按每家一份的 `LiveSessionLookup` 取，后台多轮对话里每轮起进程续聊的家用通用的 `ResumingConversation`、只填续接命令与清理方式；会话面板列表与会话库监听按每家一份的 `AgentSessionStore` 取，保温里各家不同的接法（续问器、别的保温插件、空闲压缩、会话记录位置）在 `KeepaliveFormat`，规则各家共用。启动命令、参数与环境变量在 `AgentLaunchFormat`，后台调用（会话报告、需求澄清、结对审查）的命令在 `BackgroundCommandFormat`，起标题的命令在 `SessionTitleFormat`（`LaunchFormatSourceTest` 钉住相关文件的点名次数）。主代码里不写 `== / != AgentType.X` 与按家的 `else` 兜底：按家差异只能是能力开关、本家格式或三家列全的 `when`，`AgentTypeComparisonSourceTest` 全项目拦截相等比较。
- **手机桥接**：这个改动手机上能不能看到、能不能操作，手机上要不要收到消息，都按上面的「手机桥接约定」逐条核对。
- **三个平台**：macOS、Linux、Windows 的进程探测和命令行方言不一样（`ProcessProbes`、`ProcLinuxProbe`、`WindowsTabPidFile`、PowerShell 引号），涉及进程、路径和命令拼接时，三个平台都要过一遍。
- **多语言**：用户能看到的文案，`src/main/resources/messages/` 下全部语言文件都要同步；提示词类资源（如 `clarification/*.en.md` 与 `*.zh.md`）也要成对修改。
- **文档与宣传**：检查 `README.md`、`docs/guide.md`、`plugin.xml` 的描述、`docs/marketplace/` 的截图说明会不会因此失效；功能增删改要同步宣传视频（见 `imux-promo-video` skill）。

### 有进就有出

每一种进入的方式，都要有退出的方式，并且当前处于什么状态要看得到。只能进、不能出，就是缺陷。

- 开了能关：结对编程、IDEA MCP 注入、各项开关。
- 预约了能取消：审查一次。
- 绑了能解：手机连接、换绑后的旧绑定。
- 关了能恢复：关闭的标签页、离线后的会话。
- 失败了能重来：连接失败、启动失败，要如实显示，并且给出重试的入口。
- 状态看得到：上面每一项在面板、图标、提示条或窗口标题里有对应的显示，而且退出之后显示要跟着复原。

## 消息提交

会话传话、结对反馈和单次审查意见直接交给目标 CLI，保留草稿，不读取终端确认框或菜单，不模拟按键。Codex 在同一个 IDE 实例内共用一个本机 app-server，按标签隔离工程、MCP 凭证和引导词。Claude Code、Pi、Freehand 分别用 mod、扩展和启动注入收件。后台不可用时如实报错，不回退到输入框，不自动重发。手机普通消息、听写和「先聊再做」的结论仍走终端输入框，保留各自的等待和取消规则。

## 等 CLI 放开后再改

下面几处是 CLI 自身限制，不是漏做，也不用重复调研。CLI 升级、或改到相关功能时，按 `docs/TODO.md`「等 CLI 支持后再改」里的办法重查一次；放开了就告诉用户并统一调整，改完把两处记录一起删掉。以后遇到同类限制也照此记两处。

- **折叠工具调用时「⎿ Loaded CLAUDE.md」那一行接不上连线**：Claude Code 没把这一行开放给 mod（2.1.352）。
- **子代理保温续不到它最近一次工具结果**：Claude Code 重放子代理的请求时不对这一段查缓存（2.1.352），前面的内容都续得到。

## 手机桥接约定

- 桥接只做简单转接；已转交 CLI 的指令，断开后仍可执行。
- 排队、插入由 CLI 决定；桥接只转发连接后新的最终回复。
- 断开不接收，重连不补历史；切换空档漏消息可接受，不作为缺陷。
- 不为保证消息不丢增加复杂机制；连接失败须如实显示并可重连。
- 按人的直观感受定逻辑：用户觉得没连上，就是没连上。终端没在运行（未启动、启动中、已结束）一律按未连接处理：手机消息直接回复离线，不重试、不排队、不等待启动。
- 发给手机的消息按正常沟通来：手机要知道 Claude 的动向（回复、完成、失败、中断、后台任务），也要知道电脑上发生了什么（电脑上输入的话、电脑上作答或拒绝了确认、确认没人答就过去了）；但不复述手机自己刚做的事——手机选了允许、拒绝、计划选项、提问答案，或发的话已照常交给 CLI，都不回执。只在手机自己看不出来时才说：发的话被当成了别的用途（当作对确认的回复、对计划的修改意见）、没有生效、没有发出。电脑上的事要写明是哪一件（如哪一步确认），不能只说「电脑端已拒绝」。
- 两条线路分开说，用词固定：「状态」列与圆点只说机器人与平台的手机连接（在线、连接中、失败……，不用「离线」「断开」）；「会话」列只说绑定的会话。
- 「离线」只表示绑定还在、会自动接回（工程关闭、IDE 退出、恢复的标签未打开）；「断开」只表示已解绑（关标签、CLI 退出、手动断开、换绑）。新增情形先归入这两类，不新增中间态。

## 测试

### 用例名不得承诺得比断言宽

**中文测试方法名里出现「任何 / 都 / 两 / 一律 / 全部 / 各」这类全称词时，方法体必须对它承诺的每一支各有一条独立断言。**

写完一条断言先问：这条断言失败时，用户看到的是什么？答不上来，它守的多半不是用户在乎的东西。

这条不是审美，是本仓库统计出来的高发缺陷：同一个计划里出现过 6 次。典型形状——

- 名字说「两个方言的输出走同一个解析器」，方法体只把一条手写字符串喂给解析器，两个方言的生成函数一次都没被调用；
- 名字说「非 Linux 仍走 ps 与 lsof 的解析路径」，方法体只调了其中一个纯解析函数，分派那一层压根没被执行；
- 名字说「判据是某个集合的全集」，方法体却在遍历判据自身——于是断言恒真，在任何实现下都绿。

三种都不是写错，是**断言的覆盖面比名字窄了一圈**，而读的人只会看名字。

配套的两条：

- 分派逻辑（按平台、按方言选分支）必须有一条断言能区分「走了这一支但没结果」与「压根没走这一支」。两者在真实环境里往往给出**相同的返回值**，此时把 IO 做成可注入的参数（本仓库既有 `procRoot` / `pidDir` / `runCommand` 的先例），直接断言它收到了什么。
- 恒真式要当场识破：断言里如果同时出现「判据」和「由判据推导出来的数据」，先手算一遍它能不能为假。

### 其它

- 只能用 JUnit 4，本项目未引入平台 test-framework（原因见 `build.gradle.kts`）。
- 测试方法用中文反引号命名。
- 运行期读源文件做结构断言的用例（`ImuxLspUiSourceTest`、`TerminalHostWiringSourceTest` 等），归一化与整段比对一律复用 `SourceCode`，不要另发明一套规则。被读的文件必须在 `tasks.test` 的 `inputs` 里声明，否则 Gradle 会判 `:test` UP-TO-DATE 直接跳过——那是比没写测试更危险的「假绿」。

## IntelliJ Platform 版本

- 本项目支持 IntelliJ Platform build `262` 及以上版本（对应 IntelliJ IDEA 2026.2+）。
- 不为旧版 IntelliJ Platform 增加兼容分支、反射回退或旧 API 适配，除非用户明确要求。

### 兼容性验证

- 改动涉及平台 API（尤其 `@ApiStatus.Experimental`）或发版前，运行 `./gradlew verifyPlugin`，
  对 `.verify/ides/` 下的每个 IDE 跑插件验证器，判定标准与插件商店的 Critical 一致。
- `.verify/` 已被 Git 忽略：`ides/<名称>/` 每个子目录一份 IDE（macOS 取 `.app/Contents`，可用软链接），
  `verifier-cli-<版本>-all.jar` 为本地验证器。配置与约定见 `build.gradle.kts` 的 `pluginVerification`。
- 验哪个版本就必须有哪个版本的 IDE；新 EAP 发布后把它放进 `ides/` 再验一次。
  Experimental API 的变更不会出现在 `api_changes_list_*.md` 里，只能靠验证器发现。

## IntelliJ Platform 原生 UI 优先

实现界面、交互和视觉效果时，优先复用 IntelliJ Platform 262 自带能力，不要在已有官方实现的情况下自行绘制图标、仿造控件或重复实现事件机制。

### 图标

- 优先使用 `com.intellij.icons.AllIcons` 中语义匹配的官方图标，例如：
  - `AllIcons.General.ArrowDown`
  - `AllIcons.Actions.Refresh`
  - `AllIcons.RunConfigurations.Scroll_down`
- 选择图标时先确认其实际语义和视觉效果，不要只根据字段名猜测。
- 官方图标能够自动适配 IDE 明暗主题、缩放和平台视觉规范，应优先于自定义 SVG。
- 只有 `AllIcons` 和平台已有资源确实无法表达需求时才新增自定义图标，并说明不能复用官方图标的原因。
- 选择或比较图标时，优先打开本地 `AllIcons` 浏览器：
  `.reference/icon-gallery/index.html`。该索引覆盖 Platform 262 的全部公开
  `AllIcons` 常量，支持搜索、分类筛选、明暗主题预览和点击复制常量名。
- IDEA 版本更新后，运行 `node .reference/icon-gallery/generate.mjs` 重新生成索引；
  生成器默认读取 `/Applications/IntelliJ IDEA.app/Contents`，也可通过
  `IDEA_HOME` 指定其他安装目录。详细说明见 `.reference/README.md`。

可通过本机 262 平台 jar 检索可用图标：

```bash
javap -classpath \
  "/Applications/IntelliJ IDEA.app/Contents/lib/intellij.platform.util.ui.jar" \
  'com.intellij.icons.AllIcons$General'
```

### 组件和视觉效果

- 优先使用 IntelliJ Platform 组件与工具类，例如 `ActionToolbar`、`ToolbarDecorator`、`JBPanel`、`JBLabel`、`JBScrollPane`、`JBLayeredPane`、`JBPopupFactory` 和 UI DSL。
- 图标按钮优先通过 Action System 构建，使用 `AnAction` / `DumbAwareAction`、官方 hover/pressed/disabled 状态和 tooltip。
- 尺寸、间距、边框和颜色优先使用 `JBUI`、`UIUtil`、Named Color 等平台 API，不硬编码不能适配缩放或主题的视觉值。
- 优先复用平台已有的工具栏、弹窗、通知、加载状态、空状态和编辑器装饰效果，不手工仿造相似 Swing 控件。

### 事件和状态

- 优先使用对应领域的官方事件与监听 API，例如：
  - 编辑器滚动使用 `VisibleAreaListener`
  - 文件标签切换使用 `FileEditorManagerListener`
  - IDE 服务状态使用 Message Bus
  - Terminal buffer 切换使用公开的 `StateFlow`，如 `TerminalOutputModelsSet.active`
- 有事件通知时不要使用定时轮询；有局部组件监听时不要使用全局 AWT 监听。
- 监听器、协程和订阅必须绑定正确生命周期，优先传入 parent `Disposable`；无法绑定时必须在 `dispose()` 中显式移除或取消。
- Terminal 内部 Editor 可能因 alternate screen buffer 切换而变化，不缓存会失效的 Editor、组件或 DataContext；应监听官方切换信号并重新解析。

### API 确认原则

1. 先在 `.reference/jetbrains/` 中检索官方文档和示例。
2. 再通过本机 IDEA 2026.2 的 jar、`javap`、`jar tf` 或 SDK 源码确认实际类、字段和方法。
3. 查找平台内相同语义的现有实现，优先沿用其图标、Action、组件和事件模式。
4. 只有官方能力确实不足时才自定义，并在代码注释中记录原因、替代方案及生命周期风险。
5. 尽量不用反射，但它不是被禁的：本项目直接面向 262 的公开 API 实现，公开 API 够用时**一律**直接调用。

### 什么时候可以反射

两种情形，都是**直接调用反而更糟**，不是图省事：

1. **目标是 Internal / 实验性 API，而功能又必须做。**
   JetBrains 的 plugin verifier 会把对这类 API 的直接引用报成问题，插件传不上 Marketplace；
   反射不产生字节码级引用，验证器看不到。
   现例：`SessionMessageNavigator.highlightingRangesViaReflection` 读 Terminal 高亮模型
   （`getHighlightingAt` / `HighlightingInfo` / `TextAttributesProvider` 都是 Internal，
   见 commit `99bfca7`，动机就是「避免 API 校验失败」）。

2. **公开 API 在同一平台版本内发生了二进制不兼容变更。**
   JVM 方法描述符包含返回类型，正常调用生成的字节码不可能同时匹配两组 build；而 Java 反射查找
   不看返回类型，两边都能正确执行。
   现例：`TerminalHost.createView` 调 `TerminalToolWindowTabsManager.detachTab`——262.8665 / 262.9437
   返回 `TerminalView`，262.10315+ 返回 `Unit`，而用户明确要求同一个插件包覆盖整个 262。

反射不是「绕过约定」的后门，而是这两种情形下唯一能同时满足功能与校验的做法。公开 API 够用时，
反射一律是错的选择。

用了就必须一并满足：

- **在注释里写清楚**为什么公开 API 不够用、反射的是哪个类型的哪个成员、平台改了之后会怎样。
- **失败要降级，不能抛**。反射的目标随时可能消失，代价只能是少一项能力，不能是整个功能崩掉
  （`SessionMessageNavigator` 的做法：调用异常时返回空列表）。
- **把反射关在一个函数里**，不外溢到调用方；对外只暴露稳定类型。
- **补一条测试钉住它**，否则平台换签名之后是静默失效。

仍然不做的：为**旧版** IntelliJ Platform 做反射回退或多版本适配（见上面「IntelliJ Platform 版本」一节）——
那与「公开 API 缺位」是两回事，本项目只支持 262。

## JetBrains 官方参考资料

项目根目录下保存了 JetBrains 官方资料的本地副本，目录 `.reference/` 已被 Git 忽略，不应提交到项目仓库。

- IntelliJ Platform SDK 文档：
  `.reference/jetbrains/intellij-sdk-docs`
- IntelliJ Platform SDK 官方示例：
  `.reference/jetbrains/intellij-sdk-code-samples`
- 本地资料来源和版本记录：
  `.reference/README.md`
- Embedded Terminal 文档：
  `.reference/jetbrains/intellij-sdk-docs/topics/reference_guide/embedded_terminal.md`

处理 IntelliJ Platform API、扩展点、生命周期、Terminal API 或插件兼容性问题时：

1. 优先使用 `rg` 检索上述本地官方文档和示例。
2. 结合项目使用的 2026.2 SDK 源码/API 校验具体接口，不凭旧版本经验猜测。
3. 本地资料找不到或可能已经更新时，再查询 JetBrains 官方在线文档或官方源码。
4. 不直接修改 `.reference/jetbrains/` 下的上游资料。

文档正文都在 `intellij-sdk-docs/topics/` 下，常用子目录：

- `topics/reference_guide/`：平台能力参考，含 `embedded_terminal.md`、`editors.md`、
  `icons.md`、`messaging_infrastructure.md`、`accessibility.md`、`settings_guide.md`
- `topics/user_interface_components/`：官方 UI 组件用法，含 `tool_windows.md`、
  `popups.md`、`lists_and_trees.md`、`kotlin_ui_dsl_version_2.md`、`dialog_wrapper.md`
- `topics/basics/`：`action_system.md`、`disposers.md`、`persisting_state_of_components.md`
  等基础机制
- `topics/ui/`：JetBrains UI 设计规范（视觉、交互、文案）
- `reference_guide/api_changes_list_2026.md`：262 的 API 变更清单

`images/`（69M）和 `topics/_generated/` 是噪音，检索时优先限定到具体子目录。

检索示例：

```bash
# 全量检索
rg "TerminalToolWindowTabsManager" .reference/jetbrains

# 限定文档正文，避免命中图片和生成文件
rg "VisibleAreaListener" .reference/jetbrains/intellij-sdk-docs/topics

# 在官方示例中找可直接参考的实现
rg -l "ToolWindowFactory" .reference/jetbrains/intellij-sdk-code-samples
```

更新本地文档：

```bash
git -C .reference/jetbrains/intellij-sdk-docs pull --ff-only
git -C .reference/jetbrains/intellij-sdk-code-samples pull --ff-only
```

如果 `.reference/` 不存在，可重新下载：

```bash
git clone --depth=1 --filter=blob:none --single-branch --branch main \
  https://github.com/JetBrains/intellij-sdk-docs.git \
  .reference/jetbrains/intellij-sdk-docs

git clone --depth=1 \
  https://github.com/JetBrains/intellij-sdk-code-samples.git \
  .reference/jetbrains/intellij-sdk-code-samples
```
