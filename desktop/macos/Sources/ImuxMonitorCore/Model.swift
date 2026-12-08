import Foundation

/// 会话此刻的状态。与插件 `DesktopState` 的线上取值一致。
public enum SessionState: String, Codable, Sendable {
    case working, waiting, idle
}

public struct MonitoredSession: Identifiable, Equatable, Sendable {
    public var id: String
    /// 增强模式下用于精确跳转；独立模式为 nil（只能跳到工程窗口）。
    public var tabId: String?
    public var agent: String
    public var title: String
    public var state: SessionState
    public var lastTurn: String?
    public var percent: Int?
    public var message: String?
    public var unread: Bool

    public init(id: String, tabId: String?, agent: String, title: String, state: SessionState,
                lastTurn: String?, percent: Int?, message: String?, unread: Bool) {
        self.id = id; self.tabId = tabId; self.agent = agent; self.title = title; self.state = state
        self.lastTurn = lastTurn; self.percent = percent; self.message = message; self.unread = unread
    }
}

public struct MonitoredProject: Identifiable, Equatable, Sendable {
    public var id: String
    public var name: String
    public var path: String?
    public var sessions: [MonitoredSession]

    public init(id: String, name: String, path: String?, sessions: [MonitoredSession]) {
        self.id = id; self.name = name; self.path = path; self.sessions = sessions
    }
}

public enum InstanceMode: Equatable, Sendable {
    /// IDE 装了带桌面接口的插件：状态与 IDE 一致，可精确跳到标签。
    case enhanced(port: Int, token: String)
    /// 直接读 CLI 留在本机的文件：只能跳到工程窗口，看不到 Pi。
    case standalone
}

public enum InstanceStatus: Equatable, Sendable {
    case ok
    case failed(String)
}

public struct IdeInstance: Identifiable, Equatable, Sendable {
    /// IDE 进程 pid。
    public var id: Int32
    public var name: String
    /// IDE 的 `.app` 路径，独立模式跳转时用。
    public var appPath: String?
    public var mode: InstanceMode
    public var status: InstanceStatus
    public var projects: [MonitoredProject]

    public init(id: Int32, name: String, appPath: String?, mode: InstanceMode, status: InstanceStatus, projects: [MonitoredProject]) {
        self.id = id; self.name = name; self.appPath = appPath; self.mode = mode; self.status = status; self.projects = projects
    }
}

/// 面板上「要不要你管」的四档，从急到缓：等你确认 → 做完待看 → 干活中 → 空闲。
///
/// 「做完待看」= 空闲且未读（这一轮做完了、你还没切到那个标签看），只有增强模式才有：
/// 「看没看过」只有 IDE 插件知道，基础模式读不到，那里的做完会话只能显示为空闲。
public enum Attention: Int, Comparable, Sendable {
    case waiting, done, working, idle
    public static func < (a: Attention, b: Attention) -> Bool { a.rawValue < b.rawValue }
}

public extension MonitoredSession {
    var attention: Attention {
        switch state {
        case .waiting: return .waiting
        case .working: return .working
        case .idle: return unread ? .done : .idle
        }
    }
}

public struct MenuBarSummary: Equatable, Sendable {
    public var waiting = 0
    public var done = 0
    public var working = 0
}

/// 菜单栏要显示的三个数：等你确认的、做完待看的、干活中的。
public func menuBarSummary(_ instances: [IdeInstance]) -> MenuBarSummary {
    var summary = MenuBarSummary()
    for session in instances.flatMap({ $0.projects.flatMap(\.sessions) }) {
        switch session.attention {
        case .waiting: summary.waiting += 1
        case .done: summary.done += 1
        case .working: summary.working += 1
        case .idle: break
        }
    }
    return summary
}
