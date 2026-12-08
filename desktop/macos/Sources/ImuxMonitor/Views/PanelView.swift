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
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    /// 一行放不下时内容向左移出去的距离（见 `TabStripScroll`）。
    ///
    /// 不用横向 ScrollView：它在普通鼠标上只认 Shift + 滚轮，竖着滚不动；macOS 14 上又没有按点数设置滚动位置的接口，
    /// 做不了 ‹ › 翻一屏。所以自己管偏移：内容整行排开、按偏移平移、裁掉两边。
    @State private var offset: CGFloat = 0
    @State private var contentWidth: CGFloat = 0
    @State private var viewWidth: CGFloat = 0
    /// 各标签的宽度。选中被挡住的标签（键盘 ←→）时，按排列顺序把宽度累加出它在整行里的位置，再挪到露出来。
    /// 只量宽度不量位置：量位置会把滚动偏移也算进去，滚到一半时量出来的数是错的。
    @State private var chipWidths: [String: CGFloat] = [:]
    /// 面板刚打开、选中的工程排在后面时，要先露出它一次（不播动画）。
    @State private var didInitialReveal = false
    @State private var hovering = false
    @State private var wheelMonitor: Any?

    private static let allId = "__all"
    /// 两头渐隐 + 箭头占的宽度；露出选中标签时在那一侧多留这么宽。
    private static let edge: CGFloat = 28

    private var strip: TabStripScroll { TabStripScroll(contentWidth: contentWidth, viewWidth: viewWidth) }

    var body: some View {
        if flatten {
            chips.fixedSize().frame(maxWidth: .infinity, alignment: .leading).clipped()
        } else {
            let canLeft = strip.canScrollLeft(offset)
            let canRight = strip.canScrollRight(offset)
            chips
                .fixedSize()
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { contentWidth = $0; clampOffset() }
                .offset(x: -offset)
                // 必须写 minWidth: 0：只写 maxWidth 时外框不会比里面整行标签窄，会被撑宽、在面板里居中，左边被切掉
                .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
                .clipped()
                .onGeometryChange(for: CGFloat.self) { $0.size.width } action: {
                    viewWidth = $0
                    clampOffset()
                    initialRevealIfReady()
                }
                .mask { EdgeFade(left: canLeft, right: canRight, width: Self.edge) }
                .overlay(alignment: .leading) {
                    if canLeft { StripArrow(systemName: "chevron.left") { page(forward: false) } }
                }
                .overlay(alignment: .trailing) {
                    if canRight { StripArrow(systemName: "chevron.right") { page(forward: true) } }
                }
                .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: canLeft)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.15), value: canRight)
                .onHover { hovering = $0 }
                .onChange(of: selected) { _, id in reveal(id, animated: true) }
                .onAppear(perform: installWheelMonitor)
                .onDisappear(perform: removeWheelMonitor)
        }
    }

    private var chips: some View {
                HStack(spacing: 4) {
                    TabChip(title: Text("panel.all"), count: all.count, attention: all.attention, percent: all.percent,
                            isSelected: selected == nil, selection: selection) { select(nil) }
                        .id(Self.allId)
                        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { chipWidth(Self.allId, $0) }
                    ForEach(tabs) { tab in
                        TabChip(title: Text(tab.name), count: tab.count, attention: tab.attention, percent: tab.percent,
                                isSelected: selected == tab.id, selection: selection) { select(tab.id) }
                            .id(tab.id)
                            .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { chipWidth(tab.id, $0) }
                    }
                }
                .padding(.horizontal, Self.leading)
                .padding(.vertical, 8)
    }

    private static let leading: CGFloat = 8
    private static let spacing: CGFloat = 4
    private var chipIds: [String] { [Self.allId] + tabs.map(\.id) }

    private func chipWidth(_ id: String, _ width: CGFloat) {
        chipWidths[id] = width
        initialRevealIfReady()
    }

    private func initialRevealIfReady() {
        guard !didInitialReveal, viewWidth > 0, chipIds.allSatisfy({ chipWidths[$0] != nil }) else { return }
        didInitialReveal = true
        reveal(selected, animated: false)
    }

    private func clampOffset() {
        let clamped = CGFloat(strip.clamp(Double(offset)))
        if clamped != offset { offset = clamped }
    }

    private func move(to target: Double, animated: Bool) {
        let value = CGFloat(target)
        guard value != offset else { return }
        if animated, !reduceMotion {
            withAnimation(.spring(response: 0.35, dampingFraction: 0.9)) { offset = value }
        } else {
            offset = value
        }
    }

    private func page(forward: Bool) {
        move(to: strip.page(Double(offset), forward: forward), animated: true)
    }

    /// 选中的标签被挡住时挪到刚好露出来；本来就看得见就不动。
    private func reveal(_ id: String?, animated: Bool) {
        let widths = chipIds.map { chipWidths[$0].map(Double.init) }
        guard let index = chipIds.firstIndex(of: id ?? Self.allId),
              let span = TabStripScroll.span(of: index, widths: widths, leading: Double(Self.leading), spacing: Double(Self.spacing))
        else { return }
        move(to: strip.reveal(Double(offset), minX: span.minX, maxX: span.maxX, margin: Double(Self.edge)), animated: animated)
    }

    /// 鼠标停在标签条上时，滚轮和触控板都用来左右滚它。
    ///
    /// SwiftUI 在 macOS 14 上没有接收滚轮事件的修饰符，只能用 AppKit 的本地事件监听；
    /// 面板出现时装、消失时拆，不留在后台。只在指针悬停且一行放不下时吃掉事件，其余照常交给下面的会话列表。
    private func installWheelMonitor() {
        guard wheelMonitor == nil else { return }
        wheelMonitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { event in
            // 本地监听在主线程回调；NSEvent 不是 Sendable，先取出数值再进主线程隔离区
            let dx = Double(event.scrollingDeltaX), dy = Double(event.scrollingDeltaY)
            let precise = event.hasPreciseScrollingDeltas
            let handled = MainActor.assumeIsolated { () -> Bool in
                guard hovering, strip.overflows else { return false }
                // 触控板每帧一个小增量，直接跟手；普通滚轮一格一跳，补一小段缓动显得平滑
                move(to: strip.scrolled(Double(offset), deltaX: dx, deltaY: dy, precise: precise), animated: !precise)
                return true
            }
            return handled ? nil : event
        }
    }

    private func removeWheelMonitor() {
        if let wheelMonitor { NSEvent.removeMonitor(wheelMonitor) }
        wheelMonitor = nil
        hovering = false
    }
}

/// 有被挡住的标签的一侧渐隐成透明，一眼看出「那边还有」。
private struct EdgeFade: View {
    let left: Bool
    let right: Bool
    let width: CGFloat

    var body: some View {
        HStack(spacing: 0) {
            LinearGradient(colors: [left ? .clear : .black, .black], startPoint: .leading, endPoint: .trailing)
                .frame(width: width)
            Color.black
            LinearGradient(colors: [.black, right ? .clear : .black], startPoint: .leading, endPoint: .trailing)
                .frame(width: width)
        }
    }
}

/// 标签条两头的 ‹ ›：点一下翻一屏，到头就不显示。
private struct StripArrow: View {
    let systemName: String
    let action: () -> Void
    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.system(size: 10, weight: .semibold))
                .foregroundStyle(hovering ? .primary : .secondary)
                .frame(width: 20, height: 26)
                .background {
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .fill(Color.primary.opacity(hovering ? 0.1 : 0))
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
        .padding(.horizontal, 4)
        .transition(.opacity)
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
