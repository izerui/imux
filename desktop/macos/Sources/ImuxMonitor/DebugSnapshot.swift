#if DEBUG
import AppKit
import ImuxMonitorCore
import SwiftUI

/// 仅调试版：设置环境变量 `IMUX_SNAPSHOT=<png 路径>` 启动，等数据刷新几秒后把面板画成图片并退出。
/// 菜单栏面板无法用脚本点开（合成点击需要辅助功能权限），改界面时靠它看效果。
@MainActor
enum DebugSnapshot {
    static func scheduleIfRequested(store: MonitorStore) {
        if ProcessInfo.processInfo.environment["IMUX_DEBUG_WINDOW"] != nil { openCyclingWindow(store: store) }
        guard let path = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT"] else { return }
        let dark = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT_DARK"] != nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            let highlight = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT_HIGHLIGHT"].flatMap { Int($0) }
            let samples = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT_SAMPLES"] != nil
            let view = Group {
                if samples { SampleRows() } else { PanelView(flattenForSnapshot: true, snapshotHighlight: highlight) }
            }
                .environment(store)
                .background(dark ? Color(white: 0.16) : Color(white: 0.96))
                .environment(\.colorScheme, dark ? .dark : .light)
            let renderer = ImageRenderer(content: view)
            renderer.scale = 2
            if let image = renderer.nsImage, let tiff = image.tiffRepresentation,
               let png = NSBitmapImageRep(data: tiff)?.representation(using: .png, properties: [:]) {
                try? png.write(to: URL(fileURLWithPath: path))
            }
            exit(0)
        }
    }
}
/// 仅调试版：设置 `IMUX_DEBUG_WINDOW=1` 时把面板放进左上角 (100,100) 的普通窗口，每 1.5 秒自动换一个工程标签，
/// 用来录屏检查切换时的动画（菜单栏面板本身无法用脚本点开）。
@MainActor
private var debugWindow: NSWindow?

@MainActor
private func openCyclingWindow(store: MonitorStore) {
    let window = NSWindow(contentRect: NSRect(x: 100, y: 100, width: 400, height: 600),
                          styleMask: [.borderless], backing: .buffered, defer: false)
    // 与菜单栏面板一样，窗口高度跟着内容变（NSHostingController 的 preferredContentSize）
    let host = NSHostingController(rootView: PanelView().environment(store))
    host.sizingOptions = [.preferredContentSize]
    window.contentViewController = host
    window.level = .floating
    window.backgroundColor = .windowBackgroundColor
    let screen = NSScreen.main!.frame
    window.setFrameTopLeftPoint(NSPoint(x: 100, y: screen.maxY - 100))
    window.orderFrontRegardless()
    debugWindow = window
    var step = 0
    Timer.scheduledTimer(withTimeInterval: 1.5, repeats: true) { _ in
        MainActor.assumeIsolated {
            let ids: [String?] = [nil] + projectTabs(store.instances).map(\.id)
            step += 1
            withAnimation(PanelView.switchAnimation) { store.selectedProject = ids[step % ids.count] }
        }
    }
}

/// 各种状态的示例行（等确认未选中 / 选中、干活中、空闲），真实数据里凑不齐时看样式用。
private struct SampleRows: View {
    var body: some View {
        let ide = IdeInstance(id: 1, name: "IDEA", appPath: nil, mode: .standalone, status: .ok, projects: [])
        let project = MonitoredProject(id: "p", name: "imux", path: nil, sessions: [])
        func ref(_ id: String, _ state: SessionState, _ percent: Int?, _ message: String?,
                 unread: Bool = false, lastTurn: String? = nil) -> SessionRef {
            SessionRef(instance: ide, project: project, session: MonitoredSession(
                id: id, tabId: nil, agent: "claude", title: "示例会话 \(id)", state: state, lastTurn: lastTurn,
                percent: percent, message: message, unread: unread))
        }
        let rows: [(SessionRef, Bool)] = [
            (ref("a", .waiting, nil, "要不要删掉旧的登记文件？"), false),
            (ref("b", .waiting, 40, "选一个方案", unread: true), true),
            (ref("g", .idle, 100, "全部完成，测试通过", unread: true, lastTurn: "normal"), false),
            (ref("h", .idle, nil, nil, unread: true, lastTurn: "failed"), false),
            (ref("i", .idle, 30, nil, unread: true, lastTurn: "interrupted"), false),
            (ref("j", .idle, nil, nil, unread: true, lastTurn: "normal"), true),
            (ref("c", .working, 62, "正在跑测试"), false),
            (ref("d", .working, nil, nil), false),
        ]
        return VStack(alignment: .leading, spacing: 2) {
            ForEach(rows, id: \.0.id) { row in
                SessionRow(ref: row.0, caption: sessionCaption(row.0, showIde: false), highlighted: row.1, onHover: { _ in }) {}
            }
            CompactSessionRow(ref: ref("e", .idle, 100, nil), caption: "imux · Claude Code", highlighted: false, onHover: { _ in }) {}
            CompactSessionRow(ref: ref("f", .idle, 30, nil), caption: "imux · Claude Code", highlighted: true, onHover: { _ in }) {}
        }
        .padding(8)
        .frame(width: 400)
    }
}
#endif
