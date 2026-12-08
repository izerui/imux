import AppKit
import ImuxMonitorCore
import SwiftUI

/// imux 桌面监视器：菜单栏常驻，总览所有 IDE 里 imux 会话的状态与进度，点击跳转。
/// 不发系统通知（插件已在等待确认、回合完成时发过），不提供发消息、作答、启动或关闭会话。
///
/// 菜单栏图标与面板由 `StatusBarController` 自己管（面板要居中对准图标，`MenuBarExtra` 做不到）。
/// 这里只需要一个占位场景：应用没有菜单栏菜单（LSUIElement），设置窗口打不开，也就不会出现。
@main
struct ImuxMonitorApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    var body: some Scene {
        Settings { EmptyView() }
            // 面板有键盘焦点时 ⌘, 会经过主菜单打开这个空白设置窗口：把菜单项拿掉
            .commands { CommandGroup(replacing: .appSettings) {} }
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private let store = MonitorStore()
    private var statusBar: StatusBarController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        store.start()
        statusBar = StatusBarController(store: store)
        #if DEBUG
        DebugSnapshot.scheduleIfRequested(store: store)
        if ProcessInfo.processInfo.environment["IMUX_DEBUG_OPEN_PANEL"] != nil {
            DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak self] in
                guard let self else { return }
                self.statusBar?.debugOpen()
                // 每 1.5 秒换一个工程标签，检查面板变高变矮时是否始终顶边贴菜单栏、左右居中
                var step = 0
                Timer.scheduledTimer(withTimeInterval: 1.5, repeats: true) { _ in
                    MainActor.assumeIsolated {
                        let ids: [String?] = [nil] + projectTabs(self.store.instances).map(\.id)
                        step += 1
                        withAnimation(PanelView.switchAnimation) { self.store.selectedProject = ids[step % ids.count] }
                    }
                }
            }
        }
        #endif
    }
}
