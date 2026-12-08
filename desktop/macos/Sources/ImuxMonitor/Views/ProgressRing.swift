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

/// 面板的主角：一个环同时说清「什么状态」（颜色）和「做到哪了」（圈满多少、中间的数字）。
/// 扫一眼颜色和圈的长短就够，不必读字。
struct ProgressRing: View {
    let state: SessionState
    let percent: Int?
    var diameter: CGFloat = 30
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var lineWidth: CGFloat { diameter >= 26 ? 3 : 2 }

    var body: some View {
        ZStack {
            Circle().stroke(state.tint.opacity(0.18), lineWidth: lineWidth)
            if let percent {
                Circle()
                    .trim(from: 0, to: CGFloat(min(max(percent, 0), 100)) / 100)
                    .stroke(state.tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                    .rotationEffect(.degrees(-90))
            } else if state == .working && !reduceMotion {
                // 没上报进度但在干活：一小段弧慢慢转，表示「在动」
                TimelineView(.animation) { context in
                    let angle = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.6) / 1.6 * 360
                    Circle()
                        .trim(from: 0, to: 0.22)
                        .stroke(state.tint, style: StrokeStyle(lineWidth: lineWidth, lineCap: .round))
                        .rotationEffect(.degrees(angle - 90))
                }
            }
            center
        }
        .frame(width: diameter, height: diameter)
        .accessibilityHidden(true)
    }

    @ViewBuilder private var center: some View {
        if state == .waiting {
            Image(systemName: "hand.raised.fill")
                .font(.system(size: diameter * 0.38, weight: .semibold))
                .foregroundStyle(state.tint)
        } else if let percent, percent >= 100, state == .idle {
            // 只有空闲的才打勾：干活中的 100% 多半是上一轮留下的，打勾会被误读成「已完成」
            Image(systemName: "checkmark")
                .font(.system(size: diameter * 0.36, weight: .bold))
                .foregroundStyle(state.tint)
        } else if let percent, diameter >= 26 {
            Text("\(percent)")
                .font(.system(size: diameter * (percent >= 100 ? 0.27 : 0.34), weight: .semibold, design: .rounded).monospacedDigit())
                .foregroundStyle(state == .idle ? .secondary : .primary)
        }
    }
}
