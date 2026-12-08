import Foundation

/// 面板里的一行：会话连同它所在的工程和 IDE（跳转要用）。
public struct SessionRef: Identifiable, Equatable, Sendable {
    public var instance: IdeInstance
    public var project: MonitoredProject
    public var session: MonitoredSession
    public var id: String { "\(instance.id)/\(project.id)/\(session.id)" }
}

public struct StateGroups: Equatable, Sendable {
    public var waiting: [SessionRef] = []
    public var working: [SessionRef] = []
    public var idle: [SessionRef] = []
    public var isEmpty: Bool { waiting.isEmpty && working.isEmpty && idle.isEmpty }
}

/// 按「要不要你管」把全部会话分成三组：等你确认、干活中、空闲；组内保持 IDE、工程的原顺序。
public func groupByState(_ instances: [IdeInstance]) -> StateGroups {
    var groups = StateGroups()
    for instance in instances {
        for project in instance.projects {
            for session in project.sessions {
                let ref = SessionRef(instance: instance, project: project, session: session)
                switch session.state {
                case .waiting: groups.waiting.append(ref)
                case .working: groups.working.append(ref)
                case .idle: groups.idle.append(ref)
                }
            }
        }
    }
    return groups
}

/// 会话分布在不止一个 IDE 里时，才需要在每行写上 IDE 名。
public func showsIdeName(_ instances: [IdeInstance]) -> Bool {
    instances.filter { $0.projects.contains { !$0.sessions.isEmpty } }.count > 1
}
