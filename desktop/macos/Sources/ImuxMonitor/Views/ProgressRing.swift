import ImuxMonitorCore
import SwiftUI

extension SessionState {
    /// 状态的颜色：等你确认用橙色（要你动手），干活中用系统强调色，空闲退成灰色。
    var tint: Color {
        switch self {
        case .waiting: return .orange
        case .working: return .accentColor
        case .idle: return .secondary
        }
    }
}

extension Attention {
    /// 四档的颜色：等你确认橙色、做完待看绿色、干活中系统强调色、空闲灰色。
    var tint: Color {
        switch self {
        case .waiting: return .orange
        case .done: return .green
        case .working: return .accentColor
        case .idle: return .secondary
        }
    }
}

extension EnvironmentValues {
    /// 这一行正被选中（鼠标悬停或键盘选择）：底色换成系统选中色，行内一律反白，与系统菜单一致。
    @Entry var rowHighlighted = false
}

/// 选中行的反白色与普通色。
enum RowInk {
    static let selected = Color(nsColor: .selectedMenuItemTextColor)
    static func primary(_ on: Bool) -> Color { on ? selected : .primary }
    static func secondary(_ on: Bool) -> Color { on ? selected.opacity(0.85) : .secondary }
    static func tertiary(_ on: Bool) -> Color { on ? selected.opacity(0.7) : Color(nsColor: .tertiaryLabelColor) }
}

/// 面板的主角：一个环同时说清「什么状态」（颜色）和「做到哪了」（圈满多少、中间的数字）。
///
/// 动态：进度变了，弧线平滑地长过去、数字像计数器一样滚动；没报进度但在干活时一小段弧慢慢转；
/// 等你确认时中间的手势图标轻轻呼吸。开了「减少动态效果」时都不动。
struct ProgressRing: View {
    let attention: Attention
    let percent: Int?
    /// 上一轮怎么结束的（normal / interrupted / failed）；只影响「做完待看」的样子。
    var lastTurn: String? = nil
    var diameter: CGFloat = 30
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.rowHighlighted) private var highlighted

    private var lineWidth: CGFloat { diameter >= 26 ? 3 : 2 }
    private var failed: Bool { attention == .done && lastTurn == "failed" }
    private var interrupted: Bool { attention == .done && lastTurn == "interrupted" }
    private var tint: Color {
        if highlighted { return RowInk.selected }
        if failed { return .red }
        if interrupted { return .secondary }
        return attention.tint
    }
    /// 做完待看画满一圈：这一轮已经结束，不再是「做到百分之几」。
    private var fraction: CGFloat {
        attention == .done ? 1 : CGFloat(min(max(percent ?? 0, 0), 100)) / 100
    }

    var body: some View {
        ZStack {
            Circle().stroke(tint.opacity(highlighted ? 0.3 : 0.18), lineWidth: lineWidth)
            if percent != nil || attention == .done {
                Circle()
                    .trim(from: 0, to: fraction)
                    .stroke(tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .animation(reduceMotion ? nil : .spring(response: 0.7, dampingFraction: 0.85), value: fraction)
            } else if attention == .working && !reduceMotion {
                TimelineView(.animation) { context in
                    let angle = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.6) / 1.6 * 360
                    Circle()
                        .trim(from: 0, to: 0.22)
                        .stroke(tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                        .rotationEffect(.degrees(angle - 90))
                }
            }
            center
        }
        .frame(width: diameter, height: diameter)
        .accessibilityHidden(true)
    }

    @ViewBuilder private var center: some View {
        if attention == .done {
            Image(systemName: failed ? "exclamationmark" : interrupted ? "pause.fill" : "checkmark")
                .font(.system(size: diameter * 0.36, weight: .bold))
                .foregroundStyle(tint)
        } else if attention == .waiting {
            Image(systemName: "hand.raised.fill")
                .font(.system(size: diameter * 0.38, weight: .semibold))
                .foregroundStyle(tint)
                .symbolEffect(.pulse, options: .repeating, isActive: !reduceMotion)
        } else if let percent, percent >= 100, attention == .idle {
            // 只有空闲的才打勾：干活中的 100% 多半是上一轮留下的，打勾会被误读成「已完成」
            Image(systemName: "checkmark")
                .font(.system(size: diameter * 0.36, weight: .bold))
                .foregroundStyle(tint)
        } else if let percent, diameter >= 26 {
            Text("\(percent)")
                .font(.system(size: diameter * (percent >= 100 ? 0.25 : 0.34), weight: .semibold, design: .rounded).monospacedDigit())
                .foregroundStyle(attention == .idle ? RowInk.secondary(highlighted) : RowInk.primary(highlighted))
                .contentTransition(.numericText(value: Double(percent)))
                .animation(reduceMotion ? nil : .snappy, value: percent)
        }
    }
}
