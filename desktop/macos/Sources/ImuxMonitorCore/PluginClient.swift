import Foundation

public protocol HTTPTransport: Sendable {
    func send(_ request: URLRequest) async throws -> (Data, Int)
}

public struct URLSessionTransport: HTTPTransport {
    public init() {}
    public func send(_ request: URLRequest) async throws -> (Data, Int) {
        let (data, response) = try await URLSession.shared.data(for: request)
        return (data, (response as? HTTPURLResponse)?.statusCode ?? 0)
    }
}

public struct PluginError: LocalizedError, Sendable {
    public let status: Int
    public var errorDescription: String? { "HTTP \(status)" }
    /// 插件因为 IDE 弹着对话框而拒绝跳转（409）。
    public var isBusy: Bool { status == 409 }
}

private struct WireRoot: Decodable {
    struct Project: Decodable {
        var id: String
        var name: String
        var path: String?
        var sessions: [Session]
    }
    struct Session: Decodable {
        var tabId: String
        var key: String
        var agent: String
        var title: String
        var state: SessionState
        var lastTurn: String?
        var progress: Progress?
        var unread: Bool
    }
    struct Progress: Decodable {
        var percent: Int
        var message: String?
    }
    var projects: [Project]
}

/// 解析插件 `GET /api/imux/desktop/sessions` 的回答（字段见插件 `DesktopProtocol.kt`）。
public func decodeSessions(_ data: Data) throws -> [MonitoredProject] {
    try JSONDecoder().decode(WireRoot.self, from: data).projects.map { p in
        MonitoredProject(id: p.id, name: p.name, path: p.path, sessions: p.sessions.map { s in
            MonitoredSession(id: s.tabId, tabId: s.tabId, agent: s.agent, title: s.title, state: s.state,
                             lastTurn: s.lastTurn, percent: s.progress?.percent, message: s.progress?.message, unread: s.unread)
        })
    }
}

/// 增强模式：向装了桌面接口的插件问状态、请跳转。
public struct PluginClient: Sendable {
    private let transport: HTTPTransport

    public init(transport: HTTPTransport = URLSessionTransport()) {
        self.transport = transport
    }

    private func request(_ entry: RegistryEntry, _ path: String) -> URLRequest {
        var request = URLRequest(url: URL(string: "http://127.0.0.1:\(entry.port)/api/imux/desktop/\(path)")!)
        request.timeoutInterval = 2
        request.setValue(entry.token, forHTTPHeaderField: "x-imux-token")
        return request
    }

    public func sessions(_ entry: RegistryEntry) async throws -> [MonitoredProject] {
        let (data, status) = try await transport.send(request(entry, "sessions"))
        guard status == 200 else { throw PluginError(status: status) }
        return try decodeSessions(data)
    }

    /// 返回 false 表示标签已不在（404）；IDE 弹着对话框时抛 `isBusy` 的错误；其它失败抛错。
    public func focus(_ entry: RegistryEntry, projectId: String, tabId: String) async throws -> Bool {
        var request = request(entry, "focus")
        request.httpMethod = "POST"
        request.httpBody = try JSONSerialization.data(withJSONObject: ["projectId": projectId, "tabId": tabId])
        let (_, status) = try await transport.send(request)
        switch status {
        case 200: return true
        case 404: return false
        default: throw PluginError(status: status)
        }
    }
}
