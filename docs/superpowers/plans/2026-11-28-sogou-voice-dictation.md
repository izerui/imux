# 电脑端语音听写 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 IDE 内按快捷键说话，借用搜狗安装目录中的识别引擎出字，直接输入当前活动终端（可选自动回车发送），并提供剪贴板兜底。

**Architecture:** 插件（Kotlin，应用级服务 + 状态机）启动一个我们自写的 Node 桥进程 `voice-bridge.mjs`；桥进程用绝对路径 require 搜狗安装目录中的三个原生包（不复制文件），负责录音与识别，经 stdio JSON-lines 与 Kotlin 通信。最终稳定句通过 `TerminalSendTextBuilder.trySend` 投递到当前活动终端。Mac arm64 首发；Mac x64/Windows 写通用代码但标实验性待真机验证；Linux 不支持。

**Tech Stack:** Kotlin、IntelliJ Platform 262（UI DSL v2、AnAction、PersistentStateComponent、GeneralCommandLine、TerminalView/TerminalToolWindowTabsManager）、JUnit 4、Node ≥18 + N-API。

**Spec:** `docs/superpowers/specs/2026-11-28-sogou-voice-dictation-design.md`（含 spike 验证过的接口与参数真值，执行者必读）

## Global Constraints

- 仅支持 IntelliJ Platform build 262+，不做旧版兼容分支。
- 不复制、不修改、不分发搜狗/腾讯二进制；只以绝对路径 require 用户自行安装的搜狗语音助手内的原文件。
- 识别接口真值（spike 实测）：引擎类 `SGAsrEngine`；参数 `language="zh-cmn-Hans-CN"`、`model="default"`、`puncMode="NORMAL_PUNCTUATION"`、`vadEngine="DEFAULT"`、`vadMode="CONTINUOUS"`、`vadDuration=5000`、`singleUtterance=false`、`interimResults=true`、`traditionalChinese=false`、`sampleRate=48000`、`channel=1`、`bitDepth=16`、`productCategory="sogou_ime"`、`productId="macos_trunk"`（Windows 为 `windows_trunk`）、`productVersion` 取 Info.plist 版本、`deviceUuid` 取 util 包 `BeaconSDK.getDeviceUUID()`、`deviceCategory="pc"`、`osCategory`/`osVersion`/`networkType="WIFI"`、`enableConvertNumber=true`。
- 音频 48 kHz/单声道/16 bit；喂原生引擎必须是 `Int16Array`（Buffer 会抛 `Expected Int16Array`）。
- Node 必须带 `--force-node-api-uncaught-exceptions-policy=true`；`writeAudio` 在 stop 后返回 -4 属正常，不报错。
- 测试只用 JUnit 4、中文反引号方法名；方法名含全称词时每条分支独立断言；分派逻辑用可注入 IO 参数断言收到的输入；读源文件做结构断言时复用 `SourceCode` 并在 `tasks.test.inputs` 声明。
- 用户可见文案进 `src/main/resources/messages/` 全部 10 个语言文件；用 `key="..." bundle="messages.ImuxBundle"` 引用。
- 平台原生 UI 优先：图标用 `AllIcons`，组件用 JB*/UI DSL；进程与监听绑应用级 `Disposable`。
- 默认快捷键 Cmd+Alt+V（Mac）/ Ctrl+Alt+V（Win/Linux 占位）；默认不自动回车；默认语言普通话。

## Review Focus

1. **搜狗 App 同时运行**：同一 `.node`/framework 被两个进程加载、同一麦克风被双方采集时是否冲突——真机手测（Task 9），不支持的环境要在设置页状态里说明。
2. **Node 探测在版本管理器下失效**：nvm/fnm/mise 的 node 是 `$HOME/.<mgr>/versions/node/v*/bin/node` 且 PATH 可能不含；探测必须覆盖，Task 1 用注入的 PATH/家目录布局断言。
3. **macOS 麦克风 TCC 归属**：录音发生在无 bundle 的 node 子进程，系统可能不弹授权或拒绝；Task 3 真机确认授权弹窗归属，若拿不到授权，按 spec §4 退回 IDE 端 Java 采集 PCM、stdin 喂桥进程（Task 5 协议预留 `audio` 帧），不要静默失败。
4. **括号粘贴未就绪**：`trySend` 在 bracketed paste 未开启时返回 false；必须如实提示 NOT_READY 并保留文字（剪贴板兜底），不能丢字，Task 6 测试覆盖。
5. **桥进程异常退出 / 长录音 / IDE 退出残留**：stderr 噪音（profiling/gcda）不得污染协议；进程死亡要回 IDLE 可重试；IDE 退出必须杀掉子进程，Task 5 测试与 Task 9 真机清单覆盖。
6. **多窗口多终端定位**：`activeTerminalView` 必须取当前焦点项目的选中标签，投错窗口比不投递更糟；Task 6 纯逻辑可测部分以可注入的 viewAt 断言选择。

---

### Task 1: 语音设置持久化与 Node 运行时探测

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceSettings.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/voice/NodeRuntimeDetector.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/NodeRuntimeDetectorTest.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceSettingsTest.kt`

**Interfaces:**
- Produces:
  - `data class VoiceSettingsState(val enabled: Boolean = true, val nodePath: String = "", val sogouAppPath: String = "", val autoSubmit: Boolean = false, val language: String = "zh-cmn-Hans-CN", val copyToClipboardMode: Boolean = false, val lastWorkingVersion: String = "")`
  - `VoiceSettings.getInstance(): VoiceSettings`（application service，`@State(name="ImuxVoice", storage=Storage("imux-voice.xml"))`），`var state: VoiceSettingsState`、`update(transform)`。
  - `data class NodeExecutable(val path: String, val version: String?)`
  - `class NodeRuntimeDetector(private val pathEnv: String? = System.getenv("PATH"), private val home: String = System.getProperty("user.home"), private val isExecutable: (String)->Boolean = { f -> java.io.File(f).canExecute() }, private val runVersion: (String)->String? = ::defaultRunVersion)`
    - `fun detect(configured: String): NodeExecutable?` — configured 非空且可执行先用；否则按 PATH 各段、Homebrew（`<home>/opt/homebrew/bin/node`、`/usr/local/bin/node`）、nvm/fnm/mise/volta（`<home>/.nvm/versions/node/*/bin/node`、`.fnm/node-versions/*/installation/bin/node`、`.local/share/mise/installs/node/*/bin/node`、`.volta/bin/node`）顺序取第一个可执行文件。
    - `fun versionOf(bin: String): String?` — 跑 `node -v`，去 `v` 前缀与空白，失败 null。companion 提供 `defaultRunVersion`。

- [ ] **Step 1: 写失败测试**

`NodeRuntimeDetectorTest`（临时目录建假的可执行 node，注入 `pathEnv`/`home`/`isExecutable`/`runVersion`，不碰真实文件系统语义）：
- `配置的路径可执行时优先用配置的路径`
- `PATH 中存在 node 时取 PATH 中的第一个`
- `PATH 没有时依次能从 nvm 版本目录找到 node`
- `PATH 没有时依次能从 HomeBook Homebrew 路径找到 node`（方法名只承诺一支，不要用全称词）
- `任何地方都没有时返回 null`
- `配置路径不存在时回退到 PATH`
- `两个候选目录各自的选择都要走到`：对 nvm 与 homebrew 两个分支分别构造只命中该分支的布局，断言返回路径等于该分支文件（分派断言，见 Review Focus 2）。

`VoiceSettingsTest`：`update 后状态字段被持久化`（改 enabled/autoSubmit/nodePath 后再读一致）。

- [ ] **Step 2: 运行确认失败**：`./gradlew test --tests '*NodeRuntimeDetectorTest' --tests '*VoiceSettingsTest'`，Expected: 编译失败/类不存在。

- [ ] **Step 3: 实现**两个类，`VoiceSettings` 沿用仓库现有 `PersistentStateComponent` 模式（参照 `RobotStore.kt` 的 service/getInstance 写法）。

- [ ] **Step 4: 测试通过**：同上命令 Expected: PASS。

- [ ] **Step 5: 提交**：`feat: 语音听写设置与 Node 运行时探测`

---

### Task 2: 搜狗安装探测

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceInstallationDetector.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceInstallationDetectorTest.kt`

**Interfaces:**
- Consumes: `VoiceSettingsState.sogouAppPath`（可空，手动指定）。
- Produces:
  - `data class SogouInstallation(val appRoot: String, val version: String, val archNodeDir: String)`
  - `sealed interface DetectionResult { data class Found(val install: SogouInstallation): DetectionResult; data class Missing(val reason: String): DetectionResult }`
  - `class VoiceInstallationDetector(private val os: String = System.getProperty("os.name"), private val home: String = System.getProperty("user.home"), private val exists: (String)->Boolean = { java.io.File(it).exists() })`
    - `fun detect(configuredPath: String): DetectionResult`
    - 结构校验（macOS）：`<app>/Contents/Resources/app.asar.unpacked/node_modules/@tencent/sogou_native_nsrss_pc/prebuilds/darwin-arm64/@tencent+sogou_native_nsrss_pc.node`（x64 为 `darwin-x64`）、`.../sogou_native_audio_pc/prebuilds/...`、`.../sogou_native_util_pc/prebuilds/...`、`<app>/Contents/Resources/BeaconAPI_Base.framework/Versions/A/BeaconAPI_Base`。
    - Windows 结构：`<dir>/Resources/app.asar.unpacked/node_modules/@tencent/*/prebuilds/win32-x64/*.node`（实现时以真实 Windows 安装为准，先按 macOS 包内 win32-x64 布局写，标实验性）。
    - 版本：macOS 读 `Contents/Info.plist` 的 `CFBundleShortVersionString`（用 `PlistUtil.loadPlist` 或简单解析，实现时确认平台 API；测试中用临时 plist 文件）。
    - 默认路径：`<home>/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app`；手动指定优先。
    - Linux 直接返回 `Missing("不支持的平台")`。

- [ ] **Step 1: 写失败测试**（用 `@TempDir` 造伪造 `.app` 目录树与 Info.plist；exists 用真实文件 `File::exists`）：
  - `默认位置存在完整结构时返回 Found 并读出版本`
  - `手动指定路径优先于默认位置`
  - `缺少识别模块时返回 Missing 且原因包含具体缺失文件`
  - `缺少 framework 时返回 Missing`（与上一条分别独立断言）
  - `苹果芯片查 darwin-arm64 目录`、`Intel 查 darwin-x64 目录`（两支分别构造，见 Review Focus 分派要求）
  - `Linux 一律返回 Missing`

- [ ] **Step 2: 运行确认失败**：`./gradlew test --tests '*VoiceInstallationDetectorTest'`，Expected: 类不存在。

- [ ] **Step 3: 实现** `VoiceInstallationDetector`。

- [ ] **Step 4: 测试通过**，Expected: PASS。

- [ ] **Step 5: 提交**：`feat: 搜狗语音安装目录与完整性探测`

---

### Task 3: Node 桥脚本 voice-bridge.mjs

**Files:**
- Create: `src/main/resources/voice/voice-bridge.mjs`（随插件分发；不打包进 jar 后无法 require 同目录原生模块，故构建时需释放为临时文件，Task 5 处理释放）
- Create: `src/main/resources/voice/README.md`（说明该脚本协议与真机冒烟步骤）

**Interfaces:**
- Consumes（命令行参数）：`--app-root=<path>`（搜狗 .app 根）、`--product-version=<v>`、`--language=<code>`、`--product-id=macos_trunk|windows_trunk`。
- 协议（stdin/stdout JSON-lines，一行一个 JSON；stderr 只写人类日志，含 profiling 噪音过滤）：
  - 入：`{"type":"start"}`、`{"type":"stop"}`、`{"type":"cancel"}`、`{"type":"shutdown"}`；预留 `{"type":"audio","pcm":"<base64 Int16 PCM>"}`（IDE 端录音兜底，本期不发送）。
  - 出：`{"type":"ready"}`、`{"type":"started"}`、`{"type":"volume","value":0..1}`、`{"type":"temp","text":...}`、`{"type":"final","text":...}`、`{"type":"error","code":...,"message":...}`、`{"type":"complete"}`。
- 内部逻辑严格照搬 `~/sogou-voice-spike/spike.js`（已验证）：
  - require 路径：`<app-root>/Contents/Resources/app.asar.unpacked/node_modules/@tencent/sogou_native_nsrss_pc/prebuilds/<arch>/@tencent+sogou_native_nsrss_pc.node`；audio/util 两包 require 其 `lib/index.js`（需 `node-gyp-build` 可解析——桥脚本释放目录旁不带 node_modules，改为**直接 require win32/darwin 对应 .node 原生导出**：audio 包的 JS 封装依赖 node-gyp-build，因此实现时确认两种走法：(a) 释放时一并放一份 node-gyp-build；(b) 直接 require audio 的 `.node` 并自行 new AudioRecorder。先做 (a)：构建资源中带 `node_modules/node-gyp-build`，释放到桥脚本旁）。
  - 回调映射：start→`started`；result 的 `tempResult`→`temp`、`stableResult`→`final`；error→`error`；complete→`complete`。
  - 录音：`new AudioRecorder({sampleRate:48000,channels:1,bitsPerSample:16})`，data 转 `Int16Array` 喂引擎。
  - `stop` 后 5 秒内等 complete，然后空闲等下一次 start（引擎可重建：每次 start 重新 initialize 一个引擎，stop/release，简单可靠）。
  - 退出：`shutdown` → release/stop 录音 → `process.exit(0)`。

- [ ] **Step 1: 写脚本**（含逐行协议日志开关 `VOICE_BRIDGE_DEBUG=1`）。

- [ ] **Step 2: 真机冒烟（Mac arm64）**：手工跑

```bash
node --force-node-api-uncaught-exceptions-policy=true \
  src/main/resources/voice/voice-bridge.mjs \
  --app-root="$HOME/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app" \
  --product-version=1.0.12 --product-id=macos_trunk --language=zh-cmn-Hans-CN
# stdin 依次发：{"type":"start"}  → 说话 → {"type":"stop"} → {"type":"shutdown"}
```

Expected: `ready`/`started`/`temp...`/`final` 含真实中文。**此步必须真人发声通过才允许进入 Task 4；不通过先修脚本。** 同时确认系统麦克风授权弹窗归属（Review Focus 3），把结论写进 README。

- [ ] **Step 3: 提交**：`feat: 搜狗语音 Node 桥脚本与 stdio 协议`

---

### Task 4: JSON-lines 协议模型与解析

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceProtocol.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceProtocolTest.kt`

**Interfaces:**
- Produces:
  - `sealed interface VoiceEvent`：`Ready`、`Started`、`Volume(val value: Double)`、`Temp(val text: String)`、`Final(val text: String)`、`Error(val code: Int?, val message: String)`、`Complete`。
  - `sealed interface VoiceCommand`：`Start`、`Stop`、`Cancel`、`Shutdown`、`Audio(val pcmBase64: String)`；各自 `fun toLine(): String`。
  - `object VoiceProtocol { fun parseEvent(line: String): VoiceEvent? }`（非法/未知行返回 null，不抛；`final/temp` 空文本按 spec 不产出事件，由调用方忽略）。

- [ ] **Step 1: 写失败测试**：每种事件一行 JSON 解析出对应类型与字段；`Final 空文本解析为 null`、`未知 type 返回 null`、`坏 JSON 返回 null`；`命令序列化后再被 Node 端语义接受`（断言 JSON 字段名与值即可：Start→`{"type":"start"}`）。

- [ ] **Step 2: 运行确认失败**，Expected: 类不存在。

- [ ] **Step 3: 实现**（Gson，仓库已用）。

- [ ] **Step 4: PASS 后提交**：`feat: 语音桥 JSON-lines 协议模型`

---

### Task 5: 桥进程管理与听写状态机

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceBridgeProcess.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationService.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceBridgeFiles.kt`（释放 jar 内 `voice/` 资源到插件配置目录 `voice/bridge/`，含 node-gyp-build，按内容 hash 幂等覆盖）
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceDictationServiceTest.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceBridgeFilesTest.kt`

**Interfaces:**
- Consumes: `NodeRuntimeDetector`、`VoiceInstallationDetector`、`VoiceProtocol`、`VoiceSettings`。
- Produces:
  - `enum class VoiceState { UNAVAILABLE, IDLE, STARTING, RECORDING, STOPPING, ERROR }`
  - `sealed interface VoiceToggleResult { data class NowIn(val state: VoiceState): VoiceToggleResult; data class Unavailable(val reason: String): VoiceToggleResult }`
  - `interface VoiceEventSink { fun onState(state: VoiceState); fun onTemp(text: String); fun onVolume(v: Double); fun onFinal(text: String); fun onError(message: String) }`（Service 持有监听者列表，EDT 回调）
  - `class VoiceBridgeProcess(private val commandBuilder: (List<String>)->ProcessBuilderLike, parent: Disposable)`：`start(args)`, `send(VoiceCommand)`, `stopProcess()`；stdout 按行喂解析器；stderr 过滤 `profiling:`/`gcda`；进程退出回调。用接口 `ProcessGateway` 包住 `GeneralCommandLine`，测试注入假进程（队列喂行）。
  - `@Service(APP) class VoiceDictationService(scope: CoroutineScope)`：
    - `fun addSink(sink: VoiceEventSink, parent: Disposable)`
    - `suspend fun toggle(): VoiceToggleResult`（IDLE/ERROR→start；RECORDING/STARTING→stop；UNAVAILABLE→带原因失败）
    - `suspend fun startClipboardSession()` / 活动终端会话的差异只在 `onFinal` 的投递策略（Task 6 注入）。
    - 状态迁移严格化：STARTING 收到 `Started`→RECORDING；`Final` 累积；stop→STOPPING，`Complete`→IDLE；`Error`→ERROR；进程死亡→ERROR(可重试)；cancel 丢弃未落字 final。
    - 冷启动懒加载：首次 toggle 才探测 Node/搜狗、释放文件、起进程；`ready` 前 start 命令排队。
    - 版本变化提示：每次启动比对检测到的搜狗版本与 `VoiceSettingsState.lastWorkingVersion`（首次成功完成一次识别后写入）；不同则先照常尝试，同时经 sink 给出非阻断提示"搜狗已更新，语音功能若失效可在设置中指定旧版路径"。
    - `shutdown`/Disposable：杀进程，IDE 退出无残留（Review Focus 5）。

- [ ] **Step 1: 写失败测试**（假 ProcessGateway 逐行吐事件）：
  - `就绪后 start 收到 started 进入录音并把临时结果与音量转给监听者`
  - `稳定句通过注入的投递策略输出且默认不标记发送`
  - `stop 后收到 complete 回到空闲`
  - `cancel 后本轮 final 不投递`
  - `进程中途退出转为错误状态并允许再次开始`
  - `未装搜狗与找不到 node 分别给出不同的不可用原因`（两条分支独立断言）
  - `搜狗版本与上次成功版本不同时给出非阻断更新提示但仍照常启动`
  - `切换状态时发送的每条命令都要到达进程`：断言假进程收到的命令行序列（分派/IO 断言）。
  - `VoiceBridgeFiles`：释放两次内容幂等；hash 变化时覆盖；缺资源报错。

- [ ] **Step 2: 运行确认失败**。

- [ ] **Step 3: 实现三个类**（协程调度：进程 IO 在 `Dispatchers.IO`，监听者回调切 EDT）。

- [ ] **Step 4: PASS 后提交**：`feat: 语音桥进程管理与听写状态机`

---

### Task 6: 投递到活动终端 / 剪贴板

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceTerminalSink.kt`
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceTerminalSinkTest.kt`

**Interfaces:**
- Consumes: `TerminalToolWindowTabsManager`（取当前项目选中标签的 `TerminalView`）、`TerminalView.createSendTextBuilder()`、`TerminalViewSessionState.Running`；参考 `ImuxTerminalSessionPort.submitOnce/submitText`（`requireBracketedPasteMode().shouldExecute().trySend` 的现成写法）。
- Produces:
  - `sealed interface VoiceDeliveryResult { object SentToTerminal; data class CopiedToClipboard(val reason: String); object NotReady }`
  - `class VoiceTerminalSink(private val viewAt: (Project?)->TerminalView? = ::activeTerminalView, private val clipboard: (String)->Unit = ::copyToClipboard)`：
    - `fun deliver(text: String, autoSubmit: Boolean, clipboardMode: Boolean): VoiceDeliveryResult`（EDT 调用）
    - clipboardMode 或 view 非 Running 或 `trySend` 返回 false（NOT_READY，Review Focus 4）→ 写剪贴板，NotReady 时附带"终端未就绪，已复制到剪贴板"。
    - autoSubmit=true 才在 builder 上加 `shouldExecute()`；否则只 `requireBracketedPasteMode().trySend(text)`。

- [ ] **Step 1: 写失败测试**：用假 view/builder 记录调用——
  - `运行中终端默认只粘贴不回车`（断言 builder 未收到 execute 标志）
  - `开启自动发送时粘贴并回车`
  - `剪贴板模式直接写剪贴板不碰终端`
  - `终端不在运行时文字进剪贴板且不丢失`
  - `trySend 返回 false 时文字进剪贴板`（NotReady 分支）。

- [ ] **Step 2: 确认失败 → Step 3: 实现**（真实 `activeTerminalView` 用 `ProjectManager.getInstance().openProjects` 取焦点项目 + `TerminalToolWindowTabsManager` 选中标签；多窗口选择逻辑见 Review Focus 6，真机清单复核）。
- [ ] **Step 4: PASS 后提交**：`feat: 语音识别结果投递活动终端与剪贴板兜底`

---

### Task 7: 动作、快捷键与接线

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceDictationAction.kt`
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceClipboardDictationAction.kt`
- Modify: `src/main/resources/META-INF/plugin.xml`（两个 action；主快捷键 Mac `meta alt V`，Win/Linux `control alt V`；不进终端右键菜单）
- Test: `src/test/kotlin/com/github/izerui/imux/voice/VoiceWiringSourceTest.kt`

**Interfaces:**
- `VoiceDictationAction : DumbAwareAction`：`actionPerformed` 调 `VoiceDictationService.toggle()`；`update` 按状态切换 icon/tooltip（录音中 AllIcons.General.InspectionsPause 或语义相符图标，以 `.reference/icon-gallery` 核实后定，文字"开始/停止语音听写"）。
- `VoiceClipboardDictationAction`：一次开始/停止的剪贴板会话。

- [ ] **Step 1: 写源结构测试**（读 plugin.xml 文本，复用 `SourceCode` 归一化，加入 `tasks.test.inputs`）：`plugin xml 同时注册听写动作与剪贴板动作`、`听写动作声明了 Mac 与默认两套快捷键`、`Linux 上不隐藏入口但设置页说明不支持`（按 spec：Linux 仅状态不可用，不禁用动作，便于用户看到解释）。

- [ ] **Step 2: 确认失败 → Step 3: 实现动作与 plugin.xml；动作通过 service 收集 final 并在 EDT 调 VoiceTerminalSink，监听随 Disposable 注册/移除。**
- [ ] **Step 4: PASS → 提交**：`feat: 语音听写动作、快捷键与接线`

---

### Task 8: 录音浮层

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/VoiceOverlay.kt`
- Modify（如需）: 复用 `terminal/TerminalOverlayPane.kt`、`terminal/TerminalNoticeOverlay.kt` 的挂载与显隐模式（含"终端原生查找框打开时隐藏、关闭后按状态恢复"的既有约定，最近提交 f785b4f6）。

**Interfaces:**
- `class VoiceOverlay(parent: Disposable) : VoiceEventSink`：录音中显示音量条 + temp 预览 + 错误/重试入口；STOPPING 显示"识别中…"；IDLE/UNAVAILABLE 隐藏。JBUI/UIUtil 尺寸与配色，不硬编码。

- [ ] **Step 1: 实现浮层并挂到 VoiceDictationService 的监听者**。
- [ ] **Step 2: 真机检查**（手测记录，无自动化）：深浅色主题、缩放、与查找框浮层的互斥显隐、切标签/关标签后浮层不残留。
- [ ] **Step 3: 提交**：`feat: 语音听写录音浮层与显隐恢复`

---

### Task 9: 设置页与多语言

**Files:**
- Create: `src/main/kotlin/com/github/izerui/imux/voice/settings/ImuxVoiceConfigurable.kt`
- Modify: `src/main/resources/META-INF/plugin.xml`（applicationConfigurable 挂 `parentId="com.github.izerui.imux.settings"`，key/bundle 引用）
- Modify: `src/main/resources/messages/ImuxBundle*.properties`（10 个文件全部同步）

- [ ] **Step 1: UI DSL v2 设置页**：总开关；Node 路径文本框 + 「自动检测」按钮（显示检测结果与版本）；搜狗路径文本框 + 「浏览…」「自动检测」（显示 Found/Missing 原因与版本）；自动发送勾选；剪贴板模式勾选；平台不支持时整区禁用并显示原因（Linux）；Windows 控件可见但标注"实验性，待真机验证"。
- [ ] **Step 2: 文案 key 加进英文主文件与全部 9 个其他语言文件**（zh_CN 为完整中文，其余按各文件现有完成度；不得漏 key）。
- [ ] **Step 3: 源结构测试**：读 ImuxVoiceConfigurable.kt 与 plugin.xml（`SourceCode` + inputs 声明），断言配置项 anchor id 与子页注册。
- [ ] **Step 4: `./gradlew buildPlugin` 成功 → 提交**：`feat: 语音听写设置页与多语言文案`

---

### Task 10: 整体真机验证、文档与宣传

**Files:**
- Modify: `README.md`、`docs/guide.md`、`src/main/resources/META-INF/plugin.xml` 描述段。

- [ ] **Step 1: 真机手测清单逐项过并记录**（Mac arm64 必做）：多句听写落字不回车；自动发送开/关；停止/取消；切换终端标签投递目标正确；多窗口焦点（Review Focus 6）；搜狗 App 同时开着录音（Review Focus 1）；麦克风拒绝授权后的提示与重试；杀 node 后报错与重试；断网报错；移走搜狗目录后报错与重新指定路径；IDE 退出 `ps` 无残留 node；TCC 授权归属结论（Review Focus 3，必要时补 IDE 端采集）。
- [ ] **Step 2: Mac x64/Windows 同一份冒烟**：在真机按 Task 3 的命令跑桥脚本；Windows 额外验 PowerShell 下 GeneralCommandLine 参数引用（参照仓库 Windows 引号修复提交 19e3dd3a/2cfa835f 与 AgentCommand 的 Windows 分支）与 `nsrss.dll` 依赖；通过后去掉设置页"实验性"标注，不通过则保留并在文档说明。
- [ ] **Step 3: `./gradlew verifyPlugin` 通过**。
- [ ] **Step 4: README/guide/plugin.xml**：写清三平台结论、前置条件（装搜狗、Node、麦克风授权）、合规说明（识别服务由搜狗提供，卸载/失效行为）。
- [ ] **Step 5: 用 imux-promo-video skill 更新宣传视频**（加语音听写镜头）。
- [ ] **Step 6: 提交**：`docs: 语音听写功能说明、平台结论与宣传更新`
