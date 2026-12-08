import ImuxMonitorCore
import SwiftUI

/// 菜单栏面板。它只有一个任务：瞄一眼就知道谁在等你、谁还在跑、跑到哪了。
/// 所以按「要不要你管」分组（等你确认 → 干活中 → 空闲），而不是按 IDE、工程分。
struct PanelView: View {
    @Environment(MonitorStore.self) private var store
    /// 调试截图时为 true：离屏绘制画不出滚动视图，改为直接平铺。
    var flattenForSnapshot = false

    var body: some View {
        let groups = groupByState(store.instances)
        let showIde = showsIdeName(store.instances)
        VStack(spacing: 0) {
            // 不放总标题：菜单栏图标已经报了数量，分组标题本身也带数字，再写一句就重复了
            if groups.isEmpty {
                EmptyState().padding(.bottom, 8)
            } else {
                if flattenForSnapshot {
                    rows(groups, showIde: showIde)
                } else {
                    ScrollView { rows(groups, showIde: showIde) }
                        .frame(maxHeight: 520)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }

            Footer()
        }
        .frame(width: 400)
        .onAppear { store.setVisible(true) }
        .onDisappear { store.setVisible(false) }
    }

    private func rows(_ groups: StateGroups, showIde: Bool) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            section("state.waiting", tint: .orange, groups.waiting) { ref in
                SessionRow(ref: ref, showIde: showIde) { jump(ref) }
            }
            section("state.working", tint: .accentColor, groups.working) { ref in
                SessionRow(ref: ref, showIde: showIde) { jump(ref) }
            }
            section("state.idle", tint: .secondary, groups.idle) { ref in
                CompactSessionRow(ref: ref, showIde: showIde) { jump(ref) }
            }
        }
        .padding(.horizontal, 8)
        .padding(.top, 12)
        .padding(.bottom, 8)
    }

    @ViewBuilder
    private func section<Row: View>(_ title: LocalizedStringKey, tint: Color, _ refs: [SessionRef],
                                    @ViewBuilder row: @escaping (SessionRef) -> Row) -> some View {
        if !refs.isEmpty {
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Circle().fill(tint).frame(width: 6, height: 6)
                    Text(title).font(.system(size: 11, weight: .semibold)).foregroundStyle(.secondary)
                    Text("\(refs.count)").font(.system(size: 11, weight: .semibold, design: .rounded)).foregroundStyle(.tertiary)
                }
                .padding(.horizontal, 8)
                .padding(.bottom, 2)
                ForEach(refs) { ref in row(ref) }
            }
        }
    }

    private func jump(_ ref: SessionRef) {
        Task { _ = await store.jump(ref.instance, ref.project, ref.session) }
    }
}

private struct EmptyState: View {
    var body: some View {
        VStack(spacing: 6) {
            Image(systemName: "rectangle.stack").font(.system(size: 26)).foregroundStyle(.tertiary)
            Text("panel.empty").font(.system(size: 13, weight: .semibold))
            Text("panel.empty.detail").font(.system(size: 11)).foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, 28)
        .padding(.vertical, 20)
        .frame(maxWidth: .infinity)
    }
}

/// 底部：连不上的 IDE（可重试）、基础模式说明、跳转失败原因、退出。都是次要信息，放在最下面。
private struct Footer: View {
    @Environment(MonitorStore.self) private var store

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Divider().padding(.bottom, 2)
            ForEach(store.instances.filter { $0.status != .ok }) { instance in
                if case .failed(let reason) = instance.status {
                    HStack(spacing: 6) {
                        Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
                        Text("instance.failed \(instance.name) \(reason)").lineLimit(1)
                        Spacer()
                        Button("instance.retry") { store.retry() }.controlSize(.small)
                    }
                    .font(.system(size: 11))
                }
            }
            if let failure = store.lastJumpFailure {
                Label(failure, systemImage: "arrow.uturn.backward.circle")
                    .font(.system(size: 11)).foregroundStyle(.orange)
            }
            HStack(spacing: 6) {
                if store.instances.contains(where: { $0.mode == .standalone }) {
                    Label("footer.basicMode", systemImage: "info.circle")
                        .font(.system(size: 11)).foregroundStyle(.secondary)
                        .help(Text("mode.standalone.help"))
                }
                Spacer()
                Button("panel.quit") { NSApp.terminate(nil) }
                    .buttonStyle(.plain)
                    .font(.system(size: 11))
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
    }
}
