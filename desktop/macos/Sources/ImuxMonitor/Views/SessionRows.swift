import ImuxMonitorCore
import SwiftUI

func agentDisplayName(_ agent: String) -> String {
    switch agent {
    case "claude": return "Claude Code"
    case "codex": return "Codex"
    case "pi": return "Pi"
    default: return agent
    }
}

/// 行下面那行小字：工程 · CLI（会话跨多个 IDE 时再加 IDE 名）。选了某个工程标签时不再重复工程名。
func sessionCaption(_ ref: SessionRef, showIde: Bool, showProject: Bool = true) -> String {
    var parts: [String] = []
    if showProject { parts.append(ref.project.name) }
    parts.append(agentDisplayName(ref.session.agent))
    if showIde { parts.append(ref.instance.name) }
    return parts.joined(separator: " · ")
}

/// 可点的行。选中（鼠标悬停或键盘上下选到）时整行换成系统选中色、文字反白，右侧出现箭头，
/// 与系统菜单的手感一致；按下时轻轻一缩，告诉你「点到了」。
struct HoverRow<Content: View>: View {
    let help: String
    let highlighted: Bool
    var accent: Color? = nil
    let onHover: (Bool) -> Void
    let action: () -> Void
    @ViewBuilder let content: () -> Content

    var body: some View {
        Button(action: action) {
            HStack(spacing: 0) {
                content()
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(RowInk.secondary(highlighted))
                    .opacity(highlighted ? 1 : 0)
                    .padding(.leading, 6)
            }
            // 有没有橙色竖条，内容都从同一处开始：竖条画在左边距里，各行的进度环上下对齐
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .background {
                // 等你确认的行铺一层淡橙底：不读字也知道这一行要你动手；选中时换成系统选中色
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(highlighted ? Color(nsColor: .selectedContentBackgroundColor) : accent?.opacity(0.1) ?? .clear)
            }
            .contentShape(Rectangle())
            .environment(\.rowHighlighted, highlighted)
            .accessibilityElement(children: .combine)
        }
        .buttonStyle(PressableStyle())
        .onHover(perform: onHover)
        .help(help)
    }
}

private struct PressableStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.98 : 1)
            .animation(.snappy(duration: 0.15), value: configuration.isPressed)
    }
}

/// 标题后的小标记：未读圆点、上一轮被中断或失败。
struct TitleMarks: View {
    let session: MonitoredSession
    @Environment(\.rowHighlighted) private var highlighted

    var body: some View {
        if session.unread {
            Circle().fill(highlighted ? RowInk.selected : .accentColor).frame(width: 6, height: 6).help(Text("session.unread"))
        }
        if session.lastTurn == "failed" {
            Image(systemName: "exclamationmark.triangle.fill").font(.caption2).foregroundStyle(highlighted ? RowInk.selected : .red)
                .help(Text("lastTurn.failed"))
        } else if session.lastTurn == "interrupted" {
            Image(systemName: "pause.circle").font(.caption2).foregroundStyle(RowInk.secondary(highlighted))
                .help(Text("lastTurn.interrupted"))
        }
    }
}

/// 要你注意的会话（等你确认、干活中）：环 + 标题 + 小字 + 进度说明。
/// 读屏念的状态：进度环对读屏是隐藏的，状态和进度要另外念出来。
func stateKey(_ state: SessionState) -> LocalizedStringKey {
    switch state {
    case .waiting: return "state.waiting"
    case .working: return "state.working"
    case .idle: return "state.idle"
    }
}

extension View {
    func sessionAccessibility(_ session: MonitoredSession) -> some View {
        accessibilityValue(session.percent.map { Text(stateKey(session.state)) + Text(verbatim: " \($0)%") }
            ?? Text(stateKey(session.state)))
    }
}

struct SessionRow: View {
    let ref: SessionRef
    let caption: String
    let highlighted: Bool
    let onHover: (Bool) -> Void
    let action: () -> Void

    var body: some View {
        HoverRow(help: ref.project.path ?? ref.project.name, highlighted: highlighted,
                 accent: ref.session.state == .waiting ? .orange : nil, onHover: onHover, action: action) {
            HStack(alignment: .top, spacing: 10) {
                ProgressRing(state: ref.session.state, percent: ref.session.percent)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 5) {
                        Text(ref.session.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                            .foregroundStyle(RowInk.primary(highlighted))
                        TitleMarks(session: ref.session)
                    }
                    Text(caption)
                        .font(.system(size: 11)).foregroundStyle(RowInk.secondary(highlighted)).lineLimit(1)
                    if let message = ref.session.message, !message.isEmpty {
                        Text(message)
                            .font(.system(size: 12))
                            .foregroundStyle(highlighted ? RowInk.selected : .primary.opacity(0.78))
                            .lineLimit(2)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.top, 2)
                            .contentTransition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .sessionAccessibility(ref.session)
    }
}

/// 空闲的会话压成一行，不和要你注意的会话抢视线。
struct CompactSessionRow: View {
    let ref: SessionRef
    let caption: String
    let highlighted: Bool
    let onHover: (Bool) -> Void
    let action: () -> Void

    var body: some View {
        HoverRow(help: ref.session.message ?? ref.project.name, highlighted: highlighted, onHover: onHover, action: action) {
            HStack(spacing: 8) {
                ProgressRing(state: .idle, percent: ref.session.percent, diameter: 16)
                Text(ref.session.title).font(.system(size: 12, weight: .medium)).lineLimit(1)
                    .foregroundStyle(RowInk.primary(highlighted))
                TitleMarks(session: ref.session)
                Text(caption)
                    .font(.system(size: 11)).foregroundStyle(RowInk.tertiary(highlighted)).lineLimit(1)
                Spacer(minLength: 4)
                if let percent = ref.session.percent, percent < 100 {
                    Text("\(percent)%").font(.system(size: 11, design: .rounded).monospacedDigit())
                        .foregroundStyle(RowInk.secondary(highlighted))
                }
            }
        }
        .sessionAccessibility(ref.session)
    }
}
