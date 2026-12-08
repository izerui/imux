#if DEBUG
import AppKit
import SwiftUI

/// 仅调试版：设置环境变量 `IMUX_SNAPSHOT=<png 路径>` 启动，等数据刷新几秒后把面板画成图片并退出。
/// 菜单栏面板无法用脚本点开（合成点击需要辅助功能权限），改界面时靠它看效果。
@MainActor
enum DebugSnapshot {
    static func scheduleIfRequested(store: MonitorStore) {
        guard let path = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT"] else { return }
        let dark = ProcessInfo.processInfo.environment["IMUX_SNAPSHOT_DARK"] != nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            let view = PanelView(flattenForSnapshot: true)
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
#endif
