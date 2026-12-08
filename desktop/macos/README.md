# imux 桌面监视器（macOS）

菜单栏常驻的小应用：总览所有 JetBrains IDE 里 imux 会话的状态与进度，点击跳转到对应的 IDE 窗口与会话标签。

- 构建：`./build-app.sh` → `build/Imux Monitor.app`。应用图标与菜单栏图标都是 imux 插件自己的图标；应用图标 `Resources/AppIcon.icns` 由 `swift scripts/make-app-icon.swift` 生成
- 安装包：`scripts/make-dmg.sh` → `build/ImuxMonitor.dmg`（先跑 `./build-app.sh`；`UNIVERSAL=1` 打 Apple 芯片 + Intel 通用版）。推送到 main 时由 `.github/workflows/desktop-macos.yml` 自动打包并更新发布页 `desktop-latest`
- 测试：`swift test`
- 使用说明见仓库 `docs/guide.md` 的「桌面监视器（macOS）」一节；设计见 `docs/superpowers/specs/2026-12-08-desktop-monitor-design.md`。

结构：`Sources/ImuxMonitorCore` 是可测的核心（登记目录、插件接口客户端、基础模式的 Claude/Codex 读取、汇总），
`Sources/ImuxMonitor` 是 SwiftUI 界面（菜单栏、面板、跳转）。插件侧接口在 `src/main/kotlin/com/github/izerui/imux/desktop/`，
协议字段两端同时改，并提升协议号。
