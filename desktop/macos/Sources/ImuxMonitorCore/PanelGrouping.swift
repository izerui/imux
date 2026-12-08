import Foundation

/// 面板里的一行：会话连同它所在的工程和 IDE（跳转要用）。
public struct SessionRef: Identifiable, Equatable, Sendable {
    public var instance: IdeInstance
    public var project: MonitoredProject
    public var session: MonitoredSession
    public var id: String { "\(instance.id)/\(project.id)/\(session.id)" }

    public init(instance: IdeInstance, project: MonitoredProject, session: MonitoredSession) {
        self.instance = instance; self.project = project; self.session = session
    }
}

public struct StateGroups: Equatable, Sendable {
    public var waiting: [SessionRef] = []
    /// 做完了还没看的（空闲 + 未读）。
    public var done: [SessionRef] = []
    public var working: [SessionRef] = []
    public var idle: [SessionRef] = []
    public var isEmpty: Bool { waiting.isEmpty && done.isEmpty && working.isEmpty && idle.isEmpty }
    /// 面板里从上到下的顺序，键盘上下选择按它走。
    public var ordered: [SessionRef] { waiting + done + working + idle }
}

/// 工程的身份：有路径用路径（同一工程开在两个 IDE 里算一个），没有用名字。
public func projectKey(_ project: MonitoredProject) -> String { project.path ?? project.name }

/// 按「要不要你管」把全部会话分成四组：等你确认、做完待看、干活中、空闲；组内保持 IDE、工程的原顺序。
/// `project` 非 nil 时只留这个工程（`projectKey`）的会话。
public func groupByState(_ instances: [IdeInstance], project: String? = nil) -> StateGroups {
    var groups = StateGroups()
    for instance in instances {
        for project in instance.projects where filterMatches(project) {
            for session in project.sessions {
                let ref = SessionRef(instance: instance, project: project, session: session)
                switch session.attention {
                case .waiting: groups.waiting.append(ref)
                case .done: groups.done.append(ref)
                case .working: groups.working.append(ref)
                case .idle: groups.idle.append(ref)
                }
            }
        }
    }
    return groups

    func filterMatches(_ p: MonitoredProject) -> Bool { project.map { projectKey(p) == $0 } ?? true }
}

/// 面板顶部的工程标签：每个有会话的工程一个，按名字排（位置固定，不随状态跳来跳去）。
public struct ProjectTab: Identifiable, Equatable, Sendable {
    public var id: String
    public var name: String
    /// 工程里最急的一档：等你确认 > 做完待看 > 干活中 > 空闲。标签下迷你进度条的颜色。
    public var attention: Attention
    /// 报过进度的会话的平均进度；都没报过为 nil。迷你进度条的长度。
    public var percent: Int?
    public var count: Int
}

public func projectTabs(_ instances: [IdeInstance]) -> [ProjectTab] {
    var byKey: [String: (name: String, sessions: [MonitoredSession])] = [:]
    for project in instances.flatMap(\.projects) where !project.sessions.isEmpty {
        byKey[projectKey(project), default: (project.name, [])].sessions += project.sessions
    }
    return byKey.map { key, value in makeTab(id: key, name: value.name, sessions: value.sessions) }
    .sorted {
        let order = $0.name.localizedStandardCompare($1.name)
        return order == .orderedSame ? $0.id < $1.id : order == .orderedAscending
    }
}

/// 「全部」标签：把所有工程的会话当成一个工程来汇总，迷你进度条与工程标签同一口径。
public func allTab(_ instances: [IdeInstance]) -> ProjectTab {
    makeTab(id: "", name: "", sessions: instances.flatMap { $0.projects.flatMap(\.sessions) })
}

private func makeTab(id: String, name: String, sessions: [MonitoredSession]) -> ProjectTab {
    let attention = sessions.map(\.attention).min() ?? .idle
    let percents = sessions.compactMap(\.percent)
    return ProjectTab(id: id, name: name, attention: attention,
                      percent: percents.isEmpty ? nil : percents.reduce(0, +) / percents.count,
                      count: sessions.count)
}

/// 键盘上下选择：没选中时下键选第一个、上键选最后一个；到头停住；选中的已不在列表里就从头选。
public func moveSelection(_ current: String?, in ids: [String], by delta: Int) -> String? {
    guard !ids.isEmpty else { return nil }
    guard let current, let index = ids.firstIndex(of: current) else { return delta >= 0 ? ids.first : ids.last }
    return ids[min(max(index + delta, 0), ids.count - 1)]
}

/// 会话分布在不止一个 IDE 里时，才需要在每行写上 IDE 名。
public func showsIdeName(_ instances: [IdeInstance]) -> Bool {
    instances.filter { $0.projects.contains { !$0.sessions.isEmpty } }.count > 1
}
