import SwiftUI

/// 菜单栏图标：有等你确认的会话显示铃铛与数量；有干活中的显示「进行中」；都没有显示普通图标。
struct MenuBarLabel: View {
    @Environment(MonitorStore.self) private var store

    var body: some View {
        let summary = store.summary
        if summary.waiting > 0 {
            HStack(spacing: 2) {
                Image(systemName: "bell.badge.fill")
                Text("\(summary.waiting)")
            }
        } else if summary.working > 0 {
            Image(systemName: "circle.dotted.circle")
        } else {
            Image(systemName: "square.stack")
        }
    }
}
