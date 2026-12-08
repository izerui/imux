import AppKit
import SwiftUI

/// 菜单栏图标：imux 插件自己的图标（圆角对话框、两只眼睛、下方小箭头，同 `META-INF/pluginIcon.svg`），
/// 当成一张会动的小脸：
/// - 平时隔几秒随机眨一下眼（偶尔连眨两下），让人知道它「活着」、数据在更新；
/// - 有会话在干活时眼睛左右来回看，右下角蓝点；有做完还没看的会话时右下角绿点；
/// - 有会话等你确认时右下角橙点、旁边写数量；新出现等待时脑袋晃一下提醒。
/// 系统开了「减少动态效果」时全部静止，只靠圆点和数字。
struct MenuBarLabel: View {
    /// 图标内容宽度变化时回调（等确认的数量出现 / 消失），菜单栏按钮跟着调宽窄。
    var onWidth: (CGFloat) -> Void = { _ in }
    @Environment(MonitorStore.self) private var store
    @State private var face = FaceAnimator()

    var body: some View {
        let summary = store.summary
        // 圆点只报最急的一档：等你确认（橙）> 做完待看（绿）> 干活中（蓝）
        let dot: MenuBarIcon.Dot = summary.waiting > 0 ? .waiting : summary.done > 0 ? .done : summary.working > 0 ? .working : .none
        HStack(spacing: 3) {
            Image(nsImage: MenuBarIcon.image(dot, pose: face.pose))
            if summary.waiting > 0 { Text("\(summary.waiting)").monospacedDigit() }
        }
        .fixedSize()
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { onWidth($0) }
        .onAppear { face.start() }
        .onChange(of: summary.working > 0, initial: true) { _, working in face.working = working }
        .onChange(of: store.waitingBumps) { face.wiggle() }
    }
}

/// 小脸此刻的姿态。数值都已量化，方便按姿态缓存图片。
struct FacePose: Hashable {
    /// 眼睛水平偏移，-1（看左）… 1（看右）。
    var look: Double = 0
    /// 闭眼程度，0 睁开 … 1 闭上。
    var blink: Double = 0
    /// 整张脸的倾斜角度（度），晃脑袋用。
    var tilt: Double = 0

    static let rest = FacePose()
}

/// 驱动小脸的动画。只在有动作（干活中看来看去、眨眼、晃脑袋）时按约 15 帧/秒走，
/// 平时睡到下一次眨眼，空闲时几乎不耗电。
@MainActor
@Observable
final class FaceAnimator {
    private(set) var pose = FacePose.rest
    var working = false { didSet { if working != oldValue { kick() } } }

    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var nextBlink = Date().addingTimeInterval(.random(in: 2...5))
    @ObservationIgnored private var blinkStart: Date?
    @ObservationIgnored private var pendingSecondBlink: Date?
    @ObservationIgnored private var wiggleStart: Date?
    @ObservationIgnored private var lookPhaseOrigin = Date()

    private static let blinkDuration: TimeInterval = 0.2
    private static let wiggleDuration: TimeInterval = 0.7
    private static let lookPeriod: TimeInterval = 2.6

    private var reduceMotion: Bool { NSWorkspace.shared.accessibilityDisplayShouldReduceMotion }

    func start() { kick() }

    func wiggle() {
        guard !reduceMotion else { return }
        wiggleStart = Date()
        kick()
    }

    /// 有新动作时把正在睡的循环叫醒重排。
    private func kick() {
        task?.cancel()
        task = Task { [weak self] in
            while !Task.isCancelled {
                guard let self else { return }
                let delay = self.tick(now: Date())
                try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
            }
        }
    }

    /// 算一帧，返回距下一帧的秒数。
    private func tick(now: Date) -> TimeInterval {
        if reduceMotion {
            pose = .rest
            return 5
        }
        var next = FacePose()

        if working {
            let t = now.timeIntervalSince(lookPhaseOrigin) / Self.lookPeriod * 2 * .pi
            // 在两侧多停一会儿再转过去，像在读两边的东西，而不是匀速摆动
            let raw = sin(t)
            next.look = (raw >= 0 ? 1 : -1) * pow(abs(raw), 0.45)
        }

        if blinkStart == nil, now >= (pendingSecondBlink ?? nextBlink) {
            blinkStart = now
            if pendingSecondBlink != nil {
                pendingSecondBlink = nil
            } else if Double.random(in: 0...1) < 0.18 {
                pendingSecondBlink = now.addingTimeInterval(Self.blinkDuration + 0.12)
            }
            nextBlink = now.addingTimeInterval(.random(in: 3...7))
        }
        if let start = blinkStart {
            let progress = now.timeIntervalSince(start) / Self.blinkDuration
            if progress >= 1 { blinkStart = nil } else { next.blink = 1 - abs(progress * 2 - 1) }
        }

        if let start = wiggleStart {
            let progress = now.timeIntervalSince(start) / Self.wiggleDuration
            if progress >= 1 { wiggleStart = nil } else { next.tilt = 14 * sin(progress * 5 * .pi) * (1 - progress) }
        }

        let quantized = FacePose(look: (next.look * 6).rounded() / 6,
                                 blink: (next.blink * 4).rounded() / 4,
                                 tilt: next.tilt.rounded())
        if quantized != pose { pose = quantized }

        let animating = working || blinkStart != nil || wiggleStart != nil
        if animating { return 1.0 / 15 }
        let wake = (pendingSecondBlink ?? nextBlink).timeIntervalSince(now)
        return min(max(wake, 1.0 / 15), 5)
    }
}

@MainActor
enum MenuBarIcon {
    enum Dot { case none, waiting, done, working }

    private struct Key: Hashable {
        var dot: Dot
        var pose: FacePose
    }

    private static var cache: [Key: NSImage] = [:]

    static func image(_ dot: Dot, pose: FacePose) -> NSImage {
        let key = Key(dot: dot, pose: pose)
        if let cached = cache[key] { return cached }
        if cache.count > 400 { cache.removeAll() }
        let image: NSImage
        if dot == .none {
            // 没有圆点时用模板图，由系统按菜单栏深浅自动着色，与其它菜单栏图标一致
            image = glyphImage(color: .black, dot: nil, pose: pose)
            image.isTemplate = true
        } else {
            // 模板图会被整张染成单色，彩色圆点就没了；这里在绘制时按当前外观取文字色画图标本身
            let color: NSColor = switch dot {
            case .waiting: .systemOrange
            case .done: .systemGreen
            default: .controlAccentColor
            }
            image = glyphImage(color: nil, dot: color, pose: pose)
            image.isTemplate = false
        }
        cache[key] = image
        return image
    }

    /// `color` 为 nil 时在绘制那一刻取 `labelColor`（绘制回调里 `NSAppearance.current` 就是菜单栏的外观）。
    private static func glyphImage(color: NSColor?, dot: NSColor?, pose: FacePose) -> NSImage {
        NSImage(size: NSSize(width: 18, height: 18), flipped: true) { rect in
            let ink = color ?? NSColor.labelColor
            if pose.tilt != 0, let ctx = NSGraphicsContext.current?.cgContext {
                ctx.saveGState()
                ctx.translateBy(x: rect.midX, y: rect.midY)
                ctx.rotate(by: pose.tilt * .pi / 180)
                ctx.translateBy(x: -rect.midX, y: -rect.midY)
                drawImuxGlyph(in: rect, color: ink, pose: pose)
                ctx.restoreGState()
            } else {
                drawImuxGlyph(in: rect, color: ink, pose: pose)
            }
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

/// 任意大小的 imux 图标模板图（空面板里用）。
@MainActor
func imuxGlyphImage(side: CGFloat) -> NSImage {
    let image = NSImage(size: NSSize(width: side, height: side), flipped: true) { rect in
        drawImuxGlyph(in: rect, color: .black)
        return true
    }
    image.isTemplate = true
    return image
}

/// 按 `pluginIcon.svg` 画 imux 图标（原图 40×40，只取图形所在的 4…36 区域放大填满）。要求坐标系上下翻转。
/// `pose` 只动眼睛：左右平移、上下压扁成一条线（眨眼）。
func drawImuxGlyph(in rect: NSRect, color: NSColor, pose: FacePose = .rest) {
    let s = rect.width / 32
    func p(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: rect.minX + (x - 4) * s, y: rect.minY + (y - 4) * s) }
    color.set()
    let bubble = NSBezierPath(roundedRect: NSRect(origin: p(5, 6), size: NSSize(width: 30 * s, height: 20 * s)),
                              xRadius: 5 * s, yRadius: 5 * s)
    bubble.lineWidth = 2.5 * s
    bubble.stroke()
    let shift = CGFloat(pose.look) * 4.4
    for cx in [CGFloat(14), 26] {
        let c = p(cx + shift, 16), r = 2.6 * s
        let h = max(2 * r * (1 - CGFloat(pose.blink) * 0.82), 0.9)
        NSBezierPath(ovalIn: NSRect(x: c.x - r, y: c.y - h / 2, width: 2 * r, height: h)).fill()
    }
    let chevron = NSBezierPath()
    chevron.move(to: p(15.5, 29.5)); chevron.line(to: p(20, 34)); chevron.line(to: p(24.5, 29.5))
    chevron.lineWidth = 2.5 * s
    chevron.lineCapStyle = .round
    chevron.lineJoinStyle = .round
    chevron.stroke()
}
