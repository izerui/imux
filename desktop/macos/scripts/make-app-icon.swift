// 生成应用图标 Resources/AppIcon.icns：imux 插件图标（META-INF/pluginIcon.svg）白色画在深色圆角底上。
// 用法（在 desktop/macos 下）：swift scripts/make-app-icon.swift
// 图形与 Sources/ImuxMonitor/Views/MenuBarLabel.swift 的 drawImuxGlyph 相同，改一处要同步另一处。
import AppKit

func drawGlyph(in rect: NSRect, color: NSColor) {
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

func render(_ px: Int) -> Data {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB,
                               bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    let ctx = NSGraphicsContext(bitmapImageRep: rep)!
    NSGraphicsContext.current = ctx
    // 上下翻转，与 SVG 坐标一致
    ctx.cgContext.translateBy(x: 0, y: CGFloat(px)); ctx.cgContext.scaleBy(x: 1, y: -1)
    let u = CGFloat(px) / 1024
    // macOS 图标网格：1024 画布里 824 的圆角方块
    let tile = NSRect(x: 100 * u, y: 100 * u, width: 824 * u, height: 824 * u)
    let shape = NSBezierPath(roundedRect: tile, xRadius: 185 * u, yRadius: 185 * u)
    NSGradient(starting: NSColor(srgbRed: 0.24, green: 0.25, blue: 0.29, alpha: 1),
               ending: NSColor(srgbRed: 0.11, green: 0.12, blue: 0.14, alpha: 1))!.draw(in: shape, angle: 90)
    let side = 540 * u
    drawGlyph(in: NSRect(x: tile.midX - side / 2, y: tile.midY - side / 2 + 10 * u, width: side, height: side), color: .white)
    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

let fm = FileManager.default
let iconset = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("AppIcon.iconset")
try? fm.removeItem(at: iconset)
try fm.createDirectory(at: iconset, withIntermediateDirectories: true)
for base in [16, 32, 128, 256, 512] {
    try render(base).write(to: iconset.appendingPathComponent("icon_\(base)x\(base).png"))
    try render(base * 2).write(to: iconset.appendingPathComponent("icon_\(base)x\(base)@2x.png"))
}
let out = URL(fileURLWithPath: "Resources/AppIcon.icns")
let task = Process()
task.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
task.arguments = ["-c", "icns", iconset.path, "-o", out.path]
try task.run(); task.waitUntilExit()
print(task.terminationStatus == 0 ? "已生成 \(out.path)" : "iconutil 失败")
