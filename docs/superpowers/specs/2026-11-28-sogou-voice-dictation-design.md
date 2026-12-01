# 电脑端语音听写（借用搜狗识别引擎）设计

日期：2026-11-28
状态：待批准

## 1. 意图与背景

用户在电脑上大量通过语音向 CLI（Claude Code / Codex / Pi）输入，但不喜欢搜狗语音助手自己的浮窗界面，且它的文字回填在某些应用（如 Claude 桌面 App）里不生效。

目标：语音识别这一段直接加载搜狗语音助手安装目录里的原生引擎（不提取、不复制），交互（快捷键、录音状态、文字投递、错误提示）全部由 imux 插件承担，搜狗 App 本身永远不需要打开。

只做电脑端。手机端维持现状（各聊天平台自带转写 / 飞书识别），不在本期范围。

## 2. 已验证的事实（spike，2026-11-28）

一次性验证程序位于 `~/sogou-voice-spike/`（不进仓库），结论均有实测：

- 本机安装「搜狗语音输入法」1.0.12（Bundle `com.sogou.voiceassistant`），位于
  `~/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app`，Electron 应用。
- 识别引擎在 `Contents/Resources/app.asar.unpacked/node_modules/@tencent/` 下三个包：
  `sogou_native_nsrss_pc`（识别）、`sogou_native_audio_pc`（录音）、`sogou_native_util_pc`（设备标识）；
  另有 `Contents/Resources/BeaconAPI_Base.framework`（util 包按相对路径 `../../../../../../` 加载，必须一并提取）。
- 接口：`SGAsrEngine.initialize(params)` / `start()` / `writeAudio(Int16Array)` / `stop()` / `release()`，
  四个回调（开始、结果、错误、完成）。结果回调给 `{tempResult, stableResult, rawJson}`。
- 音频：48 kHz、单声道、16 bit PCM；`writeAudio` 的原生接口只认 `Int16Array`（JS 封装才收 Buffer）。
- 初始化参数固定集：语言 `zh-cmn-Hans-CN`、`puncMode=NORMAL_PUNCTUATION`、`vadMode=CONTINUOUS`、
  `vadDuration=5000`、`productCategory=sogou_ime`、`productId=macos_trunk`、`productVersion=1.0.12`、
  `deviceUuid`（由 util 模块从 IOPlatformUUID 生成并文件缓存，免初始化）、系统与网络信息。
- 服务：`wss://srss.speech.sogou.com/srss/v1/speech/streaming_recognize`，请求带类 SigV4 HMAC 签名
  和 `X-Srss-Cipher-Key-*` 自定义加密头——签名密钥与加密均封在二进制内，**不可直连，只能通过二进制**。
- 实测（两次真人发声）：完整链路出字，标点正确，最终句稳定；两次成功均为**直接加载安装目录原文件**。
- 提取副本实测（调研性质）：把所需文件复制到独立目录、以空白 `HOME` 运行同样成功，
  证明二进制不依赖搜狗 App 运行、不依赖本地状态；但产品方案不复制，直接用安装目录原文件
  （framework 的相对路径在原结构里天然正确，复制反而需要重组目录）。
- 运行时需要 Node（N-API 模块），本机 v22.22.0 验证通过；录音需要麦克风授权。

## 3. 目标、非目标、反目标

### 目标

1. IDE 内按快捷键开始/停止听写；连续识别（VAD 自动断句），稳定后的句子逐句进入当前活动终端的输入行。
2. 默认自动回车发送。识别出的句子先攒在插件里、不碰终端；连续 3 秒（可调 0–10 秒，0 表示识别一句发一句）没有新的识别内容，才把整段一次性放进输入框并回车，提示条显示倒计时。停顿后补充的句子会合并，不会把半句话提前放进输入框；主动停止时立即放入。设置中也可关闭自动发送，关闭后识别一句填一句、由用户自行发送。
3. 直接加载本机搜狗安装目录中的引擎文件，不复制、不提取；搜狗 App 可永不打开，但需保持安装。
4. 每一种失败都有明确提示和恢复入口（未装搜狗、无 Node、麦克风拒绝授权、断网、引擎错误、辅助进程死亡、搜狗升级后文件变化）。
5. 设置页可见完整状态：开关、Node 路径、检测到的搜狗安装路径与版本。

### 非目标（本期不做）

- 手机端任何改动。
- 终端之外的全局模拟按键输入（Claude 桌面 App 等场景）；识别结果只进 imux 会话终端。
- 口语转书面语（二进制里另有 `SGLlmEngine`，接口已探明，留作后续）。
- 内置、随插件分发或提取复制搜狗二进制；直接 require 安装目录原文件。
- Windows 入口开放（见平台结论）。

### 反目标（技术上做成了也算失败）

- 语音子系统崩溃、挂死、异常耗资源连累 IDE 或终端会话。
- 搜狗服务端失效时静默无反应：必须显式报错。
- 为低概率的协议变更去做请求签名/加密的逆向重写。

## 4. 平台与外部依赖结论

| 平台 | 结论 |
| --- | --- |
| macOS arm64 | 已端到端实测，首发支持 |
| macOS x64 | 二进制存在，未实测；代码按通用 darwin 写，有 Intel 机器验证后开放 |
| Windows x64 | 二进制是真 PE32+ DLL，但录音走 waveIn/WASAPI、`nsrss.dll` 依赖与进程启动方式（PowerShell 引号）均未验证；入口先隐藏，同一份 Node 脚本在真机跑通后开放 |
| Linux | 搜狗无二进制，明确不支持，设置页说明 |

外部前置条件（缺一则功能不可用并明确提示，不影响插件其余功能）：

1. 本机装有搜狗语音助手（仅作为「零件仓库」，不需要运行、登录或打开，但不能卸载）。
   插件直接 require 其安装目录中的 `.node` 与 framework，不复制任何文件。
2. 系统有可执行的 Node。三个 CLI 均依赖 Node，探测顺序：`PATH` → Homebrew（`/opt/homebrew/bin`、`/usr/local/bin`）
   → nvm / fnm / mise 版本目录；设置页可手动指定路径。
3. 麦克风授权。注意：录音发生在 Node 子进程，macOS TCC 授权归属（IDE 还是 node）需在真机确认；
   若系统把 node 当作独立责任主体且无 bundle 无法授权，退回方案是由 IDE 用 Java 音频 API 采集 PCM、
   通过 stdin 喂给只负责识别的 node 进程（spike 已证明识别与采集可解耦，引擎只吃 PCM 帧）。

合规：不复制、不分发搜狗/腾讯专有二进制，也不修改其文件；插件只在用户自己机器上、
按文件原路径加载用户自行安装的软件。功能说明与 README 写明：识别服务由搜狗提供，
搜狗卸载或其服务策略变化会导致功能失效。

## 5. 方案比选

1. **直接加载安装目录原文件 + Node 辅助进程（选定）**：实测可行；工程量最小；
   framework 相对路径在原安装结构里天然正确；文件保持官方签名完整状态。
   搜狗自更新地址为占位符（不会自动升级），插件另记录上次可用版本并在文件变化时提示。
2. 自动提取到插件私有目录：调研中已验证可行（卸载搜狗后仍可用、版本冻结），
   但需要重组 framework 相对路径、多一份副本与提取流程，收益仅是「可卸载搜狗」，
   本期不做；接口上保留替换为该策略的空间。
3. 插件内置搜狗二进制：开箱即用但属于未经授权分发专有软件，插件商店上架有法律风险，否决。
4. 绕过二进制直连 `srss.speech.sogou.com`：调研实测其忽略系统代理、自带 TLS/WS/Opus 栈，
   dyld interpose 被硬化签名与系统拒绝；继续需 inline hook 机器码并逆向 HMAC 签名密钥派生、
   音频加密与设备指纹，工作量以周计且每次服务端调整都要重做，否决。
5. macOS 系统听写 / 本地 Whisper：合法、稳定、零外部依赖，作为 v2 备选退路；
   本期不实现，但语音服务抽象按「识别源可替换」设计，便于日后接入。

## 6. 架构设计

### 6.1 组成

```
[AnAction 快捷键 / 设置页]
        │
[VoiceDictationService（应用级 Kotlin 服务，状态机）]
        │ stdio，JSON-lines
[Node 辅助进程 voice-bridge.mjs（插件资源，随插件分发的是我们自己的脚本）]
        │ require（绝对路径，只读，不复制）
[搜狗安装目录中的原生模块（三包 + Contents/Resources/BeaconAPI_Base.framework）]
        │ wss
[srss.speech.sogou.com]
```

识别出的稳定句回到 Kotlin 后，投递到当前活动终端：
`TerminalView.createSendTextBuilder().requireBracketedPasteMode().trySend(text)`
（复用现有 API，与手机消息提交同源；自动发送时静默窗口结束后把整段一次性放进输入行并回车）。

### 6.2 安装探测 VoiceInstallationDetector

- 探测路径：`~/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app`；
  另探测 `/Library/Input Methods/SogouInput.app` 内是否附带同结构副本（实现时核实，多一个来源即可）。
- 校验三份 `.node`（darwin-arm64/x64 按机器架构选）与
  `Contents/Resources/BeaconAPI_Base.framework` 是否齐全；读 Info.plist 取产品版本传给初始化参数。
- 不复制文件：只产出「安装根路径 + 版本」交给 Node 桥，由 mjs 用绝对路径 require。
- 记录上次成功使用的版本；检测到版本变化时照常尝试、失败则明确提示「搜狗更新后语音功能失效，
  可在设置中指定旧版路径」，不影响插件其余功能。
- 设置页显示检测到的路径与版本，允许手动指定 `.app` 位置（多版本并存的情况）。

### 6.3 Node 辅助进程与协议

`voice-bridge.mjs` 是我们自写的薄桥，逻辑直接采用 spike 验证过的写法（加载路径、初始化参数集、
48k/16bit/单声道、`Int16Array` 喂入、回调映射）。经 stdin/stdout 走 JSON-lines：

- 请求：`start`（可带语言）、`stop`、`cancel`（丢弃未落字的结果）、`shutdown`
- 事件：`ready`、`started`、`volume`、`temp`（临时结果，仅驱动浮层预览，不入终端）、
  `final`（稳定句，入终端）、`error`（带码与消息）、`complete`

进程随应用级 `Disposable` 管理：IDE 退出强杀；异常死亡上报状态机并允许重启；
不加载任何搜狗界面/Electron 代码，只 require 三个原生包。

### 6.4 状态机与交互

状态：`UNAVAILABLE`（前置缺失）/ `IDLE` / `STARTING` / `RECORDING` / `STOPPING` / `ERROR`。

- 注册 AnAction「Imux 语音听写」，默认快捷键 Cmd+Alt+V（可在 Keymap 改）：
  IDLE 时开始；RECORDING 时停止。`UNAVAILABLE` 时弹说明通知。
- 录音中在终端区域显示浮层（沿用插件现有终端浮层机制，并遵守「原生查找框打开时隐藏」的既有约定）：
  音量、临时结果预览、错误；停止后浮层消失。
- 稳定句逐句以括号粘贴追加进当前活动终端输入行；终端不是 Running 状态时弹出通知并带上这句话，不写剪贴板。

### 6.5 状态可见、有进有出

- 开了能关：设置页总开关；关闭时停进程、动作失效、浮层不出现。
- 失败能重来：错误浮层带「重试」；进程死亡自动回到 IDLE 并提示。
- 路径能重选：设置页显示搜狗安装路径与版本，可手动指定其他 `.app`（版本变化或多版本并存）。
- 每种状态在浮层或设置页有对应显示，退出后复原。

### 6.6 交付清单对照（按项目 AGENTS.md）

- **入口**：快捷键 Action、设置页（Settings → Tools → Imux 新增「语音」分区）。
  会话面板/标签图标/终端右键菜单本期不加（语音与具体会话无绑定关系，作用对象是当前焦点终端）。
- **说话触发的 MCP 工具**：不提供。语音输入必须使用电脑本机麦克风，MCP 调用方（手机或另一会话）
  不在电脑前，触发无意义——结论明确记录，而非遗漏。
- **三个 CLI**：与 CLI 种类无关，投递目标统一是 `TerminalView`；括号粘贴对三者通用，
  对 Codex 注意只粘贴不混入回车（沿用现有 `submitText` 的既有行为）。
- **手机桥接**：不涉及；手机语音转写路径不变。
- **三个平台**：见第 4 节。
- **多语言**：`src/main/resources/messages/` 全部语言文件同步新增文案。
- **文档与宣传**：README、docs/guide、plugin.xml 描述同步；功能落地后按 imux-promo-video
  skill 在宣传视频中加入语音听写镜头。

## 7. 测试计划

- 单测（JUnit 4、中文反引号方法名，IO 走可注入参数）：
  - 安装探测：在临时目录构造伪造 `.app`，断言三包 + framework 的判定逻辑、版本读取、
    源缺失/结构变化时报明确错误、多路径选择。
  - Node 探测：注入 `PATH` 与目录布局，验证选取顺序与失败结论。
  - JSON-lines 协议解析与状态机迁移（含子进程死亡、error 事件、cancel 丢弃结果）。
  - 终端投递分支：Running / 非 Running（提示且不丢字）。
  - 读源文件做结构断言的用例按既有 `SourceCode` 模式并在 `tasks.test.inputs` 声明。
- 真机手测清单：正常多句听写自动回车、关闭自动发送后只落字、停止/取消、切换终端标签后投递目标正确、
  麦克风拒绝授权、杀掉 node 后的报错与重试、断网报错、搜狗 App 同时运行时不冲突、
  移走/改名搜狗目录后报错与重新指定路径、IDE 退出后进程不残留。
- Windows 验证通过后补充：PowerShell 下启动参数、waveIn 录音、`nsrss.dll` 依赖。

## 8. 留给实现阶段的决定（我的预设，实现时可调整）

- 默认快捷键 Cmd+Alt+V；默认语言普通话；默认自动回车，等待 3 秒。
- Node 脚本用 `.mjs`（Node 18+ 均支持，与三个 CLI 携带的现代 Node 相符）。
- 直接使用安装目录文件、不做版本冻结；记录上次可用版本，检测到变化时提示，
  并允许手动指定其他 `.app` 路径（将来若需要可再加提取冻结策略）。
