# voice-bridge.mjs

imux 电脑端语音听写的 Node 桥。插件（JVM 进程）启动本脚本，通过 stdin/stdout 的
JSON-lines 协议与它通信；识别引擎与录音来自用户自行安装的搜狗语音助手，脚本以绝对路径
require 其安装目录中的原生模块，不复制、不修改任何搜狗文件。

## 启动

```bash
node --force-node-api-uncaught-exceptions-policy=true voice-bridge.mjs \
  --app-root="/Users/<you>/Library/Application Support/Sogou/SpeechAssistant/sogou_voice_assistant.app" \
  --product-version=1.0.12 --product-id=macos_trunk --language=zh-cmn-Hans-CN
```

`node-gyp-build`（sogou_native_audio_pc / sogou_native_util_pc 的 JS 封装依赖）必须在
`NODE_PATH` 可解析；插件释放脚本时会在同级 `node_modules` 放一份。

## 协议

stdin（每行一个 JSON）：`start` / `stop` / `cancel` / `shutdown`，
另预留 `{"type":"audio","pcm":"<base64>"}`（IDE 端采集 PCM 的兜底，本期不启用）。

stdout（每行一个 JSON）：

- `{"type":"ready"}`：模块加载完成，可接受 start
- `{"type":"started"}`：识别已开始
- `{"type":"volume","value":0..1}`：约每 100ms
- `{"type":"temp","text":...}`：临时结果，仅用于预览
- `{"type":"final","text":...}`：稳定句，插件投递到终端
- `{"type":"error","code":...,"message":...}`
- `{"type":"complete"}`：stop 后本轮结束，回到可再次 start 的状态

## 平台

- macOS arm64：2026-11-28 真机冒烟通过（真人中文识别）。
- macOS x64 / Windows：桥脚本按通用方式写（arch 目录与 Resources 段按平台选择），
  待真机冒烟；Windows 还需验证 `nsrss.dll` 依赖与进程启动参数。
- Linux：搜狗无二进制，脚本直接退出码 2。

## 麦克风授权（macOS TCC）

录音发生在本 node 进程。首次冒烟时观察系统授权弹窗归属：
若 node 无 bundle 导致无法获得麦克风授权，则改用 IDE 端 Java 采集 48k/16bit 单声道 PCM、
经 stdin `audio` 帧喂给只做识别的桥进程（引擎只吃 PCM，与采集源解耦，spike 已验证）。
