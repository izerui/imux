import SwiftUI

/// imux 桌面监视器：菜单栏常驻，总览所有 IDE 里 imux 会话的状态与进度，点击跳转。
/// 不发系统通知（插件已在等待确认、回合完成时发过），不提供发消息、作答、启动或关闭会话。
@main
struct ImuxMonitorApp: App {
    private let store: MonitorStore

    init() {
        store = MonitorStore()
        store.start()
        #if DEBUG
        DebugSnapshot.scheduleIfRequested(store: store)
        #endif
    }

    var body: some Scene {
        MenuBarExtra {
            PanelView().environment(store)
        } label: {
            MenuBarLabel().environment(store)
        }
        .menuBarExtraStyle(.window)
    }
}
