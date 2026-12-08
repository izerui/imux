import AppKit
import SwiftUI

/// 菜单栏图标：imux 插件自己的图标（圆角对话框、两只眼睛、下方小箭头，同 `META-INF/pluginIcon.svg`），
/// 右下角一个小圆点报状态——橙色有会话等你确认（旁边再写数量），蓝色有会话在干活，全部空闲不加圆点。
struct MenuBarLabel: View {
    @Environment(MonitorStore.self) private var store

    var body: some View {
        let summary = store.summary
        let dot: MenuBarIcon.Dot = summary.waiting > 0 ? .waiting : summary.working > 0 ? .working : .none
        HStack(spacing: 3) {
            Image(nsImage: MenuBarIcon.image(dot))
            if summary.waiting > 0 { Text("\(summary.waiting)") }
        }
    }
}

@MainActor
enum MenuBarIcon {
    enum Dot { case none, waiting, working }

    private static var cache: [Dot: NSImage] = [:]

    static func image(_ dot: Dot) -> NSImage {
        if let cached = cache[dot] { return cached }
        let image: NSImage
        if dot == .none {
            // 没有圆点时用模板图，由系统按菜单栏深浅自动着色，与其它菜单栏图标一致
            image = glyphImage(color: .black, dot: nil)
            image.isTemplate = true
        } else {
            // 模板图会被整张染成单色，彩色圆点就没了；这里在绘制时按当前外观取文字色画图标本身
            image = glyphImage(color: nil, dot: dot == .waiting ? .systemOrange : .controlAccentColor)
            image.isTemplate = false
        }
        cache[dot] = image
        return image
    }

    /// `color` 为 nil 时在绘制那一刻取 `labelColor`（绘制回调里 `NSAppearance.current` 就是菜单栏的外观）。
    private static func glyphImage(color: NSColor?, dot: NSColor?) -> NSImage {
        NSImage(size: NSSize(width: 18, height: 18), flipped: true) { rect in
            let ink = color ?? NSColor.labelColor
            drawImuxGlyph(in: rect, color: ink)
            if let dot {
                let d: CGFloat = 6
                let spot = NSRect(x: rect.maxX - d, y: rect.maxY - d, width: d, height: d)
                // 先挖掉圆点下方的线条，圆点与图标之间留一圈空隙，不糊在一起
                NSGraphicsContext.current?.compositingOperation = .clear
                NSBezierPath(ovalIn: spot.insetBy(dx: -1.2, dy: -1.2)).fill()
                NSGraphicsContext.current?.compositingOperation = .sourceOver
                dot.setFill()
                NSBezierPath(ovalIn: spot).fill()
            }
            return true
        }
    }
}

/// 按 `pluginIcon.svg` 画 imux 图标（原图 40×40，只取图形所在的 4…36 区域放大填满）。要求坐标系上下翻转。
func drawImuxGlyph(in rect: NSRect, color: NSColor) {
    let s = rect.width / 32
    func p(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: rect.minX + (x - 4) * s, y: rect.minY + (y - 4) * s) }
    color.set()
    let bubble = NSBezierPath(roundedRect: NSRect(origin: p(5, 6), size: NSSize(width: 30 * s, height: 20 * s)),
                              xRadius: 5 * s, yRadius: 5 * s)
    bubble.lineWidth = 2.5 * s
    bubble.stroke()
    for cx in [CGFloat(14), 26] {
        let c = p(cx, 16), r = 2.6 * s
        NSBezierPath(ovalIn: NSRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r)).fill()
    }
    let chevron = NSBezierPath()
    chevron.move(to: p(15.5, 29.5)); chevron.line(to: p(20, 34)); chevron.line(to: p(24.5, 29.5))
    chevron.lineWidth = 2.5 * s
    chevron.lineCapStyle = .round
    chevron.lineJoinStyle = .round
    chevron.stroke()
}
