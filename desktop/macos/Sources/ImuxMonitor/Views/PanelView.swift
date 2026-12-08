import ImuxMonitorCore
import SwiftUI

/// 菜单栏面板。它只有一个任务：瞄一眼就知道谁在等你、谁还在跑、跑到哪了。
/// 所以按「要不要你管」分组（等你确认 → 干活中 → 空闲），而不是按 IDE、工程分；
/// 工程多了可以点顶部的工程标签只看一个。
///
/// 键盘：↑↓ 选会话，回车跳过去，←→ 换工程标签，⌘R 刷新，⌘Q 退出。
struct PanelView: View {
    @Environment(MonitorStore.self) private var store
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.closePanel) private var closePanel
    /// 调试截图时为 true：离屏绘制画不出滚动视图，改为直接平铺。
    var flattenForSnapshot = false
    /// 调试截图时预先选中第几行（看选中反白的效果）。
    var snapshotHighlight: Int? = nil

    private static let maxListHeight: CGFloat = 520
    private static let topAnchor = "__top"
    private static let allPage = "__all"

    @State private var selection: String?
    /// 键盘选到的行（鼠标悬停不算），列表只为它滚动。
    @State private var keyboardTarget: String?
    /// 翻页方向：切到右边的标签为 1（新页从右边进来），切到左边为 -1。
    @State private var pageDirection: CGFloat = 1
    /// 列表内容的实际高度（不含滚动区域的裁切）。
    @State private var listHeight: CGFloat = 0
    @FocusState private var focused: Bool

    var body: some View {
        @Bindable var store = store
        let tabs = projectTabs(store.instances)
        let groups = groupByState(store.instances, project: store.selectedProject)
        let showIde = showsIdeName(store.instances)
        let ordered = groups.ordered.map(\.id)
        // 只随数据变化而变（不随工程标签变）：会话换组的滑动动画只在数据真的变了时播放
        let dataOrder = groupByState(store.instances).ordered.map(\.id)
        VStack(spacing: 0) {
            if tabs.count > 1 {
                ProjectTabBar(tabs: tabs, all: allTab(store.instances), selected: store.selectedProject,
                              select: selectProject, flatten: flattenForSnapshot)
                Divider().padding(.horizontal, 16)
            }
            if groups.isEmpty {
                EmptyState().padding(.bottom, 8)
            } else if flattenForSnapshot {
                rows(groups, showIde: showIde)
            } else {
                // 先量出列表的实际高度：放得下就关掉滚动和滚动条，只有超过最大高度才能滚。
                // 系统设成「始终显示滚动条」时，内容在动画里短暂变高会让滚动条闪一下，这样就不会了。
                let fits = listHeight <= Self.maxListHeight
                ScrollViewReader { proxy in
                    ScrollView {
                        // 每个工程标签是一「页」：切换时旧页往一侧淡出、新页从另一侧淡入（方向跟着标签走）。
                        // 不逐行挪动——留下的行会从新淡入的行上穿过、小字新旧渐变，叠出重影。
                        ZStack(alignment: .top) {
                            VStack(spacing: 0) {
                                Color.clear.frame(height: 0).id(Self.topAnchor)
                                rows(groups, showIde: showIde)
                            }
                            .id(store.selectedProject ?? Self.allPage)
                            .transition(.page(direction: pageDirection))
                        }
                        // 高度不做渐变（窗口每帧改尺寸会跟不上内容、整块上下抖）：旧页一淡完（动画前 10%）就换成新页的高度
                        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { listHeight = $0 }
                    }
                    .scrollIndicators(fits ? .never : .automatic)
                    .scrollDisabled(fits)
                    .frame(height: min(max(listHeight, 1), Self.maxListHeight))
                    // 只跟着键盘选择滚动。鼠标悬停也会改选中项，若也滚动：停在底部半截可见的那行，
                    // 滚动后鼠标底下换成下一行，又触发悬停和滚动，列表会自己一路滚到底
                    .onChange(of: keyboardTarget) { _, id in
                        if let id, !fits { withAnimation(.snappy) { proxy.scrollTo(id) } }
                    }
                    // 换了工程标签就回到最上面，不停在上一个工程滚到的位置
                    .onChange(of: store.selectedProject) { proxy.scrollTo(Self.topAnchor, anchor: .top) }
                }
            }
            Footer()
        }
        .frame(width: 400)
        // 会话换组（数据变化）时逐行动画；切换工程标签的翻页动画在 selectProject 里
        .animation(reduceMotion ? nil : .spring(response: 0.45, dampingFraction: 0.86), value: dataOrder)
        .focusable()
        .focusEffectDisabled()
        .focused($focused)
        .onKeyPress(.downArrow) { selectByKeyboard(moveSelection(selection, in: ordered, by: 1)); return .handled }
        .onKeyPress(.upArrow) { selectByKeyboard(moveSelection(selection, in: ordered, by: -1)); return .handled }
        .onKeyPress(.return) {
            guard let id = selection, let ref = groups.ordered.first(where: { $0.id == id }) else { return .ignored }
            jump(ref)
            return .handled
        }
        .onKeyPress(.escape) { closePanel(); return .handled }
        .onKeyPress(.leftArrow) { selectProject(stepTab(tabs, by: -1)); return .handled }
        .onKeyPress(.rightArrow) { selectProject(stepTab(tabs, by: 1)); return .handled }
        .onAppear {
            store.setVisible(true)
            focused = true
        }
        .onDisappear {
            store.setVisible(false)
            selection = nil
        }
    }

    private func selectByKeyboard(_ id: String?) {
        selection = id
        keyboardTarget = id
    }

    /// 切换工程标签：留下的会话平滑挪到新位置，离开的先淡出、新进来的后淡入；蓝色选中底色滑到新标签。
    /// 面板放得下时已关掉滚动，动画里内容短暂变高也不会闪出滚动条。
    private func selectProject(_ id: String?) {
        guard id != store.selectedProject else { return }
        let ids: [String?] = [nil] + projectTabs(store.instances).map(\.id)
        let from = ids.firstIndex(of: store.selectedProject) ?? 0
        let to = ids.firstIndex(of: id) ?? 0
        // 先把方向定下来、渲染一次，旧页被移除时才会按新方向退场
        pageDirection = to >= from ? 1 : -1
        DispatchQueue.main.async {
            withAnimation(reduceMotion ? nil : Self.switchAnimation) { store.selectedProject = id }
        }
    }

    static let switchAnimation = Animation.spring(response: 0.4, dampingFraction: 0.86)

    /// ←→ 在「全部」和各工程标签之间走，到头停住。
    private func stepTab(_ tabs: [ProjectTab], by delta: Int) -> String? {
        let ids: [String?] = [nil] + tabs.map(\.id)
        let index = ids.firstIndex(of: store.selectedProject) ?? 0
        return ids[min(max(index + delta, 0), ids.count - 1)]
    }

    private func rows(_ groups: StateGroups, showIde: Bool) -> some View {
        let showProject = store.selectedProject == nil
        let snapshotId = snapshotHighlight.flatMap { groups.ordered.indices.contains($0) ? groups.ordered[$0].id : nil }
        func isOn(_ ref: SessionRef) -> Bool { selection == ref.id || snapshotId == ref.id }
        return VStack(alignment: .leading, spacing: 12) {
            section("state.waiting", tint: .orange, groups.waiting) { ref in
                SessionRow(ref: ref, caption: sessionCaption(ref, showIde: showIde, showProject: showProject),
                           highlighted: isOn(ref), onHover: { hover(ref, $0) }) { jump(ref) }
            }
            section("state.done", tint: .green, groups.done) { ref in
                SessionRow(ref: ref, caption: sessionCaption(ref, showIde: showIde, showProject: showProject),
                           highlighted: isOn(ref), onHover: { hover(ref, $0) }) { jump(ref) }
            }
            section("state.working", tint: .accentColor, groups.working) { ref in
                SessionRow(ref: ref, caption: sessionCaption(ref, showIde: showIde, showProject: showProject),
                           highlighted: isOn(ref), onHover: { hover(ref, $0) }) { jump(ref) }
            }
            section("state.idle", tint: .secondary, groups.idle) { ref in
                CompactSessionRow(ref: ref, caption: sessionCaption(ref, showIde: showIde, showProject: showProject),
                                  highlighted: isOn(ref), onHover: { hover(ref, $0) }) { jump(ref) }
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
                    Text("\(refs.count)").font(.system(size: 11, weight: .semibold, design: .rounded).monospacedDigit())
                        .foregroundStyle(.tertiary)
                        .contentTransition(.numericText(value: Double(refs.count)))
                }
                .padding(.horizontal, 8)
                .padding(.bottom, 2)
                ForEach(refs) { ref in
                    row(ref)
                        .id(ref.id)
                        // 会话换组（如空闲 → 干活中）时旧行先快速淡出、新行稍后淡入，其余行平滑让位。
                        // 不让旧行滑到新位置：单行和三行的样子不同，滑的途中两行会叠在一起、文字重影。
                        .transition(.staggeredFade)
                }
            }
            .transition(.opacity)
        }
    }

    private func hover(_ ref: SessionRef, _ inside: Bool) {
        if inside { selection = ref.id } else if selection == ref.id { selection = nil }
    }

    /// 跳转后收起面板：IDE 被拉到前台时面板本来也会因失去焦点收起，这里再明确收一次。
    /// 失败原因留在底部，下次打开面板时还看得到（一分钟后自动清掉）。
    private func jump(_ ref: SessionRef) {
        Task {
            _ = await store.jump(ref.instance, ref.project, ref.session)
            closePanel()
        }
    }
}

/// 顶部的工程标签：「全部」加每个有会话的工程。每个标签下一根迷你进度条——颜色是工程里最急的状态，
/// 长短是平均进度，不点开也能看出哪个工程在跑、跑到哪了。选中的标签填成系统强调色。
private struct ProjectTabBar: View {
    let tabs: [ProjectTab]
    let all: ProjectTab
    let selected: String?
    let select: (String?) -> Void
    var flatten = false
    /// 蓝色选中底色只有一块，在标签之间滑动，而不是这个灭、那个亮。
    @Namespace private var selection

    var body: some View {
        if flatten {
            chips.fixedSize().frame(maxWidth: .infinity, alignment: .leading).clipped()
        } else {
            ScrollViewReader { proxy in
                ScrollView(.horizontal, showsIndicators: false) { chips }
                    .onChange(of: selected) { _, id in withAnimation(.snappy) { proxy.scrollTo(id ?? "__all", anchor: .center) } }
            }
        }
    }

    private var chips: some View {
                HStack(spacing: 4) {
                    TabChip(title: Text("panel.all"), count: all.count, attention: all.attention, percent: all.percent,
                            isSelected: selected == nil, selection: selection) { select(nil) }
                        .id("__all")
                    ForEach(tabs) { tab in
                        TabChip(title: Text(tab.name), count: tab.count, attention: tab.attention, percent: tab.percent,
                                isSelected: selected == tab.id, selection: selection) { select(tab.id) }
                            .id(tab.id)
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 8)
    }
}

private struct TabChip: View {
    let title: Text
    let count: Int
    let attention: Attention
    let percent: Int?
    let isSelected: Bool
    let selection: Namespace.ID
    let action: () -> Void
    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            VStack(spacing: 4) {
                HStack(spacing: 4) {
                    title.font(.system(size: 12, weight: isSelected ? .semibold : .medium)).lineLimit(1)
                    Text("\(count)").font(.system(size: 10, weight: .semibold, design: .rounded).monospacedDigit())
                        .opacity(0.6)
                }
                .foregroundStyle(isSelected ? RowInk.selected : .primary)
                MiniBar(attention: attention, percent: percent, onAccent: isSelected)
            }
            .padding(.horizontal, 8)
            .padding(.top, 5)
            .padding(.bottom, 6)
            .background {
                if isSelected {
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .fill(Color.accentColor)
                        .matchedGeometryEffect(id: "selected", in: selection)
                } else if hovering {
                    RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Color.primary.opacity(0.07))
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
    }
}

/// 标签下的迷你进度条。
private struct MiniBar: View {
    let attention: Attention
    let percent: Int?
    let onAccent: Bool

    var body: some View {
        let tint: Color = onAccent ? RowInk.selected : attention.tint
        // 没报进度：等确认 / 做完待看 / 干活中画满一条（表示有动静），空闲只留底线
        let fill: CGFloat = percent.map { CGFloat($0) / 100 } ?? (attention == .idle ? 0 : 1)
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(tint.opacity(0.22))
                Capsule().fill(tint).frame(width: max(geo.size.width * fill, fill > 0 ? 3 : 0))
                    .animation(.spring(response: 0.6, dampingFraction: 0.85), value: fill)
            }
        }
        .frame(height: 3)
        .frame(minWidth: 28)
    }
}

private struct EmptyState: View {
    var body: some View {
        VStack(spacing: 6) {
            Image(nsImage: imuxGlyphImage(side: 34)).renderingMode(.template).foregroundStyle(.tertiary)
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

/// 底部：连不上的 IDE（可重试）、跳转失败原因；最下一行是更新时间、基础模式说明、刷新与退出。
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
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
            HStack(spacing: 10) {
                UpdatedLabel(date: store.lastUpdated)
                if store.instances.contains(where: { $0.mode == .standalone }) {
                    Label("footer.basicMode", systemImage: "info.circle")
                        .font(.system(size: 11)).foregroundStyle(.secondary)
                        .labelStyle(.titleAndIcon)
                        .lineLimit(1)
                        .help(Text("mode.standalone.help"))
                }
                Spacer(minLength: 4)
                FooterButton(systemImage: "arrow.clockwise", help: Text("panel.refresh"), spinning: store.manualRefreshing) {
                    store.manualRefresh()
                }
                .keyboardShortcut("r")
                FooterButton(systemImage: "power", help: Text("panel.quit")) { NSApp.terminate(nil) }
                    .keyboardShortcut("q")
            }
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 10)
        .animation(.snappy, value: store.lastJumpFailure)
    }
}

/// 「刚刚更新 / N 秒前更新」：每秒走一次，让人知道数据是活的；久不更新时一眼看得出来。
private struct UpdatedLabel: View {
    let date: Date?

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { context in
            Group {
                if let date {
                    let seconds = max(0, Int(context.date.timeIntervalSince(date)))
                    if seconds < 3 {
                        Text("footer.updatedNow")
                    } else if seconds < 60 {
                        Text("footer.updatedSeconds \(seconds)")
                    } else {
                        Text("footer.updatedMinutes \(seconds / 60)")
                    }
                } else {
                    Text("footer.loading")
                }
            }
            .font(.system(size: 11).monospacedDigit())
            .foregroundStyle(.tertiary)
            .lineLimit(1)
        }
    }
}

/// 底栏的小图标按钮：悬停出现浅底，刷新时图标转圈。
private struct FooterButton: View {
    let systemImage: String
    let help: Text
    var spinning = false
    let action: () -> Void
    @State private var hovering = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Button(action: action) {
            TimelineView(.animation(paused: !spinning || reduceMotion)) { context in
                let angle = spinning && !reduceMotion
                    ? context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 0.8) / 0.8 * 360 : 0
                Image(systemName: systemImage)
                    .font(.system(size: 11, weight: .semibold))
                    .rotationEffect(.degrees(angle))
            }
            .foregroundStyle(hovering ? .primary : .secondary)
            .frame(width: 22, height: 22)
            .background(Circle().fill(hovering ? Color.primary.opacity(0.08) : .clear))
            .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
        .help(help)
    }
}

/// 换组用的淡入淡出：旧行在动画的前 40% 就淡完，新行在后 60% 才淡入，两者不会同时出现、叠出重影。
/// 进度跟着外层动画走，不自带时长——切换工程标签时外层没有动画，列表就直接换好，不会留出空白。
private struct FadeStep: ViewModifier, Animatable {
    var progress: Double
    let threshold: Double
    var animatableData: Double {
        get { progress }
        set { progress = newValue }
    }

    func body(content: Content) -> some View {
        content.opacity(max(0, (progress - threshold) / (1 - threshold)))
    }
}

extension AnyTransition {
    static var staggeredFade: AnyTransition {
        .asymmetric(
            insertion: .modifier(active: FadeStep(progress: 0, threshold: 0.4), identity: FadeStep(progress: 1, threshold: 0.4)),
            removal: .modifier(active: FadeStep(progress: 0, threshold: 0.6), identity: FadeStep(progress: 1, threshold: 0.6)))
    }
}

/// 切换工程标签的翻页：旧页在动画最开头一瞬间就淡掉（面板高度是一次变到位的，旧页若还清晰会被生硬切掉半截），
/// 新页在后段从另一侧淡入归位。
private struct PageStep: ViewModifier, Animatable {
    var progress: Double
    let threshold: Double
    let shift: CGFloat
    /// 退场的旧页淡完后不再占高度。否则正在退场的旧页仍参与布局，从行多的工程切到行少的工程时，
    /// 面板底部会空着一大块、等动画结束才猛地缩回去。进场的新页不能这样（开头透明时塌成 0 会让面板瞬间变扁）。
    var collapsesWhenHidden = false
    var animatableData: Double {
        get { progress }
        set { progress = newValue }
    }

    func body(content: Content) -> some View {
        let opacity = max(0, (progress - threshold) / (1 - threshold))
        content
            .opacity(opacity)
            .offset(x: shift * CGFloat(1 - progress))
            .frame(height: collapsesWhenHidden && opacity == 0 ? 0 : nil, alignment: .top)
    }
}

extension AnyTransition {
    static func page(direction: CGFloat) -> AnyTransition {
        .asymmetric(
            insertion: .modifier(active: PageStep(progress: 0, threshold: 0.15, shift: 16 * direction),
                                 identity: PageStep(progress: 1, threshold: 0.15, shift: 16 * direction)),
            removal: .modifier(active: PageStep(progress: 0, threshold: 0.9, shift: -16 * direction, collapsesWhenHidden: true),
                               identity: PageStep(progress: 1, threshold: 0.9, shift: -16 * direction, collapsesWhenHidden: true)))
    }
}
