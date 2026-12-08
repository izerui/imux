import Foundation

/// Claude Code 每个运行中的进程写的运行态文件 `~/.claude/sessions/<pid>.json`（插件 `ClaudeRuntimeIndex` 读的同一份）。
public struct ClaudeRuntime: Decodable, Equatable, Sendable {
    public var pid: Int32
    public var sessionId: String
    public var cwd: String?
    public var status: String?
    public var name: String?
    public var entrypoint: String?
}

/// waiting → 等你确认；busy / shell（回答完但后台命令还在跑）→ 干活中，与插件标签转圈一致；其余空闲。
public func claudeState(_ status: String?) -> SessionState {
    switch status {
    case "waiting": return .waiting
    case "busy", "shell": return .working
    default: return .idle
    }
}

/// 读出全部运行态；`entrypoint` 以 `sdk-` 开头的无头进程（插件自己的审查、轨迹生成）跳过。
public func loadClaudeRuntimes(dir: URL) -> [ClaudeRuntime] {
    let files = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
    return files
        .filter { $0.pathExtension == "json" }
        .compactMap { try? JSONDecoder().decode(ClaudeRuntime.self, from: Data(contentsOf: $0)) }
        .filter { !($0.entrypoint?.hasPrefix("sdk-") ?? false) }
        .sorted { $0.pid < $1.pid }
}

/// Claude 会话记录的位置：工程目录里的 `/` 与 `.` 都换成 `-`。
public func claudeTranscriptURL(home: URL, cwd: String, sessionId: String) -> URL {
    let encoded = String(cwd.map { $0 == "/" || $0 == "." ? "-" : $0 })
    return home.appendingPathComponent(".claude/projects/\(encoded)/\(sessionId).jsonl")
}
