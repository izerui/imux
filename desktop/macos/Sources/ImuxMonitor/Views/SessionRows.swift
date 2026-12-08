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

/// 行下面那行小字：工程 · CLI（会话跨多个 IDE 时再加 IDE 名）。
func sessionCaption(_ ref: SessionRef, showIde: Bool) -> String {
    var parts = [ref.project.name, agentDisplayName(ref.session.agent)]
    if showIde { parts.append(ref.instance.name) }
    return parts.joined(separator: " · ")
}

/// 可点的行：悬停时整行高亮、右侧出现箭头，告诉你「点这里跳过去」。
struct HoverRow<Content: View>: View {
    let help: String
    let action: () -> Void
    @ViewBuilder let content: () -> Content
    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            HStack(spacing: 0) {
                content()
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(.tertiary)
                    .opacity(hovering ? 1 : 0)
                    .padding(.leading, 6)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 6)
            .background(hovering ? Color.primary.opacity(0.07) : .clear, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
        .help(help)
    }
}

/// 标题后的小标记：未读圆点、上一轮被中断或失败。
struct TitleMarks: View {
    let session: MonitoredSession

    var body: some View {
        if session.unread {
            Circle().fill(Color.accentColor).frame(width: 6, height: 6).help(Text("session.unread"))
        }
        if session.lastTurn == "failed" {
            Image(systemName: "exclamationmark.triangle.fill").font(.caption2).foregroundStyle(.red)
                .help(Text("lastTurn.failed"))
        } else if session.lastTurn == "interrupted" {
            Image(systemName: "pause.circle").font(.caption2).foregroundStyle(.secondary)
                .help(Text("lastTurn.interrupted"))
        }
    }
}

/// 要你注意的会话（等你确认、干活中）：环 + 标题 + 小字 + 进度说明。
struct SessionRow: View {
    let ref: SessionRef
    let showIde: Bool
    let action: () -> Void

    var body: some View {
        HoverRow(help: ref.project.path ?? ref.project.name, action: action) {
            HStack(alignment: .top, spacing: 10) {
                ProgressRing(state: ref.session.state, percent: ref.session.percent)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 5) {
                        Text(ref.session.title).font(.system(size: 13, weight: .semibold)).lineLimit(1)
                        TitleMarks(session: ref.session)
                    }
                    Text(sessionCaption(ref, showIde: showIde))
                        .font(.system(size: 11)).foregroundStyle(.secondary).lineLimit(1)
                    if let message = ref.session.message, !message.isEmpty {
                        Text(message)
                            .font(.system(size: 12))
                            .foregroundStyle(.primary.opacity(0.78))
                            .lineLimit(2)
                            .fixedSize(horizontal: false, vertical: true)
                            .padding(.top, 2)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }
}

/// 空闲的会话压成一行，不和要你注意的会话抢视线。
struct CompactSessionRow: View {
    let ref: SessionRef
    let showIde: Bool
    let action: () -> Void

    var body: some View {
        HoverRow(help: ref.session.message ?? ref.project.name, action: action) {
            HStack(spacing: 8) {
                ProgressRing(state: .idle, percent: ref.session.percent, diameter: 16)
                Text(ref.session.title).font(.system(size: 12, weight: .medium)).lineLimit(1)
                TitleMarks(session: ref.session)
                Text(sessionCaption(ref, showIde: showIde))
                    .font(.system(size: 11)).foregroundStyle(.tertiary).lineLimit(1)
                Spacer(minLength: 4)
                if let percent = ref.session.percent, percent < 100 {
                    Text("\(percent)%").font(.system(size: 11, design: .rounded).monospacedDigit()).foregroundStyle(.secondary)
                }
            }
        }
    }
}
