// swift-tools-version:5.9
import PackageDescription

// imux 桌面监视器：macOS 菜单栏应用。设计见 docs/superpowers/specs/2026-12-08-desktop-monitor-design.md
let package = Package(
    name: "ImuxMonitor",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "ImuxMonitorCore"),
        .executableTarget(name: "ImuxMonitor", dependencies: ["ImuxMonitorCore"]),
        .testTarget(name: "ImuxMonitorCoreTests", dependencies: ["ImuxMonitorCore"]),
    ]
)
